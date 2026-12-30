package net.calabi.app.macremote

import java.io.InputStream
import java.net.SocketTimeoutException

/**
 * A socket's input that outlives a read timeout as long as the other end still has the session.
 * Hosts send something every 2 seconds, but a Windows one is quiet for up to 25 while it changes
 * agents during a sign-in, so silence alone does not mean that the connection is gone. Waiting
 * happens in here, where a frame that has arrived in part is not lost.
 */
internal class LiveStream(private val inner: InputStream, private val stillThere: () -> Boolean) : InputStream() {
    /** Off, a timeout is passed on as usual. */
    @Volatile var watching = false
    @Volatile private var heardAt = System.nanoTime()
    private var quietTimes = 0

    fun quietMs(): Long = (System.nanoTime() - heardAt) / 1_000_000

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        while (true) {
            try {
                val n = inner.read(b, off, len)
                heardAt = System.nanoTime()
                quietTimes = 0
                return n
            } catch (e: SocketTimeoutException) {
                if (!watching) throw e
                val alive = stillThere()
                if (inner.available() == 0 && (!alive || ++quietTimes >= MAX_QUIET_TIMES)) throw e
            }
        }
    }

    override fun available(): Int = inner.available()
    override fun close() = inner.close()

    companion object {
        const val QUIET_MS = 7_000
        const val PROBE_MS = 3_000
        /** When the picture is said to be standing still. */
        const val STALLED_MS = 4_000L
        /** A host that keeps answering but never says anything in the session is stuck. */
        const val MAX_QUIET_TIMES = 6
    }
}
