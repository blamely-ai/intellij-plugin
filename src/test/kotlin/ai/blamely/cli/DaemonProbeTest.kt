package ai.blamely.cli

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.function.ThrowingSupplier
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * The /health request over the daemon's Unix socket. The periodic refresh and the
 * status-bar lamp both wait on it, so a daemon that accepts the connection and
 * then says nothing must cost them the probe's time limit and no more.
 */
class DaemonProbeTest {

    /** A daemon socket whose every connection is handed to [serve]. Connections
     *  stay open until the test ends, as a hung daemon's would. */
    private fun withDaemon(serve: (SocketChannel) -> Unit, body: (sockPath: String) -> Unit) {
        // Under the system temp dir with a short name: a socket path is limited
        // to about a hundred bytes.
        val dir: Path = Files.createTempDirectory("bl")
        val sock = dir.resolve("d.sock")
        val server = try {
            ServerSocketChannel.open(StandardProtocolFamily.UNIX).apply { bind(UnixDomainSocketAddress.of(sock)) }
        } catch (e: Exception) {
            assumeTrue(false, "no Unix domain sockets here: $e")
            return
        }
        val accepted = CopyOnWriteArrayList<SocketChannel>()
        val acceptor = thread(isDaemon = true) {
            try {
                while (true) {
                    val ch = server.accept()
                    accepted.add(ch)
                    serve(ch)
                }
            } catch (_: Exception) {
                // server closed
            }
        }
        try {
            body(sock.toString())
        } finally {
            server.close()
            accepted.forEach { runCatching { it.close() } }
            acceptor.join(1_000)
            Files.deleteIfExists(sock)
            Files.deleteIfExists(dir)
        }
    }

    private fun within5s(probe: () -> DaemonStatus): DaemonStatus =
        assertTimeoutPreemptively(Duration.ofSeconds(5), ThrowingSupplier { probe() })

    @Test
    fun `a daemon that answers is running`() {
        withDaemon(serve = { ch ->
            ch.read(ByteBuffer.allocate(512))
            val body = """{"ok":true}"""
            val resp = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
            ch.write(ByteBuffer.wrap(resp.toByteArray()))
            ch.close()
        }) { sock ->
            val status = within5s {
                CliHealth.probeDaemonViaSocket(sock, timeoutMs = 2_000)
            }
            assertTrue(status.running)
        }
    }

    @Test
    fun `a daemon that answers in two pieces is running`() {
        withDaemon(serve = { ch ->
            ch.read(ByteBuffer.allocate(512))
            ch.write(ByteBuffer.wrap("HTTP/1.1 200 OK\r\nConnection: close\r\n\r\n".toByteArray()))
            Thread.sleep(150)
            ch.write(ByteBuffer.wrap("""{"ok":true}""".toByteArray()))
            ch.close()
        }) { sock ->
            val status = within5s {
                CliHealth.probeDaemonViaSocket(sock, timeoutMs = 2_000)
            }
            assertTrue(status.running)
        }
    }

    @Test
    fun `a daemon that accepts and never answers is not running, within the time limit`() {
        withDaemon(serve = { /* say nothing, keep the connection open */ }) { sock ->
            val started = System.nanoTime()
            val status = within5s {
                CliHealth.probeDaemonViaSocket(sock, timeoutMs = 300)
            }
            val tookMs = (System.nanoTime() - started) / 1_000_000
            assertFalse(status.running)
            assertTrue(tookMs in 250..2_000, "probe took $tookMs ms for a 300 ms limit")
        }
    }

    @Test
    fun `a socket nobody listens on is not running`() {
        val dir = Files.createTempDirectory("bl")
        try {
            val status = within5s {
                CliHealth.probeDaemonViaSocket(dir.resolve("gone.sock").toString(), timeoutMs = 300)
            }
            assertFalse(status.running)
        } finally {
            Files.deleteIfExists(dir)
        }
    }
}
