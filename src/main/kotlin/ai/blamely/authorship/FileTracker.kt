// Editor live-tracker core — Kotlin port of tracker.ts. Accumulates a file's
// working log IN MEMORY across observed changes (typing=Human, completion/apply=AI),
// keeping the baseline as the file's last-known content so no checkpoint is needed.
// The IntelliJ layer creates one per open document, calls applyEdit on each change
// with the classified author, and flushes current() to the store. Pure (no platform
// deps) → unit-tested directly; shares the single attribute() engine.
package ai.blamely.authorship

class FileTracker(baseline: String, priorLog: WorkingLog? = null) {
    private var log: WorkingLog? = priorLog
    private var lastContent: String = baseline
    private var dirty = false

    // Content digest → the log that described that content (a WorkingLog is
    // immutable, so it is kept as is). Insertion order is recency: the oldest
    // state is dropped first.
    private val remembered = LinkedHashMap<String, WorkingLog?>()

    init {
        remember()
    }

    /** Fold one observed change into the in-memory log: diff last-known content
     *  against [newContent] and attribute changed lines to [author]; unchanged
     *  lines keep their prior author. Feed changes in observed order. */
    fun applyEdit(newContent: String, author: Author) {
        if (newContent == lastContent) return // no-op (e.g. a save with no edit)
        log = attribute(log, lastContent, newContent, author)
        lastContent = newContent
        dirty = true
        remember()
    }

    /** Handle a change that REPLAYS history — an undo or a redo — rather than
     *  writing anything new. The content goes back to a state the file was in
     *  before, so its authorship goes back with it: the log remembered for that
     *  exact content is reinstated. Returns false if this content was never seen
     *  (the undo reaches back past what the tracker observed); the change is then
     *  folded as Human, like any content whose origin nobody saw.
     *
     *  Without this an undo was invisible to the tracker, and whatever it brought
     *  back was credited to the author of the NEXT change. Port of tracker.ts
     *  restore(). */
    fun restore(newContent: String): Boolean {
        if (newContent == lastContent) return true
        val key = contentKey(newContent)
        if (!remembered.containsKey(key)) {
            applyEdit(newContent, humanAuthor())
            return false
        }
        log = remembered[key]
        lastContent = newContent
        dirty = true
        remember()
        return true
    }

    /** Remember the current log as the authorship of the current content. */
    private fun remember() {
        val key = contentKey(lastContent)
        remembered.remove(key) // re-insert as the most recent
        remembered[key] = log
        if (remembered.size > MAX_REMEMBERED_STATES) {
            val oldest = remembered.keys.iterator()
            oldest.next()
            oldest.remove()
        }
    }

    fun current(): WorkingLog? = log
    fun content(): String = lastContent
    fun isDirty(): Boolean = dirty
    fun markFlushed() { dirty = false }
}

/** How many past states of a file a tracker remembers for restore(). Every observed
 *  change adds one, so this is the depth of undo it can follow exactly. */
private const val MAX_REMEMBERED_STATES = 200

private fun contentKey(content: String): String =
    java.security.MessageDigest.getInstance("SHA-256")
        .digest(content.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
