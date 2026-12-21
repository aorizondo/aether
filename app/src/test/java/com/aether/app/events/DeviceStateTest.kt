package com.aether.app.events

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceStateTest {
    private class Memory : DeviceState.Backing {
        val values = HashMap<String, Boolean>()
        override fun get(key: String): Boolean? = values[key]
        override fun put(key: String, value: Boolean) { values[key] = value }
        override fun remove(key: String) { values.remove(key) }
    }

    private val charging = DeviceCondition.CHARGING

    @Test fun `a transition to true is reported once`() {
        val state = DeviceState(Memory())
        assertTrue(state.record(charging, true))
        assertFalse(state.record(charging, true))
        assertEquals(true, state.get(charging))
    }

    @Test fun `unknown then true is a transition and false never is`() {
        val state = DeviceState(Memory())
        assertFalse(state.record(charging, false))
        assertTrue(state.record(charging, true))
        assertFalse(state.record(charging, false))
        assertEquals(false, state.get(charging))
        assertTrue(state.record(charging, true))
    }

    @Test fun `a baseline of false is stored and a baseline of true only while unknown`() {
        val state = DeviceState(Memory())
        state.seed(charging, true)
        assertEquals(true, state.get(charging))
        state.seed(charging, false)
        assertEquals(false, state.get(charging))
        // A pending false to true transition stays deliverable after a true baseline.
        state.seed(charging, true)
        assertEquals(false, state.get(charging))
        assertTrue(state.record(charging, true))
    }

    @Test fun `a baseline never reports a transition, so the worker and the monitor cannot both emit`() {
        val state = DeviceState(Memory())
        state.seed(charging, true)
        // The worker sees true again: nothing new.
        assertFalse(state.record(charging, true))
    }

    @Test fun `conditions are independent and clear forgets the value`() {
        val state = DeviceState(Memory())
        assertTrue(state.record(DeviceCondition.UNMETERED, true))
        assertNull(state.get(charging))
        state.clear(DeviceCondition.UNMETERED)
        assertNull(state.get(DeviceCondition.UNMETERED))
        assertTrue(state.record(DeviceCondition.UNMETERED, true))
    }

    @Test fun `condition names are stable`() {
        assertEquals("app-event-charging", DeviceCondition.CHARGING.workName)
        assertEquals("app-event-unmetered", DeviceCondition.UNMETERED.workName)
        assertEquals(AppEvents.DEVICE_CHARGING, DeviceCondition.CHARGING.event)
        assertEquals(AppEvents.DEVICE_NETWORK, DeviceCondition.UNMETERED.event)
    }

    @Test fun `reset overwrites a stale value so the first arm takes the real one`() {
        val state = DeviceState(Memory())
        state.record(charging, false)
        state.seed(charging, true)
        assertEquals(false, state.get(charging))
        state.reset(charging, true)
        assertEquals(true, state.get(charging))
        // Charging already, so a later observation of true is no transition.
        assertFalse(state.record(charging, true))
    }

    @Test fun `a true that was never published is forgotten so the next run delivers it`() {
        val state = DeviceState(Memory())
        assertTrue(state.record(charging, true))
        state.reset(charging, false)
        assertTrue(state.record(charging, true))
    }
}
