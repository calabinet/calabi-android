package net.calabi.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DevicePathFormatTest {
    @Test
    fun classifiesPrivateAndPublicEndpoints() {
        assertEquals(true, isPrivateEndpoint("192.168.1.18:63291"))
        assertEquals(true, isPrivateEndpoint("10.0.0.5:41641"))
        assertEquals(true, isPrivateEndpoint("172.16.0.1:41641"))
        assertEquals(true, isPrivateEndpoint("172.31.255.254:41641"))
        assertEquals(true, isPrivateEndpoint("[fd12:3456:789a::1]:41641"))

        assertEquals(false, isPrivateEndpoint("171.223.38.4:21704"))
        assertEquals(false, isPrivateEndpoint("172.15.0.1:41641"))
        assertEquals(false, isPrivateEndpoint("172.32.0.1:41641"))
        assertEquals(false, isPrivateEndpoint("100.64.0.18:41641"))
        assertEquals(false, isPrivateEndpoint("[2001:db8::1]:41641"))

        assertNull(isPrivateEndpoint(""))
        assertNull(isPrivateEndpoint("edge01-lax.calabi.net:3340"))
    }

    @Test
    fun formatsMicrosecondRttWithSubMsPrecision() {
        assertNull(formatRttMicros(0))
        assertNull(formatRttMicros(-10))
        assertEquals("0.6 ms", formatRttMicros(567))
        assertEquals("1.7 ms", formatRttMicros(1717))
        assertEquals("9.8 ms", formatRttMicros(9805))
        assertEquals("12 ms", formatRttMicros(12024))
    }
}
