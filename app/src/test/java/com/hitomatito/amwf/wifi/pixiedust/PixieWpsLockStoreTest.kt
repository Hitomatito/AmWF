/*
 * AmWF - Android WiFi Monitor Mode Controller
 * Copyright (C) 2026 Hitomatito
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.hitomatito.amwf.wifi.pixiedust

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests del codec puro y la caducidad de la memoria de APs bloqueados
 * ([PixieWpsLockStore]). Las partes con [android.content.Context] (load,
 * record, clear) quedan fuera del alcance JVM: solo se prueba lo puro.
 */
class PixieWpsLockStoreTest {

    private val now = 1_000_000L
    private val bssid = "60:6c:63:df:7e:be"

    @Test
    fun `encode y decodeAll hacen roundtrip`() {
        val entries = mapOf(
            "606C63DF7EBE" to 1_000L,
            "D8313953E71A" to 2_000L
        )

        assertEquals(entries, PixieWpsLockStore.decodeAll(PixieWpsLockStore.encode(entries)))
    }

    @Test
    fun `encode ordena por bssid para que el formato sea determinista`() {
        val encoded = PixieWpsLockStore.encode(
            mapOf(
                "D8313953E71A" to 2_000L,
                "606C63DF7EBE" to 1_000L
            )
        )

        assertEquals("606C63DF7EBE=1000\nD8313953E71A=2000", encoded)
    }

    @Test
    fun `decode descarta las entradas vencidas`() {
        val raw = PixieWpsLockStore.encode(
            mapOf(
                "606C63DF7EBE" to now - PixieWpsLockStore.LOCK_TTL_MS - 1,
                "D8313953E71A" to now - PixieWpsLockStore.LOCK_TTL_MS + 1
            )
        )

        val decoded = PixieWpsLockStore.decode(raw, now)

        assertEquals(setOf("D8313953E71A"), decoded.keys)
    }

    @Test
    fun `decodeAll conserva entradas válidas y descarta basura`() {
        val raw = listOf(
            " 606C63DF7EBE=1000 ",     // espacios alrededor: el codec es estricto
            "D8313953E71A=2000",       // claves ya normalizadas (12 hex, sin ':')
            "",
            "   ",
            "sin-separador",
            "=500",
            "XX=500",                          // bssid demasiado corto
            "60:6C:63:DF:7E:ZZ=500",           // hex inválido
            "606C63DF7EBE=no-es-numero",       // timestamp inválido
            "606C63DF7EBE=1000",
            "606C63DF7EBE = 1000"              // espacios alrededor del timestamp
        ).joinToString("\n")

        val decoded = PixieWpsLockStore.decodeAll(raw)

        // Solo sobreviven las líneas limpias; el escritor (encode) nunca
        // introduce espacios ni formato raro.
        assertEquals(
            mapOf("D8313953E71A" to 2000L, "606C63DF7EBE" to 1000L),
            decoded
        )
    }

    @Test
    fun `isLocked normaliza la bssid y respeta el ttl`() {
        val entries = mapOf("606C63DF7EBE" to now - 60_000L)

        assertTrue(PixieWpsLockStore.isLocked(entries, bssid, now))
        assertTrue(PixieWpsLockStore.isLocked(entries, "60:6C:63:DF:7E:BE", now))
        assertFalse(PixieWpsLockStore.isLocked(entries, "d8:31:39:53:e7:1a", now))
        assertFalse(
            PixieWpsLockStore.isLocked(
                entries, bssid, now, ttlMs = 59_999L
            )
        )
        assertFalse(PixieWpsLockStore.isLocked(entries, "no-es-bssid", now))
    }
}
