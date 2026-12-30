package net.calabi.app.macremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException

class LiveStreamTest {
    private fun pair(body: (Socket, Socket) -> Unit) {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            Socket(server.inetAddress, server.localPort).use { near ->
                near.soTimeout = 50
                server.accept().use { far -> body(near, far) }
            }
        }
    }

    @Test fun aFrameCutInTwoBySilenceArrivesWhole() = pair { near, far ->
        val frame = MacProtocol.encodeFrame(MacProtocol.TYPE_PING, byteArrayOf(1, 2, 3))
        far.getOutputStream().write(frame, 0, 6)
        var asked = 0
        val live = LiveStream(near.getInputStream()) {
            if (++asked == 3) far.getOutputStream().write(frame, 6, frame.size - 6)
            true
        }
        live.watching = true
        assertEquals(listOf<Byte>(1, 2, 3), MacProtocol.readFrame(DataInputStream(live)).payload.toList())
        assertEquals(3, asked)
    }

    @Test fun silenceEndsItOnceTheHostIsGoneOrStuck() = pair { near, _ ->
        for ((alive, times) in listOf(false to 1, true to LiveStream.MAX_QUIET_TIMES)) {
            var asked = 0
            val live = LiveStream(near.getInputStream()) { asked++; alive }
            live.watching = true
            assertThrows(SocketTimeoutException::class.java) { live.read() }
            assertEquals(times, asked)
        }
    }

    @Test fun beforeTheSessionATimeoutIsPassedOn() = pair { near, _ ->
        val live = LiveStream(near.getInputStream()) { error("not asked") }
        assertThrows(SocketTimeoutException::class.java) { live.read() }
    }
}
