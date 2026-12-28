package ai.blamely.completion

import ai.blamely.authorship.Author
import ai.blamely.authorship.AuthorType
import ai.blamely.authorship.FileTracker
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.command.undo.UndoManager
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.fileEditor.impl.text.TextEditorProvider
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.nio.file.Files
import java.nio.file.Path

/**
 * The detector, a real document and the IDE's own UndoManager, feeding a
 * FileTracker the way BlamelyStartupActivity wires them to the working log.
 *
 * What is under test is which document changes the detector reports. An edit
 * made with `ai = true` stands in for an AI apply (the action signal that marks
 * one is not part of this); every other edit is whatever the detector says.
 */
class UndoAfterDeletionTest : BasePlatformTestCase() {
    private lateinit var doc: Document
    private lateinit var textEditor: TextEditor
    private var tracker: FileTracker? = null
    private var aiApply = false
    private lateinit var dir: Path

    override fun setUp() {
        super.setUp()
        // A file on the real file system: the detector ignores any other kind.
        dir = Files.createTempDirectory("blamely-undo").toRealPath()
        VfsRootAccess.allowRootAccess(testRootDisposable, dir.toString())
        val file = dir.resolve("a.txt")
        Files.writeString(file, "base\n")
        val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(file)!!
        myFixture.openFileInEditor(vf)
        doc = myFixture.editor.document
        textEditor = TextEditorProvider.getInstance().getTextEditor(myFixture.editor)

        val detector = project.getService(CompletionDetector::class.java)
        val ai = Author(AuthorType.AI, tool = "copilot", genType = "chat")
        detector.onEditObserved = { _, prev, next, author ->
            val ft = tracker ?: FileTracker(prev).also { tracker = it }
            ft.applyEdit(next, if (aiApply) ai else author)
        }
        detector.onHistoryReplayed = { _, prev, next ->
            (tracker ?: FileTracker(prev).also { tracker = it }).restore(next)
        }
        detector.onDeletionObserved = { _, prev, next ->
            (tracker ?: FileTracker(prev).also { tracker = it }).noteDeletion(next)
        }
        // The light project, and with it the detector, is shared by the tests of
        // this class: its document listener is added once.
        if (registeredFor !== project) {
            detector.register()
            registeredFor = project
        }
    }

    override fun tearDown() {
        try {
            project.getService(CompletionDetector::class.java)?.let {
                it.onEditObserved = null
                it.onHistoryReplayed = null
                it.onDeletionObserved = null
            }
            dir.toFile().deleteRecursively()
        } finally {
            super.tearDown()
        }
    }

    companion object {
        private var registeredFor: Project? = null
    }

    /** One command, as one user action or one apply is. */
    private fun edit(ai: Boolean = false, change: (Document) -> Unit) {
        aiApply = ai
        try {
            WriteCommandAction.runWriteCommandAction(project) { change(doc) }
        } finally {
            aiApply = false
        }
    }

    private fun undo() = UndoManager.getInstance(project).undo(textEditor)

    /** "human"/"ai" for each line of the document, from the tracker's log. */
    private fun authors(): List<String> {
        val lineCount = doc.text.trimEnd('\n').split("\n").size
        val out = MutableList(lineCount) { "human" }
        tracker?.current()?.lines?.forEach { la ->
            for (ln in la.start..la.end) if (ln in 1..lineCount) out[ln - 1] = la.author.type.wire
        }
        return out
    }

    fun `test undo of an edit keeps the AI line`() {
        edit(ai = true) { it.insertString(it.textLength, "ai1\nai2\nai3\n") }
        assertEquals(listOf("human", "ai", "ai", "ai"), authors())

        edit { it.insertString(it.text.indexOf("ai2") + 3, "x") }
        assertEquals("base\nai1\nai2x\nai3\n", doc.text)
        assertEquals(listOf("human", "ai", "human", "ai"), authors())

        undo()
        assertEquals("base\nai1\nai2\nai3\n", doc.text)
        assertEquals(listOf("human", "ai", "ai", "ai"), authors())
    }

    fun `test undo of an edit that followed a deletion keeps the AI line`() {
        edit(ai = true) { it.insertString(it.textLength, "ai1\nai2\nai3\n") }

        // The user deletes one AI line, edits another, and undoes only the edit.
        edit { val at = it.text.indexOf("ai1\n"); it.deleteString(at, at + 4) }
        assertEquals("base\nai2\nai3\n", doc.text)
        edit { it.insertString(it.text.indexOf("ai2") + 3, "x") }
        assertEquals(listOf("human", "human", "ai"), authors())

        undo()
        assertEquals("base\nai2\nai3\n", doc.text)
        assertEquals(listOf("human", "ai", "ai"), authors())
    }

    fun `test a deletion is noted for undo and redo, not folded in`() {
        edit(ai = true) { it.insertString(it.textLength, "ai1\nai2\nai3\n") }
        edit { val at = it.text.indexOf("ai1\n"); it.deleteString(at, at + 4) }
        // The tracker stays on the content from before the deletion.
        assertEquals("base\nai1\nai2\nai3\n", tracker?.content())

        // Undoing the deletion brings the line back as what it was.
        undo()
        assertEquals("base\nai1\nai2\nai3\n", doc.text)
        assertEquals(listOf("human", "ai", "ai", "ai"), authors())

        // Redoing it lands on the state the deletion left, which was noted.
        UndoManager.getInstance(project).redo(textEditor)
        assertEquals("base\nai2\nai3\n", doc.text)
        assertEquals("base\nai2\nai3\n", tracker?.content())
        assertEquals(listOf("human", "ai", "ai"), authors())
    }

    // An AI block a human moves stays AI. A cut and a paste are two changes, and
    // the engine can only pair the pasted lines with the cut ones while it still
    // sees both: the deletion must not have been folded in by then.
    fun `test an AI block cut and pasted elsewhere stays AI`() {
        edit { it.insertString(it.textLength, "h1\n") }
        edit(ai = true) { it.insertString(it.textLength, "ai1\nai2\n") }
        assertEquals(listOf("human", "human", "ai", "ai"), authors())

        edit { val at = it.text.indexOf("ai1\n"); it.deleteString(at, at + 8) }
        edit { it.insertString(it.text.indexOf("h1"), "ai1\nai2\n") }
        assertEquals("base\nai1\nai2\nh1\n", doc.text)
        assertEquals(listOf("human", "ai", "ai", "human"), authors())
    }

    // An apply that rewrites the file as "delete everything, insert the new
    // text" arrives as two document changes. The lines it wrote back unchanged
    // are still the human's.
    fun `test an AI rewrite in two changes leaves the unchanged lines Human`() {
        edit { it.insertString(it.textLength, "h1\n") }
        assertEquals(listOf("human", "human"), authors())

        edit(ai = true) {
            it.deleteString(0, it.textLength)
            it.insertString(0, "base\nh1\nai_new\n")
        }
        assertEquals("base\nh1\nai_new\n", doc.text)
        assertEquals(listOf("human", "human", "ai"), authors())
    }
}
