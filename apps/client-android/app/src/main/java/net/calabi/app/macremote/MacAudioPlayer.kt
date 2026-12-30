package net.calabi.app.macremote

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Low-latency AAC-LC audio player for remote Mac sound (TypeAudio 109 / TypeAudioState 111).
 * Decodes raw AAC-LC access units via Android MediaCodec and plays PCM through AudioTrack on a
 * dedicated daemon thread, dropping stale packets if the queue builds up to stay close to live.
 */
internal class MacAudioPlayer {
    private val lock = Any()
    private val queue = ArrayBlockingQueue<MacProtocol.AudioPacket>(MAX_QUEUE_PACKETS)
    private val paused = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)

    @Volatile private var running = false
    private var activeConfigKey = ""
    private var codec: MediaCodec? = null
    private var track: AudioTrack? = null
    private var thread: Thread? = null

    /** Configures (or keeps) the AAC-LC decoder for the given AudioSpecificConfig hex (e.g. "1190"). */
    fun configure(configHex: String, sampleRate: Int, channels: Int): Boolean {
        if (closed.get()) return false
        val csd0 = MacProtocol.hexToBytes(configHex) ?: return false
        val key = "$configHex:$sampleRate:$channels"
        synchronized(lock) {
            if (closed.get()) return false
            if (running && codec != null && activeConfigKey == key) return true
            stopLocked()
            val createdCodec = try {
                val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels).apply {
                    setInteger(MediaFormat.KEY_IS_ADTS, 0)
                    setByteBuffer("csd-0", ByteBuffer.wrap(csd0))
                }
                MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                    configure(format, null, null, 0)
                    start()
                }
            } catch (_: Exception) {
                return false
            }
            val createdTrack = createTrack(sampleRate, channels)
            if (createdTrack == null) {
                runCatching { createdCodec.stop() }
                runCatching { createdCodec.release() }
                return false
            }
            if (!paused.get()) {
                runCatching { createdTrack.play() }
            }
            codec = createdCodec
            track = createdTrack
            activeConfigKey = key
            running = true
            thread = Thread({ pumpLoop(createdCodec, sampleRate, channels) }, "calabi-mac-aud").apply {
                isDaemon = true
                start()
            }
            return true
        }
    }

    /** Enqueues one AAC-LC access unit without blocking the network reader thread. */
    fun push(packet: MacProtocol.AudioPacket) {
        if (closed.get() || paused.get() || !running) return
        if (queue.offer(packet)) return
        // Queue is full (~340 ms at 48 kHz / 1024 samples): drop stale frames to stay live.
        while (queue.size > TARGET_QUEUE_AFTER_DROP) {
            queue.poll() ?: break
        }
        queue.offer(packet)
    }

    fun setPaused(pause: Boolean) {
        if (paused.getAndSet(pause) == pause) return
        synchronized(lock) {
            if (pause) {
                queue.clear()
                runCatching {
                    track?.pause()
                    track?.flush()
                }
            } else if (running && !closed.get()) {
                runCatching { track?.play() }
            }
        }
    }

    fun stop() {
        synchronized(lock) {
            stopLocked()
        }
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        synchronized(lock) {
            stopLocked()
        }
    }

    private fun stopLocked() {
        running = false
        activeConfigKey = ""
        queue.clear()
        val t = thread
        thread = null
        t?.interrupt()
        val c = codec
        codec = null
        runCatching { c?.stop() }
        runCatching { c?.release() }
        val tr = track
        track = null
        runCatching { tr?.pause() }
        runCatching { tr?.flush() }
        runCatching { tr?.release() }
    }

    private fun pumpLoop(decoder: MediaCodec, initialSampleRate: Int, initialChannels: Int) {
        val info = MediaCodec.BufferInfo()
        var currentSampleRate = initialSampleRate
        var currentChannels = initialChannels
        var pcmScratch = ByteArray(8192)
        try {
            while (running && !closed.get() && !Thread.currentThread().isInterrupted) {
                val packet = queue.poll(40, TimeUnit.MILLISECONDS)
                if (packet != null && !paused.get()) {
                    val inIdx = decoder.dequeueInputBuffer(10_000L)
                    if (inIdx >= 0) {
                        val inBuf = decoder.getInputBuffer(inIdx)
                        if (inBuf != null && inBuf.capacity() >= packet.aac.size) {
                            inBuf.clear()
                            inBuf.put(packet.aac)
                            decoder.queueInputBuffer(inIdx, 0, packet.aac.size, packet.ptsUs, 0)
                        } else {
                            decoder.queueInputBuffer(inIdx, 0, 0, packet.ptsUs, 0)
                        }
                    }
                }
                while (running && !closed.get()) {
                    val outIdx = decoder.dequeueOutputBuffer(info, 0L)
                    if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        break
                    } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val fmt = decoder.outputFormat
                        val sr = if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) else currentSampleRate
                        val ch = if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else currentChannels
                        if (sr != currentSampleRate || ch != currentChannels) {
                            currentSampleRate = sr
                            currentChannels = ch
                            replaceTrack(sr, ch)
                        }
                    } else if (outIdx >= 0) {
                        val outBuf = decoder.getOutputBuffer(outIdx)
                        val size = info.size
                        if (outBuf != null && size > 0 && !paused.get()) {
                            if (pcmScratch.size < size) pcmScratch = ByteArray(size)
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + size)
                            outBuf.get(pcmScratch, 0, size)
                            val activeTrack = synchronized(lock) { track }
                            if (activeTrack != null && running && !paused.get()) {
                                activeTrack.write(pcmScratch, 0, size, AudioTrack.WRITE_BLOCKING)
                            }
                        }
                        decoder.releaseOutputBuffer(outIdx, false)
                    } else {
                        break
                    }
                }
            }
        } catch (_: InterruptedException) {
            // Normal shutdown.
        } catch (_: Exception) {
            // Decoder error; stop silently without disrupting video or input.
        }
    }

    private fun replaceTrack(sampleRate: Int, channels: Int) {
        val next = createTrack(sampleRate, channels) ?: return
        synchronized(lock) {
            if (!running || closed.get()) {
                runCatching { next.release() }
                return
            }
            val old = track
            track = next
            if (!paused.get()) runCatching { next.play() }
            runCatching { old?.pause() }
            runCatching { old?.flush() }
            runCatching { old?.release() }
        }
    }

    private fun createTrack(sampleRate: Int, channels: Int): AudioTrack? {
        val channelMask = if (channels <= 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val minBytes = AudioTrack.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
        if (minBytes <= 0) return null
        return try {
            val builder = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(channelMask)
                        .build(),
                )
                .setBufferSizeInBytes(minBytes * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            }
            val audioTrack = builder.build()
            if (audioTrack.state != AudioTrack.STATE_INITIALIZED) {
                audioTrack.release()
                null
            } else {
                audioTrack
            }
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        private const val MAX_QUEUE_PACKETS = 16
        private const val TARGET_QUEUE_AFTER_DROP = 4
    }
}
