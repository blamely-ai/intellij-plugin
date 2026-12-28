package ai.blamely.cli

import java.io.File
import java.net.HttpURLConnection
import java.net.StandardProtocolFamily
import java.net.URL
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.SocketChannel

enum class CliHealthStatus {
    HEALTHY,
    NOT_INSTALLED,
    DAEMON_OFFLINE,
    GIT_HOOK_MISCONFIGURED,
}

data class CliHealthReport(
    val status: CliHealthStatus,
    val title: String,
    val message: String,
    val detail: String? = null,
    val installUrl: String = INSTALL_URL,
    val daemon: DaemonStatus = DaemonStatus(running = false),
)

private const val INSTALL_URL = "https://blamely.ai"

/** How long a /health request may take before the daemon counts as not answering. */
private const val PROBE_TIMEOUT_MS = 2_000

object CliHealth {
    private fun blamelyDirExists(): Boolean = CliPaths.blamelyHome().isDirectory

    private fun isCliInstalled(): Boolean {
        val home = CliPaths.blamelyHome()
        return File(home, "state.json").isFile
            || File(home, "bin${File.separator}blamely").isFile
            || File(home, "bin${File.separator}blamely.exe").isFile
            || CliPaths.daemonPortFile().isFile
            || CliPaths.daemonSocketFile().isFile
            || CliPaths.dbFile().isFile
    }

    /**
     * Asks the daemon's /health endpoint whether it is up: one local request, no
     * git and no other process. This is the only place the plugin asks, so the
     * status-bar lamp, the tool window's daemon line and the startup notification
     * all go by the same answer.
     *
     * The wait is 2 seconds. The notification used to allow 0.8 while the lamp
     * allowed 2, so a daemon that was merely slow to answer while the IDE was
     * starting raised a "daemon offline" balloon under a green lamp.
     */
    fun probeDaemon(): DaemonStatus {
        val sock = CliPaths.readDaemonSocket()
        if (sock != null) {
            return probeDaemonViaSocket(sock)
        }
        val port = CliPaths.readDaemonPort() ?: return DaemonStatus(running = false)
        return try {
            val conn = URL("http://127.0.0.1:$port/health").openConnection() as HttpURLConnection
            conn.connectTimeout = PROBE_TIMEOUT_MS
            conn.readTimeout = PROBE_TIMEOUT_MS
            conn.requestMethod = "GET"
            val ok = conn.responseCode == 200
            val body = conn.inputStream.bufferedReader().readText()
            DaemonStatus(running = ok && body.contains("\"ok\""), port = port)
        } catch (_: Exception) {
            DaemonStatus(running = false, port = port)
        }
    }

    /**
     * The same request over the daemon's Unix socket, under the same time limit.
     *
     * A channel read has no timeout of its own (SO_TIMEOUT does not apply to
     * channels), and a blocking one waits for as long as the daemon holds the
     * connection open without answering. The periodic refresh runs this probe
     * first, so that wait stopped the refresh with it. The channel is therefore
     * non-blocking: connect, write and read each wait on a selector, and all
     * three share one deadline.
     */
    internal fun probeDaemonViaSocket(sockPath: String, timeoutMs: Int = PROBE_TIMEOUT_MS): DaemonStatus {
        return try {
            val deadline = System.nanoTime() + timeoutMs * 1_000_000L
            val req = "GET /health HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n"
                .toByteArray(Charsets.UTF_8)
            SocketChannel.open(StandardProtocolFamily.UNIX).use { ch ->
                ch.configureBlocking(false)
                Selector.open().use { selector ->
                    val key = ch.register(selector, 0)
                    // Waits until the channel is ready for [op]; false once the
                    // deadline has passed.
                    fun ready(op: Int): Boolean {
                        val leftMs = (deadline - System.nanoTime()) / 1_000_000
                        if (leftMs <= 0) return false
                        key.interestOps(op)
                        selector.selectedKeys().clear()
                        return selector.select(leftMs) > 0
                    }

                    if (!ch.connect(UnixDomainSocketAddress.of(sockPath))) {
                        while (!ch.finishConnect()) {
                            if (!ready(SelectionKey.OP_CONNECT)) return DaemonStatus(running = false)
                        }
                    }
                    val out = ByteBuffer.wrap(req)
                    while (out.hasRemaining()) {
                        if (ch.write(out) == 0 && !ready(SelectionKey.OP_WRITE)) return DaemonStatus(running = false)
                    }
                    // The answer can arrive in more than one piece: read until it
                    // holds what we look for, the daemon closes, or time is up.
                    val resp = ByteBuffer.allocate(1024)
                    var text = ""
                    while (resp.hasRemaining()) {
                        val n = ch.read(resp)
                        if (n < 0) break
                        if (n == 0) {
                            if (!ready(SelectionKey.OP_READ)) break
                            continue
                        }
                        text = String(resp.array(), 0, resp.position(), Charsets.UTF_8)
                        if (text.contains("\"ok\"")) break
                    }
                    DaemonStatus(running = text.startsWith("HTTP/1.1 200") && text.contains("\"ok\""))
                }
            }
        } catch (_: Exception) {
            DaemonStatus(running = false)
        }
    }

    private fun readGlobalGitHooksPath(): String? {
        return try {
            val pb = ProcessBuilder("git", "config", "--global", "core.hooksPath")
                .redirectErrorStream(true)
            val p = pb.start()
            val out = p.inputStream.bufferedReader().readText().trim()
            if (p.waitFor() != 0 || out.isBlank()) null else out
        } catch (_: Exception) {
            null
        }
    }

    private fun gitHookConfigured(hooksPath: String?): Boolean {
        if (hooksPath.isNullOrBlank()) return false
        val expected = CliPaths.gitHooksDir().absolutePath
        val norm = File(hooksPath).absolutePath
        if (norm == expected) return true
        val fwd = norm.replace('\\', '/')
        return fwd.endsWith("/.blamely/git-hooks") || fwd.endsWith("/git-hooks")
    }

    fun check(): CliHealthReport {
        if (!blamelyDirExists() || !isCliInstalled()) {
            return CliHealthReport(
                status = CliHealthStatus.NOT_INSTALLED,
                title = "Blamely CLI not installed",
                message = "This plugin reads attribution from the Blamely CLI. " +
                    "Install it from blamely.ai, then run `blamely install` in a terminal.",
                detail = "Without the CLI, runtime edits and commit reports will not be captured.",
                daemon = DaemonStatus(running = false),
            )
        }

        val daemon = probeDaemon()
        if (!daemon.running) {
            return CliHealthReport(
                status = CliHealthStatus.DAEMON_OFFLINE,
                title = "Blamely daemon offline",
                message = "The Blamely daemon is not responding. Run `blamely install` to re-register it, " +
                    "or inspect ~/.blamely/daemon.log for errors.",
                detail = if (daemon.port != null) {
                    "Port file exists (${daemon.port}) but /health did not respond."
                } else {
                    "No daemon.sock or daemon.port file — the daemon may never have started."
                },
                daemon = daemon,
            )
        }

        val hooksPath = readGlobalGitHooksPath()
        if (!gitHookConfigured(hooksPath)) {
            return CliHealthReport(
                status = CliHealthStatus.GIT_HOOK_MISCONFIGURED,
                title = "Blamely git hook not configured",
                message = "Global git core.hooksPath is not pointing at ~/.blamely/git-hooks. " +
                    "Run `blamely install` so commit reports are written to git notes.",
                detail = if (hooksPath.isNullOrBlank()) {
                    "core.hooksPath is not set."
                } else {
                    "Current core.hooksPath: $hooksPath"
                },
                daemon = daemon,
            )
        }

        return CliHealthReport(
            status = CliHealthStatus.HEALTHY,
            title = "Blamely CLI healthy",
            message = if (daemon.port != null) "Daemon running on port ${daemon.port}." else "Daemon running via Unix socket.",
            daemon = daemon,
        )
    }
}
