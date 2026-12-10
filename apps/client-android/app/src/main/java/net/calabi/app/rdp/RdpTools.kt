package net.calabi.app.rdp

internal object RdpClipboardText {
    const val MAX = 32768
    fun windows(text: String): String {
        val result = text.replace("\r\n", "\n").replace("\r", "\n").replace("\n", "\r\n")
        require(result.length <= MAX && '\u0000' !in result)
        var i = 0
        while (i < result.length) {
            val c = result[i++]
            require(!c.isLowSurrogate())
            if (c.isHighSurrogate()) require(i < result.length && result[i++].isLowSurrogate())
        }
        return result
    }
}
