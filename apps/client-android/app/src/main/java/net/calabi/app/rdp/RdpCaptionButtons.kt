package net.calabi.app.rdp

internal data class RdpCaptionRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    fun contains(x: Float, y: Float, width: Int, height: Int): Boolean =
        left >= 0 && top >= 0 && right <= width && bottom <= height && right > left && bottom > top &&
            x >= left && x < right && y >= top && y < bottom
}

/** Physical remote pixels only. Unknown, expired or resized geometry keeps native touch. */
internal data class RdpCaptionButtons(
    val width: Int, val height: Int,
    val minimize: RdpCaptionRect, val close: RdpCaptionRect,
    val receivedAt: Long,
) {
    fun mouseOnly(x: Float, y: Float, frameWidth: Int, frameHeight: Int, now: Long): Boolean =
        width in 200..8192 && height in 200..8192 && width == frameWidth && height == frameHeight &&
            now - receivedAt in 0..1500 &&
            (minimize.contains(x, y, width, height) || close.contains(x, y, width, height))
}
