package net.calabi.app.rdp

import net.calabi.app.R

/** Windows desktop DPI scaling transmitted in MCS Core Data and DISP monitor layout. */
internal enum class RdpScale(val title: Int, val percent: Int) {
    AUTO(R.string.rdp_scale_auto, 0),
    SCALE_100(R.string.rdp_scale_100, 100),
    SCALE_125(R.string.rdp_scale_125, 125),
    SCALE_150(R.string.rdp_scale_150, 150),
    SCALE_200(R.string.rdp_scale_200, 200);

    fun resolve(density: Float, quality: RdpQuality, viewportWidth: Int = 0, viewportHeight: Int = 0): Int {
        if (percent in 100..500) return percent
        val preferred = when {
            quality == RdpQuality.ECONOMY -> 100
            quality == RdpQuality.BALANCED -> if (density >= 2.5f) 125 else 100
            quality == RdpQuality.DETAIL -> if (density >= 2.25f) 150 else 125
            else -> if (density >= 2.0f) 150 else 125
        }
        val width = if (quality == RdpQuality.ADAPTIVE && viewportWidth > 0) viewportWidth else quality.width
        val height = if (quality == RdpQuality.ADAPTIVE && viewportHeight > 0) viewportHeight else quality.height
        // Density alone can turn a wide phone into a cramped Windows desktop.
        // Keep at least a 1024x680 logical workspace (matches Windows 1080p@150% with top corner clearance).
        return listOf(200, 150, 125, 100).firstOrNull {
            it <= preferred && width.toLong() * 100 >= 1024L * it && height.toLong() * 100 >= 680L * it
        } ?: 100
    }

    companion object {
        fun from(value: Int): RdpScale = entries.getOrElse(value) { AUTO }

        fun clampDesktopScale(percent: Int): Int = percent.coerceIn(100, 500)

        /** MS-RDPBCGR 2.2.1.3.2 / MS-RDPEDISP 2.2.2.2.1 only allow 100, 140, or 180. */
        fun deviceScaleFactor(desktopPercent: Int): Int = when {
            desktopPercent <= 100 -> 100
            desktopPercent <= 150 -> 140
            else -> 180
        }
    }
}
