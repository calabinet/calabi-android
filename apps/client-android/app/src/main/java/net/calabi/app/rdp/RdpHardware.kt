package net.calabi.app.rdp

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build

/** Pick a named hardware AVC decoder, never treat MediaCodec software as hardware. */
internal object RdpHardware {
    private data class Selection(val decoder: String = "", val lowLatency: Boolean = false)

    private val selection: Selection = runCatching {
        // Earlier Android releases cannot reliably distinguish vendor software codecs.
        if (Build.VERSION.SDK_INT < 29) return@runCatching Selection()
        val codec = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull { codec ->
            !codec.isEncoder && codec.supportedTypes.any { it.equals("video/avc", true) } &&
                codec.isHardwareAccelerated && !codec.isSoftwareOnly &&
                runCatching { codec.getCapabilitiesForType("video/avc").videoCapabilities.isSizeSupported(1920, 1080) }.getOrDefault(false)
        } ?: return@runCatching Selection()
        val lowLatency = Build.VERSION.SDK_INT >= 30 && runCatching {
            codec.getCapabilitiesForType("video/avc")
                .isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)
        }.getOrDefault(false)
        Selection(codec.name, lowLatency)
    }.getOrDefault(Selection())

    val decoder: String get() = selection.decoder
    val lowLatency: Boolean get() = selection.lowLatency
}
