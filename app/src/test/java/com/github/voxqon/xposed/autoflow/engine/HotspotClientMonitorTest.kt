package com.github.voxqon.xposed.autoflow.engine

import com.github.voxqon.xposed.autoflow.engine.HotspotClientSnapshot.Availability
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HotspotClientMonitorTest {
    @Test
    fun clientCountDoesNotBecomeZeroWhenDeviceIdentifiersAreHiddenByRom() {
        val state = HotspotClientStateReducer()
        state.onApState(HotspotClientStateReducer.AP_ENABLED)
        val snapshot = state.onClients(listOf(null, null))
        assertEquals(Availability.CONNECTED, snapshot.availability)
        assertEquals(2, snapshot.clientCount)
        assertNull(snapshot.isDeviceConnected("aa:bb:cc:dd:ee:ff"))
        assertEquals(0, state.onClients(emptyList()).clientCount)
    }

    @Test
    fun startupIsUnknownUntilFirstClientCallbackAndEmptyIsNotUnknown() {
        val state = HotspotClientStateReducer()
        assertEquals(Availability.UNKNOWN, state.unknown().availability)
        assertEquals(Availability.STARTING, state.onApState(HotspotClientStateReducer.AP_ENABLING).availability)
        val enabled = state.onApState(HotspotClientStateReducer.AP_ENABLED)
        assertEquals(Availability.CLIENTS_UNKNOWN, enabled.availability)
        assertNull(enabled.clientCount)
        val idle = state.onClients(emptyList())
        assertEquals(Availability.IDLE, idle.availability)
        assertEquals(0, idle.clientCount)
    }

    @Test
    fun disconnectAndReconnectCallbacksUpdateCountAndDeviceMatch() {
        val state = HotspotClientStateReducer()
        state.onApState(HotspotClientStateReducer.AP_ENABLED)
        val one = state.onClients(listOf("AA-BB-CC-DD-EE-FF"))
        assertEquals(Availability.CONNECTED, one.availability)
        assertEquals(1, one.clientCount)
        assertEquals(true, one.isDeviceConnected("aa:bb:cc:dd:ee:ff"))
        assertEquals(false, one.atLeast(2))

        val two = state.onClients(listOf("aa:bb:cc:dd:ee:ff", "00:11:22:33:44:55"))
        assertEquals(2, two.clientCount)
        assertTrue(two.atLeast(2)!!)
        assertFalse(two.logSummary().contains("aa:bb"))

        val off = state.onApState(HotspotClientStateReducer.AP_DISABLED)
        assertEquals(Availability.AP_OFF, off.availability)
        assertNull(off.deviceKeys)
    }

    @Test
    fun staleClientCallbacksAreIgnoredOutsideEnabledStateAndLogsRedactKeys() {
        val state = HotspotClientStateReducer()
        state.onApState(HotspotClientStateReducer.AP_ENABLED)
        state.onClients(listOf("aa:bb:cc:dd:ee:ff"))
        val stopping = state.onApState(HotspotClientStateReducer.AP_DISABLING)
        assertEquals(Availability.STOPPING, stopping.availability)
        assertNull(state.onClients(listOf("11:22:33:44:55:66")).clientCount)
        assertTrue(redactDeviceKey("aa:bb:cc:dd:ee:ff").startsWith("device-"))
        assertFalse(redactDeviceKey("aa:bb:cc:dd:ee:ff").contains("aa:bb"))
    }
}
