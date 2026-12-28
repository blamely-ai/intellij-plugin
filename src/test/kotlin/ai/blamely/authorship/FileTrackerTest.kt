package ai.blamely.authorship

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class FileTrackerTest {
    private fun types(wl: WorkingLog?, n: Int): List<String> {
        val out = MutableList(n) { "" }
        for (r in wl?.lines ?: emptyList()) {
            var ln = r.start
            while (ln <= r.end && ln <= n) { out[ln - 1] = r.author.type.wire; ln++ }
        }
        return out
    }

    private val ai = Author(AuthorType.AI, tool = "copilot", genType = "completion")
    private fun human() = Author(AuthorType.HUMAN, genType = "human")

    @Test
    fun accumulatesHumanThenAIInOrder() {
        val t = FileTracker("", null)
        t.applyEdit("h1\nh2\n", human())
        t.applyEdit("h1\nh2\ndone();\n", ai)
        assertEquals(listOf("human", "human", "ai"), types(t.current(), 3))
        assertTrue(t.isDirty())
        t.markFlushed()
        assertFalse(t.isDirty())
    }

    @Test
    fun aiReEmitKeepsHumanLine() {
        val t = FileTracker("keep me\n", null)
        t.applyEdit("keep me\nai added\n", ai)
        assertEquals(listOf("human", "ai"), types(t.current(), 2))
    }

    @Test
    fun ignoresNoOpChange() {
        val t = FileTracker("x\n", null)
        t.applyEdit("x\n", ai)
        assertNull(t.current())
        assertFalse(t.isDirty())
    }

    // Regression: an agent (e.g. Claude Code) creates a file via Write — the keystroke
    // tracker never sees it, but the CLI writes a working log crediting the AI. When the
    // editor FIRST tracks the file (a later human paste), WorkingLogTracker.seedTracker
    // seeds the FileTracker from that prior log, not null. Seeding from null defaulted
    // every untouched AI line to Human and the flush clobbered the file's attribution
    // (repro: student-register.html committed as all-Human).
    @Test
    fun seedsFromPriorLogSoAgentFileIsNotClobbered() {
        val claude = Author(AuthorType.AI, tool = "claude", genType = "chat")
        val agentContent = "a1\na2\na3\n"
        val prior = FileTracker("", null)
        prior.applyEdit(agentContent, claude)
        assertEquals(listOf("ai", "ai", "ai"), types(prior.current(), 3))

        // Editor first sees the file at a human paste, seeded from the prior log + baseline.
        val t = FileTracker(agentContent, prior.current())
        t.applyEdit("a1\na2\npasted\na3\n", human())
        assertEquals(listOf("ai", "ai", "human", "ai"), types(t.current(), 4))
    }

    @Test
    fun withoutPriorLogUntouchedLinesDefaultToHumanTheBug() {
        val t = FileTracker("a1\na2\na3\n", null)
        t.applyEdit("a1\na2\npasted\na3\n", human())
        assertEquals(listOf("human", "human", "human", "human"), types(t.current(), 4))
    }

    // ── Undo / redo (port of the VS Code plugin's FileTracker restore tests) ──
    // Reported case: a rejected part of an AI edit, then Undo, came back as Human.

    private val base = "function a() {\n}\n"
    private val withAi = "function a() {\n  const x = compute();\n  if (x) {\n    log(x);\n  }\n\n  return x;\n}\n"
    private val rejected = "function a() {\n  const x = compute();\n  return x;\n}\n"

    @Test
    fun undoPutsBackTheAuthorshipTheRestoredContentHad() {
        val t = FileTracker(base, null)
        t.applyEdit(withAi, ai)
        val before = types(t.current(), 8)
        t.applyEdit(rejected, human()) // the rejection: lines removed, no AI signal
        t.markFlushed()

        assertTrue(t.restore(withAi))
        assertEquals(before, types(t.current(), 8))
        assertEquals(withAi, t.content())
        assertTrue(t.isDirty())
    }

    @Test
    fun changeAfterUndoIsDiffedAgainstTheRestoredContent() {
        val t = FileTracker(base, null)
        t.applyEdit(withAi, ai)
        val before = types(t.current(), 8)
        t.applyEdit(rejected, human())
        t.restore(withAi)
        t.applyEdit(withAi + "// note\n", human())
        assertEquals(before + "human", types(t.current(), 9))
    }

    @Test
    fun redoGoesForwardTheSameWay() {
        val t = FileTracker(base, null)
        t.applyEdit(withAi, ai)
        t.applyEdit(rejected, human())
        val afterReject = types(t.current(), 4)
        t.restore(withAi)
        assertTrue(t.restore(rejected))
        assertEquals(afterReject, types(t.current(), 4))
    }

    @Test
    fun undoBackToTheSeedRestoresThePriorLog() {
        val prior = WorkingLog(lines = listOf(
            LineAttribution(1, 1, human()),
            LineAttribution(2, 2, Author(AuthorType.AI, tool = "copilot", genType = "chat")),
        ))
        val t = FileTracker("h1\nagent2\n", prior)
        t.applyEdit("h1\n", human())
        assertTrue(t.restore("h1\nagent2\n"))
        assertEquals(listOf("human", "ai"), types(t.current(), 2))
    }

    @Test
    fun contentNeverSeenIsFoldedAsHuman() {
        val t = FileTracker("a\n", null)
        t.applyEdit("a\nb\n", ai)
        assertFalse(t.restore("a\nb\nolder line\n"))
        assertEquals(listOf("human", "ai", "human"), types(t.current(), 3))
    }

    @Test
    fun restoringTheCurrentContentIsANoOp() {
        val t = FileTracker("a\n", null)
        assertTrue(t.restore("a\n"))
        assertFalse(t.isDirty())
    }

    // noteDeletion: IntelliJ delivers a deletion and the insertion after it as two
    // events. The deletion is remembered for undo and not folded in.

    @Test
    fun aNotedDeletionLeavesTheTrackerWhereItWas() {
        val t = FileTracker("a\n", null)
        t.applyEdit("a\nai1\nai2\n", ai)
        t.markFlushed()
        t.noteDeletion("a\nai2\n")
        assertEquals("a\nai1\nai2\n", t.content())
        assertEquals(listOf("human", "ai", "ai"), types(t.current(), 3))
        assertFalse(t.isDirty())
    }

    @Test
    fun undoLandsOnTheStateANotedDeletionLeft() {
        val t = FileTracker("a\n", null)
        t.applyEdit("a\nai1\nai2\nai3\n", ai)
        t.noteDeletion("a\nai2\nai3\n")
        t.applyEdit("a\nai2x\nai3\n", human())
        assertEquals(listOf("human", "human", "ai"), types(t.current(), 3))
        assertTrue(t.restore("a\nai2\nai3\n"))
        assertEquals(listOf("human", "ai", "ai"), types(t.current(), 3))
    }

    @Test
    fun aBlockCutAndPastedKeepsItsAuthor() {
        val t = FileTracker("a\nh1\n", null)
        t.applyEdit("a\nh1\nai1\nai2\n", ai)
        t.noteDeletion("a\nh1\n")
        t.applyEdit("a\nai1\nai2\nh1\n", human())
        assertEquals(listOf("human", "ai", "ai", "human"), types(t.current(), 4))
    }

    @Test
    fun linesAnApplyDeletedAndWroteBackUnchangedStayHuman() {
        val t = FileTracker("a\n", null)
        t.applyEdit("a\nh1\n", human())
        t.noteDeletion("")
        t.applyEdit("a\nh1\nai_new\n", ai)
        assertEquals(listOf("human", "human", "ai"), types(t.current(), 3))
    }
}
