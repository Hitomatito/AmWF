package com.hitomatito.amwf

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MainActivityToggleTest {

    @Test
    fun `unverified check locks enabling monitor mode but keeps disable and retry`() {
        assertFalse(toggleEnabledForState(false, MonitorMode.MANAGED))
        assertTrue(toggleEnabledForState(false, MonitorMode.MONITOR))
        assertTrue(toggleEnabledForState(false, MonitorMode.UNKNOWN))
    }

    @Test
    fun `verified check leaves every mode actionable`() {
        assertTrue(toggleEnabledForState(true, MonitorMode.MANAGED))
        assertTrue(toggleEnabledForState(true, MonitorMode.MONITOR))
        assertTrue(toggleEnabledForState(true, MonitorMode.UNKNOWN))
    }

    @Test
    fun `WPS audit requires normal mode because scanning needs framework WiFi`() {
        assertTrue(pixieAuditNeedsNormalMode(MonitorMode.MONITOR))
        assertFalse(pixieAuditNeedsNormalMode(MonitorMode.MANAGED))
        assertFalse(pixieAuditNeedsNormalMode(MonitorMode.UNKNOWN))
    }

    @Test
    fun `WPS audit is blocked while a radio operation or restoration is active`() {
        assertTrue(pixieAuditBlockedByRadioOperation(true, false, false, false))
        assertTrue(pixieAuditBlockedByRadioOperation(false, true, false, false))
        assertTrue(pixieAuditBlockedByRadioOperation(false, false, true, false))
        assertTrue(pixieAuditBlockedByRadioOperation(false, false, false, true))
        assertFalse(pixieAuditBlockedByRadioOperation(false, false, false, false))
    }
}
