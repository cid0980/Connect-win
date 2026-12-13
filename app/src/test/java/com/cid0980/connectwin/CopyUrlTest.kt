package com.cid0980.connectwin

import org.junit.Assert.*
import org.junit.Test

class CopyUrlTest {
    private val ready = BridgeSnapshot(true, true, "Connected", "https://example.trycloudflare.com")
    @Test fun visibleCopyStates() {
        assertEquals("Copy URL · Offline", BridgeSnapshot().copyButtonTitle())
        assertEquals("Getting URL…",ready.copy(tunnelStatus="Starting").copyButtonTitle())
        assertEquals("Getting URL…",ready.copy(tunnelStatus="Reconnecting...").copyButtonTitle())
        assertEquals("Copy URL + Token",ready.copyButtonTitle())
        assertEquals("Set hostname",ready.copy(tunnelStatus="Connected (Named)",tunnelUrl=null).copyButtonTitle())
    }
    @Test fun onlyLiveTunnels() {
        assertEquals(ready.tunnelUrl, ready.copyUrl())
        assertNull(ready.copy(running = false).copyUrl())
        assertNull(ready.copy(httpListening = false).copyUrl())
        assertNull(ready.copy(tunnelStatus = "Reconnecting...").copyUrl())
        assertNull(ready.copy(tunnelStatus = "Connecting (Named Tunnel)...").copyUrl())
        assertEquals("https://bridge.example.org", ready.copy(tunnelStatus = "Connected (Named)", tunnelUrl = "bridge.example.org").copyUrl())
    }
    @Test fun noFallbackOrPlaceholder() {
        for (url in listOf(null, "", "(Named Tunnel active — check CF Dashboard)", "http://127.0.0.1:8765", "https://127.0.0.1", "localhost", "https://[::1]", "192.168.1.1", "https://a:b@example.org")) {
            assertNull(ready.copy(tunnelUrl = url).copyUrl())
        }
    }
}
