package com.github.voxqon.xposed.autoflow.engine

import com.github.voxqon.xposed.autoflow.model.Condition
import com.github.voxqon.xposed.autoflow.model.ConditionType
import com.github.voxqon.xposed.autoflow.model.GeofenceSpec
import org.junit.Assert.*
import org.junit.Test

class RuntimeDiagnosticsTest {
    @Test fun unobservedSwitchesAndExpiringLocationsAreUnknown() {
        val state = StateStore()
        val location = Condition(ConditionType.LOCATION_ON, "off")
        val fence = Condition(ConditionType.GEOFENCE, "31,121,200", "outside")
        val tick = Event(EventTypes.TICK)
        assertNull(RuntimeDiagnostics.condition(location, tick, state, emptySet(), 0, 0))
        assertEquals(true, RuntimeDiagnostics.condition(location, tick, state, setOf(EventTypes.LOCATION), 0, 0))
        state.locationOn = true
        state.noteGeofence(requireNotNull(GeofenceSpec.parse(fence.param)).id, "inside", 1)
        assertEquals(false, RuntimeDiagnostics.condition(fence, tick, state, emptySet(), 1, 0))
        assertNull(RuntimeDiagnostics.condition(fence, tick, state, emptySet(), 120_002, 0))
    }

    @Test fun logicAndHeartbeatPreserveUnknown() {
        assertNull(RuntimeDiagnostics.any(listOf(null, false)))
        assertEquals(true, RuntimeDiagnostics.any(listOf(null, true)))
        assertNull(RuntimeDiagnostics.all(listOf(null, true)))
        assertEquals(false, RuntimeDiagnostics.all(listOf(null, false)))
        assertFalse(RuntimeDiagnostics.isFresh(-1))
        assertFalse(RuntimeDiagnostics.isFresh(RuntimeDiagnostics.MAX_AGE + 1))
        assertTrue(RuntimeDiagnostics.isFresh(RuntimeDiagnostics.MAX_AGE))
    }
}
