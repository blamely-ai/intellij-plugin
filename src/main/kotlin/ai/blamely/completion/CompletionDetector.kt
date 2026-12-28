package ai.blamely.completion

import ai.blamely.cli.CliDataService
import ai.blamely.cli.CliRepoId
import ai.blamely.core.BlameMapService
import ai.blamely.core.BlameUpdateListener
import ai.blamely.core.LineBlame
import ai.blamely.git.GitUtils
import ai.blamely.utils.BlamelyLogger
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.AnActionResult
import com.intellij.openapi.actionSystem.ex.AnActionListener
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.command.undo.UndoManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import java.awt.datatransfer.DataFlavor
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

// Inserts shorter than this and without a newline are treated as plain
// keystrokes on the heuristic (medium-confidence) path only.
private const val MIN_COMPLETION_CHARS = 8

// How long after a chat-apply command a NEWLY CREATED file is still credited
// to the chat (files created by chat panels land on disk slightly after the
// command, with no DocumentEvent). Mirrors VS Code's CHAT_CREATE_WINDOW_MS.
private const val CHAT_CREATE_WINDOW_MS = 10_000L

// CompletionDetector attributes AI edits using DETERMINISTIC action signals,
// mirroring VS Code's CompletionDetector approach.
//
// INLINE COMPLETIONS — beforeActionPerformed (critical timing):
//   afterActionPerformed fires AFTER the action runs, meaning the document
//   change has already been processed by the DocumentListener before the flag
//   is set. We use beforeActionPerformed instead: it fires BEFORE the action
//   inserts text into the document, so the flag is ready when DocumentEvent
//   arrives. This is the IntelliJ equivalent of VS Code's Tab keybinding that
//   calls signalInlineAccept() before editor.action.inlineSuggest.commit.
//
// CHAT APPLIES — afterActionPerformed:
//   Chat "Apply in Editor" triggers a document change that may be delayed by
//   tens of milliseconds after the action. afterActionPerformed is fine here
//   because we hold the flag open for 1500 ms.
//
// Background-thread offload: the document listener fires on the EDT inside a
// write action. Work is pushed onto a pooled thread to keep the IDE responsive.
@Service(Service.Level.PROJECT)
class CompletionDetector(private val project: Project) : Disposable {

    private val daemon = DaemonClient()

    // Attribution v2: optional sink wired by BlamelyStartupActivity to the
    // WorkingLogTracker. Called for every classified change (AI + human) with the
    // full pre/post text; unset → no-op (v2 fully disabled).
    @Volatile
    var onEditObserved: ((absPath: String, prevText: String, newText: String, author: ai.blamely.authorship.Author) -> Unit)? = null

    // Attribution v2: called for an undo or redo instead of onEditObserved. Such a
    // change writes nothing new; it puts back content the document held before.
    @Volatile
    var onHistoryReplayed: ((absPath: String, prevText: String, newText: String) -> Unit)? = null

    // Attribution v2: called for a change that only removes text. It is not an
    // edit to record on its own: the tracker notes it and records it together
    // with the change that follows (see reportDeletion).
    @Volatile
    var onDeletionObserved: ((absPath: String, prevText: String, newText: String) -> Unit)? = null

    @Volatile private var lastClipboardText: String = ""
    @Volatile private var lastClipboardReadMillis: Long = 0

    // Pending-signal state: set by the action listener when the relevant action
    // fires; consumed on the next documentChanged. Exactly one drives gen_type.
    // pendingSignalTool remembers WHICH assistant's action armed the flag
    // ("copilot"/"gemini" derived from the action id, null for unknown sources)
    // so attribution labels by the actual source instead of a static guess.
    @Volatile private var pendingInlineAccept = false
    private var pendingInlineTimer: ScheduledFuture<*>? = null
    @Volatile private var pendingChatApply = false
    private var pendingChatTimer: ScheduledFuture<*>? = null
    @Volatile private var pendingSignalTool: String? = null

    // Chat panels create NEW files slightly after the apply command fires (no
    // DocumentEvent — the file lands on disk). Track when the last chat-apply
    // command ran so a file created within this window is attributed to the
    // chat, mirroring VS Code's onFilesCreated / CHAT_CREATE_WINDOW_MS.
    @Volatile private var lastChatApplyCommandMs = 0L

    internal fun inChatCreateWindow(): Boolean =
        pendingChatApply || System.currentTimeMillis() - lastChatApplyCommandMs < CHAT_CREATE_WINDOW_MS
    private val scheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "blamely-signal-reset").also { it.isDaemon = true }
    }

    private fun debugEnabled(): Boolean = try {
        ai.blamely.settings.BlamelySettings.getInstance().debugDetection
    } catch (_: Throwable) {
        false
    }

    fun register() {
        if (project.isDisposed) return

        // AnActionListener.TOPIC is an application-level topic published to the
        // APPLICATION message bus. Subscribing via project.messageBus never
        // receives these events because the topic has BroadcastDirection.NONE.
        val busConn = ApplicationManager.getApplication().messageBus.connect(this)
        busConn.subscribe(
            AnActionListener.TOPIC,
            object : AnActionListener {

                // beforeActionPerformed fires BEFORE the action mutates the
                // document, so the pending flag is already set when DocumentEvent
                // arrives — same ordering as VS Code's Tab keybinding signal.
                //
                // BOTH inline completions and chat applies are pre-signalled here:
                // some Copilot chat "Apply in Editor" actions mutate the document
                // synchronously DURING the action, so afterActionPerformed would be
                // too late (the documentChanged listener already ran with no flag).
                //
                // Guard event.project so multiple open projects don't each set
                // their own flag and produce duplicate daemon records.
                override fun beforeActionPerformed(action: AnAction, event: AnActionEvent) {
                    if (event.project != project) return
                    val id = try {
                        ActionManager.getInstance().getId(action)
                    } catch (_: Throwable) {
                        null
                    } ?: return
                    // Chat-apply checked FIRST: a Copilot chat "Insert at Caret" id
                    // contains both "copilot" and "insert", which the inline matcher
                    // would otherwise claim.
                    if (isChatApplyAction(id)) {
                        pendingChatApply = true
                        pendingSignalTool = sourceToolFromActionId(id)
                        lastChatApplyCommandMs = System.currentTimeMillis()
                        pendingChatTimer?.cancel(false)
                        pendingChatTimer = scheduler.schedule({
                            pendingChatApply = false
                        }, 1500, TimeUnit.MILLISECONDS)
                        if (debugEnabled()) BlamelyLogger.info("chat-apply pre-signal: $id")
                    } else if (isInlineCompletionAcceptAction(id)) {
                        pendingInlineAccept = true
                        pendingSignalTool = sourceToolFromActionId(id)
                        pendingInlineTimer?.cancel(false)
                        pendingInlineTimer = scheduler.schedule({
                            pendingInlineAccept = false
                        }, 500, TimeUnit.MILLISECONDS)
                        if (debugEnabled()) BlamelyLogger.info("inline-accept pre-signal: $id")
                    }
                }

                // afterActionPerformed is a BACKSTOP for chat applies whose document
                // change streams in after the action completes (within the 1500 ms
                // window). The id may also only resolve cleanly here for some actions.
                override fun afterActionPerformed(
                    action: AnAction,
                    event: AnActionEvent,
                    result: AnActionResult,
                ) {
                    if (event.project != project) return
                    val id = try {
                        ActionManager.getInstance().getId(action)
                    } catch (_: Throwable) {
                        null
                    } ?: return
                    if (debugEnabled()) BlamelyLogger.info("action: $id")
                    if (isChatApplyAction(id)) {
                        pendingChatApply = true
                        pendingSignalTool = sourceToolFromActionId(id)
                        lastChatApplyCommandMs = System.currentTimeMillis()
                        pendingChatTimer?.cancel(false)
                        pendingChatTimer = scheduler.schedule({
                            pendingChatApply = false
                        }, 1500, TimeUnit.MILLISECONDS)
                        if (debugEnabled()) BlamelyLogger.info("chat-apply matched: $id")
                    }
                }
            }
        )

        EditorFactory.getInstance().eventMulticaster.addDocumentListener(
            object : DocumentListener {
                override fun documentChanged(event: DocumentEvent) {
                    handle(event)
                }
            },
            this
        )

        // NEW files created by a chat apply land on disk with no DocumentEvent —
        // only a VFS create. Attribute them to the chat when they appear inside
        // the chat-apply window. Mirrors VS Code's onDidCreateFiles handler.
        ApplicationManager.getApplication().messageBus.connect(this).subscribe(
            com.intellij.openapi.vfs.VirtualFileManager.VFS_CHANGES,
            object : com.intellij.openapi.vfs.newvfs.BulkFileListener {
                override fun after(events: List<com.intellij.openapi.vfs.newvfs.events.VFileEvent>) {
                    if (project.isDisposed || !inChatCreateWindow()) return
                    val created = events
                        .filterIsInstance<com.intellij.openapi.vfs.newvfs.events.VFileCreateEvent>()
                        .mapNotNull { ev ->
                            val vf = ev.file ?: return@mapNotNull null
                            if (vf.isDirectory || !vf.isInLocalFileSystem) return@mapNotNull null
                            vf.path.takeUnless { DetectorPaths.isExcluded(it) }
                        }
                    if (created.isNotEmpty()) onFilesCreated(created, pendingSignalTool)
                }
            },
        )
        BlamelyLogger.info("CompletionDetector: registered for project ${project.name}")
    }

    // Records every non-blank line of a file the chat panel just CREATED as an
    // AI chat edit (per-line content_sha ranges, gen_type=chat). Runs the git and
    // disk work off the EDT. Mirrors VS Code CompletionDetector.onFilesCreated.
    private fun onFilesCreated(paths: List<String>, signalTool: String?) {
        ApplicationManager.getApplication().executeOnPooledThread {
            if (project.isDisposed) return@executeOnPooledThread
            for (absPath in paths) {
                try {
                    recordCreatedFile(absPath, signalTool)
                } catch (_: Exception) {
                    // best-effort; never let one file abort the batch
                }
            }
        }
    }

    private fun recordCreatedFile(absPath: String, signalTool: String?) {
        val repoRoot = GitUtils.getRepoRoot(absPath) ?: return
        if (GitUtils.inProgressGitOp(repoRoot)) return
        // Same in-project guard as handle(): other open projects' detectors see
        // the same application-level VFS event.
        val inProject = try {
            ApplicationManager.getApplication().runReadAction<Boolean> {
                if (project.isDisposed) return@runReadAction false
                val vf = com.intellij.openapi.vfs.LocalFileSystem.getInstance().findFileByPath(absPath)
                vf != null && com.intellij.openapi.roots.ProjectFileIndex.getInstance(project).isInContent(vf)
            }
        } catch (_: Exception) {
            false
        }
        if (!inProject) return
        val relPath = GitUtils.toRepoRelativePath(repoRoot, absPath) ?: return

        val file = java.io.File(absPath)
        if (!file.isFile || file.length() > DetectorPaths.MAX_FILE_BYTES) return
        val content = try {
            file.readText()
        } catch (_: Exception) {
            return
        }
        if (content.isBlank()) return

        val rawLines = content.split("\n")
        val lineRanges = ArrayList<EditRange>()
        for ((i, raw) in rawLines.withIndex()) {
            val text = raw.removeSuffix("\r")
            if (text.isBlank()) continue
            lineRanges.add(EditRange(i + 1, i + 1, sha256Hex(text), sha256HexNorm(text)))
        }
        if (lineRanges.isEmpty()) return

        val tool = resolveTool(signalTool)
        val lineCount = rawLines.size - if (rawLines.lastOrNull() == "") 1 else 0
        val payload = EditPayload(
            tool = tool,
            confidence = "high",
            genType = "chat",
            repoPath = CliRepoId.get(repoRoot) ?: repoRoot,
            worktreePath = repoRoot,
            filePath = relPath,
            suggestedLines = lineCount.toLong(),
            lines = lineRanges,
            rawMeta = """{"source":"intellij_plugin","signal":"chat_create_file"}""",
            branch = GitUtils.getBranchName(repoRoot),
        )
        if (debugEnabled()) {
            BlamelyLogger.info("record: tool=$tool gen_type=chat $relPath (created file, $lineCount lines)")
        }
        pushImmediateBlame(GitUtils.blameKey(absPath), 1, lineCount, tool, "chat")
        // v2 gutter: seed the working log attributing the whole new file to AI —
        // without this the default (v2) gutter would not paint until commit.
        onEditObserved?.invoke(
            absPath, "", content,
            ai.blamely.authorship.Author(ai.blamely.authorship.AuthorType.AI, tool = tool, genType = "chat"),
        )
        if (daemon.send(payload)) {
            project.getService(ai.blamely.cli.CliDataService::class.java)?.refresh()
        }
    }

    // Immediately inserts an AI LineBlame entry for the accepted completion lines
    // into the in-memory BlameMap and fires blameUpdated(). This makes the AI
    // gutter icon appear on the frame after the Tab-accept, bypassing the
    // CliDataService 2-second background refresh cycle entirely.
    private fun pushImmediateBlame(
        pathKey: String,
        startLine: Int,
        endLine: Int,
        tool: String,
        genType: String,
    ) {
        // Attribution v2 owns the gutter (BlameDecorations paints from the working
        // log via the BlameMap); this v1 optimistic paint would fight it, so skip
        // when v2 is on.
        if (ai.blamely.settings.BlamelySettings.getInstance().attributionV2) return
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            val blameService = project.getService(BlameMapService::class.java) ?: return@invokeLater
            val blameMap = blameService.blameMap
            val existing = blameMap.getBlame(pathKey).toMutableList()
            val now = java.time.Instant.now().toString()
            for (ln in startLine..endLine) {
                existing.removeAll { it.lineNumber == ln }
                existing.add(
                    LineBlame(
                        lineNumber = ln,
                        authorType = LineBlame.AuthorType.AI,
                        provider = tool,
                        timestamp = now,
                        interactionType = genType,
                        aiChars = 1,
                        humanChars = 0,
                    )
                )
            }
            blameMap.setFileBlame(pathKey, existing)
            // Mark this paint so an in-flight CliDataService.refresh() (whose data
            // predates this completion) skips its clear+rebuild and doesn't flip
            // the gutter AI→Human→AI.
            blameService.lastOptimisticPaintMs = System.currentTimeMillis()
            // Bridge the daemon-write race: the post-send refresh runs immediately
            // after daemon.send() returns 204, but the daemon may not have committed
            // this row to SQLite yet. Register the accepted lines so refresh() re-asserts
            // them as AI until the row is persisted (then it clears them).
            blameService.markPendingAiLines(pathKey, startLine..endLine, tool, null, genType)
            project.messageBus.syncPublisher(BlameUpdateListener.TOPIC).blameUpdated()
        }
    }

    // Saves the given document (if unsaved) on the EDT, then triggers the
    // authoritative CliDataService refresh. Ordering matters: refresh runs
    // `git diff HEAD` against disk to narrow wide chat applies to the lines
    // that actually changed, so the file must be flushed FIRST. invokeLater
    // runs after the current document-change write action completes, which is
    // when saveDocument is permitted.
    private fun saveDocumentThenRefresh(doc: com.intellij.openapi.editor.Document) {
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            try {
                val fdm = FileDocumentManager.getInstance()
                if (fdm.isDocumentUnsaved(doc)) fdm.saveDocument(doc)
            } catch (_: Throwable) {
                // save can fail during shutdown / read-only VFS — refresh anyway
            }
            project.getService(CliDataService::class.java)?.refresh()
        }
    }

    override fun dispose() {
        scheduler.shutdownNow()
    }

    /** Hands an undo/redo change to the working-log tracker with the full text
     *  before and after it. Costs the same document copies as a classified edit,
     *  so it is skipped when nothing consumes it. */
    private fun reportHistoryReplay(event: DocumentEvent) {
        val hook = onHistoryReplayed ?: return
        if (!ai.blamely.settings.BlamelySettings.getInstance().attributionV2) return
        try {
            val vf = FileDocumentManager.getInstance().getFile(event.document) ?: return
            if (!vf.isInLocalFileSystem) return
            val newFull = event.document.text
            val off = event.offset
            val nfLen = event.newFragment.length
            if (off !in 0..newFull.length || off + nfLen > newFull.length) return
            val prevFull = newFull.substring(0, off) + event.oldFragment.toString() + newFull.substring(off + nfLen)
            if (debugEnabled()) {
                BlamelyLogger.info("undo/redo: ${vf.name} (-${event.oldFragment.length} +$nfLen chars)")
            }
            hook(vf.path, prevFull, newFull)
        } catch (_: Exception) {
            // best-effort: must never disrupt the editor
        }
    }

    /** True when the change is the editor reloading the file from disk (git
     *  checkout / stash pop / revert rewrote it) rather than anybody editing:
     *  typing always leaves the document modified against its saved file, so a
     *  bulk update, or a document that is unmodified right after a change, is a
     *  reload. */
    private fun isExternalReload(event: DocumentEvent): Boolean = try {
        event.document.isInBulkUpdate || !FileDocumentManager.getInstance().isDocumentUnsaved(event.document)
    } catch (_: Throwable) {
        false
    }

    /** Hands a change that only removes text to the working-log tracker, to be
     *  noted. A deletion adds no line for anyone to be credited with.
     *
     *  An undo restores a line's author by the content it lands on
     *  (FileTracker.restore), and the content right after a deletion was one
     *  the tracker had never seen: undoing the edit that followed the deletion
     *  turned the AI lines it brought back into Human.
     *
     *  It is deliberately not reported as an edit of its own. A cut and its
     *  paste, or an apply that deletes and re-inserts, would then reach the
     *  engine as two diffs and lose the authors of the lines that come back
     *  (FileTracker.noteDeletion). */
    private fun reportDeletion(event: DocumentEvent) {
        val hook = onDeletionObserved ?: return
        if (event.oldFragment.isEmpty()) return
        if (!ai.blamely.settings.BlamelySettings.getInstance().attributionV2) return
        try {
            val vf = FileDocumentManager.getInstance().getFile(event.document) ?: return
            if (!vf.isInLocalFileSystem) return
            if (isExternalReload(event)) {
                // Same rule as for an insertion: a reload must not fold into
                // the working log.
                project.getService(ai.blamely.authorship.WorkingLogTracker::class.java)?.discardFile(vf.path)
                return
            }
            val newFull = event.document.text
            val off = event.offset
            if (off !in 0..newFull.length) return
            val prevFull = newFull.substring(0, off) + event.oldFragment.toString() + newFull.substring(off)
            hook(vf.path, prevFull, newFull)
        } catch (_: Exception) {
            // best-effort: must never disrupt the editor
        }
    }

    private fun handle(event: DocumentEvent) {
        // Undo/redo replays history — not fresh authorship, so never attribute it.
        // (VS Code bails on TextDocumentChangeReason.Undo|Redo; IntelliJ exposes no
        // per-event reason, so we consult the UndoManager.)
        //
        // The working-log tracker is told, so it can put back the authorship the
        // restored content had; otherwise whatever an undo brings back is credited
        // to the author of the next change.
        val undo = UndoManager.getInstance(project)
        if (undo.isUndoInProgress || undo.isRedoInProgress) {
            reportHistoryReplay(event)
            return
        }
        val newFragment = event.newFragment.toString()
        if (newFragment.isEmpty()) {
            // Nothing below handles a change that only removes text, and the
            // pending flags are left for the insertion they were armed for. The
            // working-log tracker still has to be told (see reportDeletion).
            reportDeletion(event)
            return
        }

        // Consume the pending flags before any early return. Chat-apply wins
        // over inline if both somehow fired. The signal's source tool is
        // consumed alongside the flags so it can't leak onto a later edit.
        val signalTool = pendingSignalTool
        val chatApply = pendingChatApply
        if (chatApply) {
            pendingChatApply = false
            pendingChatTimer?.cancel(false)
        }
        val inlineAccept = pendingInlineAccept
        if (inlineAccept) {
            pendingInlineAccept = false
            pendingInlineTimer?.cancel(false)
        }
        if (chatApply || inlineAccept) pendingSignalTool = null

        // Pre-change text, reconstructed from the post-change document. Feeds
        // both the v2 tracker hook below and — for a chat apply — the daemon's
        // /snapshot baseline (so a wide apply can be narrowed to the truly-new
        // lines, mirroring VS Code's post-send putSnapshot).
        //
        // Building it costs THREE full-document string copies (document.text, the
        // substring pair, the concat). This runs on the EDT inside the write action
        // for every single document change, so with v2 off — where nothing reads it
        // — it was pure per-keystroke garbage proportional to file size. Skip it
        // unless a consumer exists.
        val wantsPrevFull = chatApply ||
            (onEditObserved != null && ai.blamely.settings.BlamelySettings.getInstance().attributionV2)
        val newFull: String = if (wantsPrevFull) event.document.text else ""
        val prevFull: String? = if (!wantsPrevFull) null else try {
            val off = event.offset
            val nfLen = event.newFragment.length
            if (off in 0..newFull.length && off + nfLen <= newFull.length) {
                newFull.substring(0, off) + event.oldFragment.toString() + newFull.substring(off + nfLen)
            } else null
        } catch (_: Exception) {
            null
        }

        // Attribution v2 (flag-gated in the tracker): hand every classified change
        // — AI (chat/completion) AND human — to the working-log tracker, with the
        // full pre/post text as an exact baseline. One point that sees both authors;
        // never affects the v1 recording below.
        onEditObserved?.let { hook ->
            val vf = FileDocumentManager.getInstance().getFile(event.document)
            if (vf != null && vf.isInLocalFileSystem) {
                try {
                    // External from-disk reload (git checkout / stash pop / revert
                    // rewrote the file): typing always leaves the document modified
                    // vs its saved file; a bulk update or an unmodified document
                    // right after a change means the editor RELOADED it. Replayed
                    // content must not fold into the working log — discard the
                    // file's tracker so the next real edit re-seeds. Mirrors the
                    // VS Code plugin's !doc.isDirty suppression.
                    if (isExternalReload(event)) {
                        project.getService(ai.blamely.authorship.WorkingLogTracker::class.java)
                            ?.discardFile(vf.path)
                        return@let
                    }
                    if (prevFull != null) {
                        val author = when {
                            chatApply -> ai.blamely.authorship.Author(ai.blamely.authorship.AuthorType.AI, tool = resolveTool(signalTool), genType = "chat")
                            inlineAccept -> ai.blamely.authorship.Author(ai.blamely.authorship.AuthorType.AI, tool = resolveTool(signalTool), genType = "completion")
                            else -> ai.blamely.authorship.Author(ai.blamely.authorship.AuthorType.HUMAN, genType = "human")
                        }
                        // newFull, not a second document.text: prevFull was built from
                        // exactly this snapshot, so recomputing it here both duplicates
                        // a full-file copy and risks pairing mismatched revisions.
                        hook(vf.path, prevFull, newFull, author)
                    }
                } catch (_: Exception) {
                }
            }
        }

        // STRICT RULE: only a command/action signal makes an edit AI. No signal
        // → the human author is typing/pasting/refactoring. We record nothing for
        // typing/refactoring, but a clipboard paste IS a human action worth
        // recording explicitly (tool=copypaste) so commit attribution can pin
        // those exact lines as Human — even when the pasted text duplicates
        // AI-generated content elsewhere (content-hash matching alone can't
        // disambiguate the paste from the AI original). Mirrors VS Code's
        // CompletionDetector.maybeRecordPaste.
        val genType = when {
            chatApply -> "chat"
            inlineAccept -> "completion"
            else -> {
                maybeRecordPaste(event)
                maybeMarkDetecting(event)
                return
            }
        }

        val doc = event.document
        val vFile = FileDocumentManager.getInstance().getFile(doc) ?: return
        if (!vFile.isInLocalFileSystem) return
        val absPath = vFile.path
        val repoRoot = GitUtils.getRepoRoot(absPath) ?: return

        // Pause during cherry-pick/merge/revert/rebase: edits applied by replaying
        // history aren't fresh authorship. content_sha re-attributes them after.
        if (GitUtils.inProgressGitOp(repoRoot)) return

        // Only handle files that belong to THIS project (under one of its content
        // roots). Without this check every open project's CompletionDetector handles
        // the same event, producing duplicate daemon records. A strict
        // repoRoot == getRepoRoot(project) check would wrongly drop files in the
        // project's OTHER repos — e.g. a parent folder opened with backend/ and
        // frontend/ as separate content roots, each its own git repo (and a parent
        // dir that is itself not a repo, so getRepoRoot(project) matches neither).
        val inProject = try {
            ApplicationManager.getApplication().runReadAction<Boolean> {
                !project.isDisposed &&
                    com.intellij.openapi.roots.ProjectFileIndex.getInstance(project).isInContent(vFile)
            }
        } catch (_: Exception) {
            false
        }
        if (!inProject) return

        if (GitUtils.toRepoRelativePath(repoRoot, absPath) == null) return

        // Narrow to the lines that ACTUALLY changed (strip common leading and
        // trailing lines between oldFragment and newFragment), so an "apply"
        // that rewrites a big region but alters only a few lines is attributed
        // to those lines, not the whole span.
        val band = narrowedBand(doc, event.offset, event.oldFragment.toString(), newFragment)

        // Compute a per-line content_sha for the changed band while still on the
        // EDT (document access is valid here, and the post-change document already
        // holds the inserted AI lines). Sending these makes the recorded AI lines
        // drift-resistant in CliDataService.refresh(): a current line is matched to
        // this edit by content hash even after its line number shifts, so the gutter
        // no longer flips AI→Human when the file is edited or reopened. Mirrors the
        // reader's hash (CliDataService.lineSha: sha256 of the line with a trailing
        // \r stripped) and the Go log-parsers (copilot_chat.go).
        val lineRanges = buildLineRangesWithSha(doc, band.first, band.second)

        ApplicationManager.getApplication().executeOnPooledThread {
            if (project.isDisposed) return@executeOnPooledThread
            refreshClipboardCache()
            if (isLikelyPaste(newFragment)) return@executeOnPooledThread

            val relPath = GitUtils.toRepoRelativePath(repoRoot, absPath)
                ?: return@executeOnPooledThread
            val repoId = CliRepoId.get(repoRoot) ?: repoRoot

            val tool = resolveTool(signalTool)
            val signal = if (chatApply) "chat_apply_action" else "inline_accept_action"
            val rawMeta = """{"source":"intellij_plugin","chars":${newFragment.length},"gen_type_signal":"$signal"}"""
            val payload = EditPayload(
                tool = tool,
                confidence = "high", // an action proved it
                genType = genType,
                repoPath = repoId,
                worktreePath = repoRoot,
                filePath = relPath,
                suggestedLines = (band.second - band.first + 1).toLong(),
                lines = lineRanges,
                rawMeta = rawMeta,
                branch = GitUtils.getBranchNameFast(repoRoot),
            )
            if (debugEnabled()) {
                BlamelyLogger.info("record: tool=$tool gen_type=$genType $relPath L${band.first}-${band.second}")
            }
            // Optimistic gutter update: push an AI entry into the BlameMap
            // immediately on the EDT, before the background CliDataService
            // refresh cycle runs. This makes the AI icon appear instantly on
            // Tab-accept instead of waiting up to 2 seconds for the next
            // CliDataService.refresh() poll.
            pushImmediateBlame(GitUtils.blameKey(absPath), band.first, band.second, tool, genType)

            if (daemon.send(payload)) {
                // Chat applies: hand the daemon the PRE-apply file content as the
                // diff baseline, so the chat watcher can narrow a wide apply to the
                // genuinely-new lines. Mirrors VS Code's post-send putSnapshot.
                if (chatApply && prevFull != null && prevFull.length <= DetectorPaths.MAX_FILE_BYTES) {
                    daemon.putSnapshot(repoRoot, relPath, prevFull)
                }
                // Save THIS document, then refresh — in that order. The authoritative
                // CliDataService.refresh() runs `git diff HEAD` (disk) to constrain a
                // wide chat apply to the lines that truly changed. If the buffer is
                // unsaved, git diff sees nothing and the AI lines get stripped to
                // Human. Saving the captured `doc` (no fragile path lookup) reproduces
                // VS Code's precondition exactly. Saving doesn't alter content, so it
                // won't re-trigger documentChanged.
                saveDocumentThenRefresh(doc)
            }
        }
    }

    // buildLineRangesWithSha returns one EditRange per line of the inclusive
    // 1-based [startLine, endLine] band, each carrying the SHA-256 of that line's
    // current text (trailing \r stripped). Tight per-line ranges keep
    // boundedAiRange=true (correct immediately) while the content_sha keeps the
    // attribution correct after the line drifts. Falls back to a single
    // sha-less range if no lines are readable. Must be called on the EDT.
    private fun buildLineRangesWithSha(
        doc: com.intellij.openapi.editor.Document,
        startLine: Int,
        endLine: Int,
    ): List<EditRange> {
        val out = ArrayList<EditRange>((endLine - startLine + 1).coerceAtLeast(1))
        for (ln in startLine..endLine) {
            val idx = ln - 1
            if (idx < 0 || idx >= doc.lineCount) continue
            val s = doc.getLineStartOffset(idx)
            val e = doc.getLineEndOffset(idx)
            val text = doc.getText(com.intellij.openapi.util.TextRange(s, e)).removeSuffix("\r")
            out.add(EditRange(ln, ln, sha256Hex(text), sha256HexNorm(text)))
        }
        return out.ifEmpty { listOf(EditRange(startLine, endLine)) }
    }

    // narrowedBand returns the inclusive 1-based [startLine, endLine] of the
    // lines that actually changed, by stripping whole common leading/trailing
    // lines shared between oldFrag and newFrag. Char-level common prefix/suffix
    // is snapped to line boundaries so a mid-line start maps cleanly through the
    // document's offset→line function. Falls back to the full fragment span.
    private fun narrowedBand(
        doc: com.intellij.openapi.editor.Document,
        offset: Int,
        oldFrag: String,
        newFrag: String,
    ): Pair<Int, Int> {
        val fullStart = doc.getLineNumber(offset.coerceIn(0, doc.textLength)) + 1
        val fullEnd = doc.getLineNumber((offset + newFrag.length).coerceIn(0, doc.textLength)) + 1
        if (newFrag.isEmpty()) return fullStart to fullStart

        // Common char prefix, snapped back to the last newline (whole lines only).
        val maxP = minOf(oldFrag.length, newFrag.length)
        var p = 0
        while (p < maxP && oldFrag[p] == newFrag[p]) p++
        val skipPre = newFrag.lastIndexOf('\n', (p - 1).coerceAtLeast(0)).let {
            if (it in 0 until p) it + 1 else 0
        }
        // Common char suffix (not overlapping the skipped prefix), snapped to a newline.
        val maxQ = minOf(oldFrag.length, newFrag.length) - skipPre
        var q = 0
        while (q < maxQ && oldFrag[oldFrag.length - 1 - q] == newFrag[newFrag.length - 1 - q]) q++
        val suffixStartInNew = newFrag.length - q
        val skipSuf = if (q > 0) {
            val nl = newFrag.indexOf('\n', suffixStartInNew)
            if (nl >= 0) newFrag.length - nl else 0
        } else 0

        val changedStart = offset + skipPre
        val changedEndExclusive = (offset + newFrag.length - skipSuf).coerceAtLeast(changedStart + 1)
        if (changedStart >= changedEndExclusive || changedStart > doc.textLength) return fullStart to fullEnd
        val startLine = doc.getLineNumber(changedStart.coerceIn(0, doc.textLength)) + 1
        val endLine = doc.getLineNumber((changedEndExclusive - 1).coerceIn(0, doc.textLength)) + 1
        return startLine to maxOf(endLine, startLine)
    }

    // Record a clipboard paste as an explicit human edit (tool=copypaste) with
    // the pasted line positions. Commit attribution uses this to pin exactly
    // those lines as Human even when the pasted text duplicates AI-generated
    // content elsewhere — a case content-hash matching alone gets wrong (it can't
    // tell the paste from the AI original, so it scatters the Human label onto the
    // wrong occurrence). Mirrors VS Code's CompletionDetector.maybeRecordPaste.
    // Cheap-gated on a substantial single-event insert so plain typing never reads
    // the clipboard. Called on the EDT (document access valid); the clipboard read
    // and daemon send are offloaded to a pooled thread.
    private fun maybeRecordPaste(event: DocumentEvent) {
        val newFragment = event.newFragment.toString()
        // Typing arrives one char per event; only a substantial single-event
        // insert can be a paste. This gate keeps the clipboard read off the
        // typing path.
        if (newFragment.length < MIN_COMPLETION_CHARS) return

        val doc = event.document
        val vFile = FileDocumentManager.getInstance().getFile(doc) ?: return
        if (!vFile.isInLocalFileSystem) return
        val absPath = vFile.path

        // ONLY document work runs on the EDT from here: this method is on the
        // hot path of every paste-sized insert, and the listener fires inside a
        // write action. Repo-root resolution, the git-op check, the branch read
        // and the clipboard read all used to run here — up to three git
        // processes per paste, multiplied by every caret in a multi-caret paste
        // and by the reformat-on-paste events that follow. That is what locked
        // the IDE up. They now run on the pooled thread below; the band and the
        // per-line hashes still have to be taken here, while the post-change
        // document is guaranteed current.
        val band = narrowedBand(doc, event.offset, event.oldFragment.toString(), newFragment)
        val lineRanges = buildLineRangesWithSha(doc, band.first, band.second)

        ApplicationManager.getApplication().executeOnPooledThread {
            if (project.isDisposed) return@executeOnPooledThread
            val repoRoot = GitUtils.getRepoRoot(absPath) ?: return@executeOnPooledThread

            // Pause during cherry-pick/merge/revert/rebase: edits applied by replaying
            // history aren't fresh authorship. content_sha re-attributes them after.
            if (GitUtils.inProgressGitOp(repoRoot)) return@executeOnPooledThread

            // Only handle files under THIS project's content roots — otherwise every
            // open project's detector records the same paste (duplicate daemon rows).
            val inProject = try {
                ApplicationManager.getApplication().runReadAction<Boolean> {
                    !project.isDisposed &&
                        com.intellij.openapi.roots.ProjectFileIndex.getInstance(project).isInContent(vFile)
                }
            } catch (_: Exception) {
                false
            }
            if (!inProject) return@executeOnPooledThread

            val relPath = GitUtils.toRepoRelativePath(repoRoot, absPath)
                ?: return@executeOnPooledThread
            val repoId = CliRepoId.get(repoRoot) ?: repoRoot
            val branch = GitUtils.getBranchNameFast(repoRoot)

            refreshClipboardCache()
            if (!isLikelyPaste(newFragment)) return@executeOnPooledThread

            val payload = EditPayload(
                tool = "copypaste",
                confidence = "high",
                genType = "human",
                repoPath = repoId,
                worktreePath = repoRoot,
                filePath = relPath,
                lines = lineRanges,
                rawMeta = """{"source":"intellij_plugin","signal":"clipboard_paste"}""",
                branch = branch,
            )
            if (debugEnabled()) {
                BlamelyLogger.info("record paste (human): $relPath L${band.first}-${band.second}")
            }
            daemon.send(payload)
        }
    }

    /** Show the neutral "detecting authorship…" gutter on an AI-likely agent apply.
     *  Agent mode (Copilot agent / JetBrains AI) applies a region or whole-file
     *  rewrite programmatically with no recognized apply action, so handle() sees
     *  it as human and records nothing — AgentEditDetector attributes it later
     *  (Copilot log tail + VFS). A multi-line range-REPLACE that isn't a paste is
     *  the signature of such a rewrite: paint those lines as "detecting" while
     *  attribution is in flight, instead of defaulting to Human and flipping to
     *  AI. Resolves to AI when recorded, or prunes back to Human after
     *  DETECTING_TTL_MS. Mirrors the VS Code plugin's maybeStashAgentApplyBaseline
     *  (which additionally stashes a pre-apply snapshot for the daemon's chat
     *  watcher — not needed here: no daemon watcher covers JetBrains chat, and
     *  AgentEditDetector keeps its own pre-write baseline). A false positive
     *  (e.g. typing over a multi-line selection) is harmless: nothing records it,
     *  so it prunes back to the resolved author when the TTL lapses. */
    private fun maybeMarkDetecting(event: DocumentEvent) {
        // Only a range-REPLACING edit spanning multiple lines (the agent-apply
        // signature — VS Code's range.end.line > range.start.line). Pure inserts
        // and single-line edits are ordinary typing.
        if (!event.oldFragment.contains('\n')) return
        val newFragment = event.newFragment.toString()

        val doc = event.document
        val vFile = FileDocumentManager.getInstance().getFile(doc) ?: return
        if (!vFile.isInLocalFileSystem) return
        val absPath = vFile.path

        // Band on the EDT (document access is valid here); every git touch, the
        // repo-membership check and the clipboard read run on the pooled thread —
        // same split as maybeRecordPaste, and for the same reason: a multi-line
        // replace fires this on the paste path too, so anything blocking here is
        // paid twice per paste.
        val band = narrowedBand(doc, event.offset, event.oldFragment.toString(), newFragment)
        val pathKey = GitUtils.blameKey(absPath)

        ApplicationManager.getApplication().executeOnPooledThread {
            if (project.isDisposed) return@executeOnPooledThread
            val repoRoot = GitUtils.getRepoRoot(absPath) ?: return@executeOnPooledThread

            // Replayed content (cherry-pick/merge/revert/rebase) is not fresh authorship.
            if (GitUtils.inProgressGitOp(repoRoot)) return@executeOnPooledThread

            // Only files under THIS project's content roots (same guard as handle()).
            val inProject = try {
                ApplicationManager.getApplication().runReadAction<Boolean> {
                    !project.isDisposed &&
                        com.intellij.openapi.roots.ProjectFileIndex.getInstance(project).isInContent(vFile)
                }
            } catch (_: Exception) {
                false
            }
            if (!inProject) return@executeOnPooledThread
            if (GitUtils.toRepoRelativePath(repoRoot, absPath) == null) return@executeOnPooledThread

            refreshClipboardCache()
            if (isLikelyPaste(newFragment)) return@executeOnPooledThread
            val blameService = project.getService(BlameMapService::class.java)
                ?: return@executeOnPooledThread
            blameService.markDetecting(pathKey, band.first..band.second)
            if (debugEnabled()) {
                BlamelyLogger.info("detecting: $pathKey L${band.first}-${band.second}")
            }
            // Paint now, and once more just after the TTL so an unresolved band
            // prunes back to the resolved author without waiting for the next
            // natural refresh (parity with VS Code CliDataService.markDetecting).
            project.messageBus.syncPublisher(BlameUpdateListener.TOPIC).blameUpdated()
            scheduler.schedule({
                if (!project.isDisposed) {
                    project.messageBus.syncPublisher(BlameUpdateListener.TOPIC).blameUpdated()
                }
            }, BlameMapService.DETECTING_TTL_MS + 200, TimeUnit.MILLISECONDS)
        }
    }

    private fun refreshClipboardCache() {
        // Always read fresh — only called when a completion candidate exists,
        // so frequency is naturally low. A TTL cache causes paste-after-copy
        // to be mis-attributed when copy and paste happen within the TTL window.
        lastClipboardReadMillis = System.currentTimeMillis()
        try {
            val t = CopyPasteManager.getInstance().contents
            if (t != null && t.isDataFlavorSupported(DataFlavor.stringFlavor)) {
                lastClipboardText = t.getTransferData(DataFlavor.stringFlavor) as? String ?: ""
            }
        } catch (_: Exception) {
            // headless / no clipboard — leave cache untouched
        }
    }

    private fun isLikelyPaste(text: String): Boolean {
        val clip = lastClipboardText
        if (clip.isEmpty()) return false
        if (clip == text) return true
        // Allow trailing-whitespace differences.
        val t = text.trimEnd()
        val c = clip.trimEnd()
        if (t.isNotEmpty() && t == c) return true
        // Pasted text is a prefix of the clipboard.
        if (t.length >= MIN_COMPLETION_CHARS && c.startsWith(t)) return true
        // Clipboard is a prefix of the pasted text.
        if (c.length >= MIN_COMPLETION_CHARS && t.startsWith(c)) return true
        // Pasted text appears anywhere inside the clipboard.
        if (t.length >= MIN_COMPLETION_CHARS && c.contains(t)) return true
        return false
    }
}

// Explicit Copilot for JetBrains action IDs — checked before pattern matching
// so the right gen_type is assigned even when the action name is ambiguous.
// Enable `blamely.debugDetection` to log every fired action ID and discover
// IDs for your specific Copilot / IDE version.
private val COPILOT_CHAT_APPLY_IDS = setOf(
    // GitHub Copilot for JetBrains 1.7.x — VERIFIED from the installed plugin's
    // copilot-core.xml. Applying a code block from Copilot Chat / Edit mode shows
    // a diff block in the editor; clicking "Accept" fires copilot.diffBlock.accept.
    "copilot.diffBlock.accept",
    "copilot.chat.inline",
    // Older / alternate Copilot ids and JetBrains AI Chat (kept as fallbacks).
    "copilot.chat.applyInEditor",
    "copilot.applyInEditor",
    "copilot.insertAtCaret",
    "copilot.applyCodeBlock",
    "com.github.copilot.chat.applyInEditor",
    "AIAssistant.Editor.ApplySuggestion",
    "AIAssistant.Chat.ApplyCode",
)

private val COPILOT_INLINE_ACCEPT_IDS = setOf(
    // GitHub Copilot for JetBrains 1.7.x — VERIFIED. NES = "Next Edit Suggestion";
    // copilot.nes.tab is the Tab-accept of a suggested edit (completion-like).
    "copilot.nes.tab",
    // Older plugin versions (pre-InlineCompletionProvider).
    "copilot.applyInlays",
    "copilot.acceptLine",
    "copilot.acceptWord",
    "com.github.copilot.applyInlays",
    "com.github.copilot.acceptLine",
)

// isChatApplyAction returns true for action IDs that apply/insert code FROM a
// chat panel (GitHub Copilot Chat "Insert at Caret"/"Apply", JetBrains AI chat
// apply). Checked BEFORE the inline matcher because a chat insert id also
// contains "copilot"/"insert".
private fun isChatApplyAction(id: String): Boolean {
    if (COPILOT_CHAT_APPLY_IDS.contains(id)) return true
    val l = id.lowercase()
    // Copilot chat/edit "Accept" on an applied diff block (copilot.diffBlock.accept).
    if (l.contains("diffblock") && (l.contains("accept") || l.contains("apply"))) return true
    if (l.contains("copilot") && l.contains("inline") && l.contains("chat")) return true
    if (!l.contains("chat")) {
        // Copilot apply without "chat" in the ID (e.g. copilot.applyInEditor)
        if (l.contains("copilot") && (l.contains("apply") || l.contains("insert"))) return true
        // JetBrains AI apply without "chat" in the ID
        if (l.contains("aiassistant") && (l.contains("apply") || l.contains("insert"))) return true
        // Explicit verbs that inline completions never use
        return l.contains("applyedit") || l.contains("applypatch") || l.contains("applycodeblock")
    }
    return l.contains("apply") || l.contains("insert") || l.contains("accept")
}

// isInlineCompletionAcceptAction returns true for action IDs that correspond
// to accepting an inline AI completion. The patterns cover:
//   - JetBrains AI / Grazie Pro (InsertInlineCompletionAction, etc.)
//   - GitHub Copilot — newer versions use IntelliJ's InlineCompletionProvider
//     API and fire InsertInlineCompletionAction; older versions use their own
//     action IDs listed in COPILOT_INLINE_ACCEPT_IDS.
// Chat actions are excluded (handled by isChatApplyAction).
private fun isInlineCompletionAcceptAction(id: String): Boolean {
    if (COPILOT_INLINE_ACCEPT_IDS.contains(id)) return true
    if (id.contains("chat", ignoreCase = true)) return false
    // Copilot Next Edit Suggestion (NES) Tab-accept: copilot.nes.tab
    if (id.contains("nes", ignoreCase = true) &&
        (id.contains("tab", ignoreCase = true) || id.contains("accept", ignoreCase = true))
    ) {
        return true
    }
    // JetBrains native inline completion API (used by Copilot 2024.1+ and JB AI)
    if (id.contains("InlineCompletion", ignoreCase = true) &&
        (id.contains("Insert", ignoreCase = true) ||
            id.contains("Accept", ignoreCase = true) ||
            id.contains("Apply", ignoreCase = true))
    ) {
        return true
    }
    // Older Copilot or third-party inline providers: IDs with "copilot" + accept verb
    val lower = id.lowercase()
    if (lower.contains("copilot") &&
        (lower.contains("accept") || lower.contains("insert") || lower.contains("apply"))
    ) {
        return true
    }
    return false
}

// sha256Hex hashes a single line's text exactly as the reader expects
// (CliDataService.lineSha): SHA-256 of the UTF-8 bytes, hex-encoded. Callers
// strip a trailing \r first so the hash matches across line endings.
internal fun sha256Hex(s: String): String =
    java.security.MessageDigest.getInstance("SHA-256")
        .digest(s.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

// Whitespace-normalized line hash (trim + collapse internal whitespace), matching
// the daemon's content_sha_norm. Recording it alongside content_sha lets an AI
// line still attribute to AI after a reformat (reindent/reflow) that changes the
// exact hash but not the collapsed text. Empty string for blank/whitespace-only.
internal fun sha256HexNorm(s: String): String {
    val norm = s.trim().split(Regex("\\s+")).joinToString(" ")
    return if (norm.isEmpty()) "" else sha256Hex(norm)
}

// resolveTool maps the detection signal / installed plugins onto the store's
// fixed Tool taxonomy (claude/cursor/codex/copilot/gemini — no new values).
//
// Resolution order:
//   1. A pinned setting (copilot/cursor/gemini) is authoritative.
//   2. The SOURCE of the action that fired (signalTool, derived from the
//      action id — "copilot.*" → copilot, gemini ids → gemini): the action
//      that armed the pending flag tells the truth about which assistant made
//      the edit, so per-signal attribution beats any static inference.
//   3. The installed Copilot plugin.
//   4. Default "copilot" — the most common assistant on JetBrains IDEs.
//      NEVER "cursor": Cursor is a VS Code fork and cannot host this plugin,
//      so the old cursor fallback mislabeled every JetBrains AI edit.
internal fun resolveTool(signalTool: String? = null): String {
    val configured = try {
        ai.blamely.settings.BlamelySettings.getInstance().aiTool
    } catch (_: Throwable) {
        "auto"
    }
    if (configured == "copilot" || configured == "cursor" || configured == "gemini") return configured

    if (signalTool != null) return signalTool
    if (isCopilotIdePluginActive()) return "copilot"
    return "copilot"
}

/**
 * Derives the tool family from the id of the action that armed a pending
 * signal. Null when the id names no known tool (e.g. JetBrains AI Assistant /
 * generic InlineCompletion actions) — resolveTool then falls through to its
 * plugin-presence/default steps.
 */
internal fun sourceToolFromActionId(id: String): String? {
    val l = id.lowercase()
    return when {
        l.contains("copilot") -> "copilot"
        l.contains("gemini") -> "gemini"
        else -> null
    }
}

/** Copilot registers this action when its JetBrains plugin is loaded — no PluginManager API. */
private fun isCopilotIdePluginActive(): Boolean =
    try {
        com.intellij.openapi.actionSystem.ActionManager.getInstance()
            .getAction("copilot.diffBlock.accept") != null
    } catch (_: Throwable) {
        false
    }
