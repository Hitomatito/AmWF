/*
 * AmWF - Android WiFi Monitor Mode Controller
 * Copyright (C) 2026 Hitomatito
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.hitomatito.amwf.wifi.pixiedust

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PixieVaultStoreInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val prefs = context.getSharedPreferences("pixie_vault_store", 0)
    private val testBssids = listOf("02:00:00:00:00:01", "02:00:00:00:00:02")

    @After
    fun removeTestEntries() {
        prefs.edit().apply {
            testBssids.forEach { remove("net_$it") }
        }.commit()
    }

    @Test
    fun saveEncryptsAndLoadDecryptsVaultEntry() {
        val password = "device-test-secret-987"
        val entry = PixieVaultEntry(testBssids[0], "Instrumented test", password, 1234L)

        assertTrue(PixieVaultStore.save(context, entry))
        val stored = prefs.getString("net_${testBssids[0]}", null)
        assertNotNull(stored)
        assertTrue(stored!!.startsWith("vault-enc-v1:"))
        assertFalse(stored.contains(password))

        val loaded = PixieVaultStore.loadAll(context)
        assertFalse(loaded.migrationFailed)
        assertEquals(entry, loaded.entries.single())
    }

    @Test
    fun loadMigratesLegacyPlaintextEntry() {
        val password = "legacy-device-test-secret"
        val legacy = "vault-v1\nssid=Legacy test\npsk=$password\nat=5678\n"
        prefs.edit().putString("net_${testBssids[1]}", legacy).commit()

        val loaded = PixieVaultStore.loadAll(context)
        val stored = prefs.getString("net_${testBssids[1]}", null)

        assertFalse(loaded.migrationFailed)
        assertEquals(password, loaded.entries.single().wpaPsk)
        assertNotNull(stored)
        assertTrue(stored!!.startsWith("vault-enc-v1:"))
        assertFalse(stored.contains(password))
    }
}
