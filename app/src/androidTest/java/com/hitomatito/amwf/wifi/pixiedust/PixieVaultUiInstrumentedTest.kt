/*
 * AmWF - Android WiFi Monitor Mode Controller
 * Copyright (C) 2026 Hitomatito
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.hitomatito.amwf.wifi.pixiedust

import android.view.WindowManager
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.hitomatito.amwf.R
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PixieVaultUiInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val entry = PixieVaultEntry(
        bssid = "02:00:00:00:00:03",
        ssid = "AmWF vault UI test",
        wpaPsk = "temporary-ui-test-secret",
        obtainedAtMs = 123456789L
    )

    @After
    fun removeTestEntry() {
        PixieVaultStore.delete(context, entry.bssid)
    }

    @Test
    fun openingVaultCredentialDisplaysItInSecureActivityWindow() {
        assertTrue(PixieVaultStore.save(context, entry))

        ActivityScenario.launch(PixieDustActivity::class.java).use { scenario ->
            onView(withText(entry.ssid)).check(matches(isDisplayed())).perform(click())
            onView(withId(R.id.tvVaultPsk)).check(matches(isDisplayed()))
            onView(withId(R.id.tvVaultPsk)).check(matches(withText(entry.wpaPsk)))
            scenario.onActivity { activity ->
                assertTrue(
                    "Credential screen must block screenshots and recents previews",
                    activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0
                )
            }
        }
    }
}
