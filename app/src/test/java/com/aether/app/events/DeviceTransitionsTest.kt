package com.aether.app.events

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceTransitionsTest {
    @Test fun `plugged values map to names`() {
        assertEquals("ac", DeviceTransitions.pluggedName(1))
        assertEquals("usb", DeviceTransitions.pluggedName(2))
        assertEquals("wireless", DeviceTransitions.pluggedName(4))
        assertEquals("dock", DeviceTransitions.pluggedName(8))
        assertEquals("none", DeviceTransitions.pluggedName(0))
    }

    @Test fun `battery percent is clamped and unknown values give minus one`() {
        assertEquals(50, DeviceTransitions.percent(50, 100))
        assertEquals(25, DeviceTransitions.percent(1, 4))
        assertEquals(-1, DeviceTransitions.percent(-1, 100))
        assertEquals(-1, DeviceTransitions.percent(10, 0))
        assertEquals(100, DeviceTransitions.percent(120, 100))
    }

    @Test fun `the change gate never fires for the baseline and fires once per change`() {
        val gate = DeviceTransitions.ChangeGate(false)
        assertFalse(gate.changed(false))
        assertTrue(gate.changed(true))
        assertFalse(gate.changed(true))
        assertTrue(gate.changed(false))
    }

    @Test fun `charging and network events carry depth zero`() {
        val charging = DeviceTransitions.chargingEvent(true, "usb", 80)
        assertEquals(AppEvents.DEVICE_CHARGING, charging.name)
        assertEquals(0, charging.depth)
        val data: JsonObject = charging.data
        assertEquals(JsonPrimitive(true), data["charging"])
        assertEquals(JsonPrimitive("usb"), data["plugged"])
        assertEquals(JsonPrimitive(80), data["batteryPercent"])
        assertEquals(JsonPrimitive(0), data["depth"])

        val network = DeviceTransitions.networkEvent(NetworkState(connected = true, unmetered = false))
        assertEquals(AppEvents.DEVICE_NETWORK, network.name)
        assertEquals(JsonPrimitive(false), network.data["unmetered"])
        assertEquals(JsonPrimitive(0), network.data["depth"])
    }
}
