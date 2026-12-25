package ai.blamely.ui

import ai.blamely.cli.DaemonStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

// The tool window's daemon line. It read "not detected" beside a healthy daemon
// because nothing refreshed the status it is built from; the wording for each
// status is pinned here.
class DaemonStatusLabelTest {

    @Test
    fun `a daemon answering on a port is named with it`() {
        assertEquals("blamely daemon running on port 54535", daemonStatusLabel(DaemonStatus(running = true, port = 54535)))
    }

    @Test
    fun `a daemon answering on a unix socket has no port to name`() {
        val label = daemonStatusLabel(DaemonStatus(running = true))
        assertEquals("blamely daemon running", label)
        assertFalse(label.contains("null"))
    }

    @Test
    fun `a port file with no answer is offline`() {
        assertEquals("blamely daemon offline (port 54535)", daemonStatusLabel(DaemonStatus(running = false, port = 54535)))
    }

    @Test
    fun `no port file and no status is not detected`() {
        val want = "blamely daemon not detected — run blamely install && blamely daemon"
        assertEquals(want, daemonStatusLabel(DaemonStatus(running = false)))
        assertEquals(want, daemonStatusLabel(null))
    }
}
