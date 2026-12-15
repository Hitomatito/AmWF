/*
 * AmWF - Android WiFi Monitor Mode Controller
 * Copyright (C) 2026 Hitomatito
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.hitomatito.amwf.wifi.pixiedust

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.hitomatito.amwf.ShellExecutor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PixieAttackRestoreInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private var originalWifiState: Boolean? = null

    @After
    fun restoreOriginalWifiStateAndClearTestMarker() {
        PixieAttackRestore.markAttackFinished()
        when (originalWifiState) {
            true -> {
                ShellExecutor.execRoot("svc wifi enable")
                waitForWifiState(expected = true, timeoutMs = 20_000)
            }
            false -> ShellExecutor.execRoot("svc wifi disable")
            null -> Unit
        }
        PixieAttackRestore.clear(context)
    }

    @Test
    fun pendingRestoreReenablesWifiAndClearsMarkerAfterConfirmation() {
        val initial = readWifiState()
        originalWifiState = initial
        assumeTrue("Requires WiFi initially enabled to preserve device state", initial == true)
        PixieAttackRestore.clear(context)

        try {
            PixieAttackRestore.markWifiDisabled(context)
            val disabled = ShellExecutor.execRoot("svc wifi disable")
            assertEquals("svc wifi disable should succeed", 0, disabled.exitCode)
            assertTrue("WiFi should turn off before restore", waitForWifiState(false, 20_000))

            assertTrue(PixieAttackRestore.restoreIfPending(context))
            assertFalse(PixieAttackRestore.isPending(context))
            assertTrue("WiFi should be confirmed enabled after restore", waitForWifiState(true, 20_000))
        } finally {
            // Keep the device usable even if a restore assertion fails.
            ShellExecutor.execRoot("svc wifi enable")
            waitForWifiState(expected = true, timeoutMs = 20_000)
            PixieAttackRestore.markAttackFinished()
            PixieAttackRestore.clear(context)
        }
    }

    private fun waitForWifiState(expected: Boolean, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (readWifiState() == expected) return true
            Thread.sleep(500)
        }
        return readWifiState() == expected
    }

    private fun readWifiState(): Boolean? {
        val framework = ShellExecutor.execRoot(
            "dumpsys wifi 2>/dev/null | grep -m1 -i -E 'Wi-?Fi is'",
            timeoutMs = 5_000
        ).output
        val setting = ShellExecutor.execRoot("settings get global wifi_on", timeoutMs = 3_000).output
        return WifiRestore.combinedEnabled(
            WifiRestore.isEnabled(framework),
            WifiRestore.parseWifiOnSetting(setting)
        )
    }
}
