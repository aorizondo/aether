package com.aether.app.agent

import org.junit.Assert.assertEquals
import org.junit.Test

class AutomationCeilingTest {
    @Test fun `the stricter of the passed and the stored mode wins`() {
        assertEquals(PermissionMode.CONFIRM_RISKY, AutomationCeiling.apply(PermissionMode.FULL_AUTO, "CONFIRM_RISKY"))
        assertEquals(PermissionMode.CONFIRM_ALL, AutomationCeiling.apply(PermissionMode.FULL_ACCESS, "CONFIRM_ALL"))
        assertEquals(PermissionMode.CONFIRM_ALL, AutomationCeiling.apply(PermissionMode.CONFIRM_ALL, "FULL_AUTO"))
    }

    @Test fun `no stored mode leaves the passed one and an unparsable one is the strictest`() {
        assertEquals(PermissionMode.FULL_AUTO, AutomationCeiling.apply(PermissionMode.FULL_AUTO, null))
        assertEquals(PermissionMode.CONFIRM_ALL, AutomationCeiling.apply(PermissionMode.FULL_ACCESS, "nonsense"))
    }
}
