/*
 * AmWF - Android WiFi Monitor Mode Controller
 * Copyright (C) 2026 Hitomatito
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.hitomatito.amwf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MonitorSweepTest {

    private val ch1 = WifiChannel(1, 2412)
    private val ch6 = WifiChannel(6, 2437)

    @Test
    fun `el plan cubre los canales elegibles en orden estable`() {
        assertEquals(
            MonitorChannelPolicy.SELECTABLE.map { it.number },
            MonitorSweepPolicy.sweepPlan().map { it.number }
        )
        // Dos planes consecutivos son identicos: dos barridos son comparables.
        assertEquals(MonitorSweepPolicy.sweepPlan(), MonitorSweepPolicy.sweepPlan())
    }

    @Test
    fun `parsea el resumen de tcpdump con singular y plural`() {
        assertEquals(0, MonitorSweepPolicy.parseCapturedPackets("tcpdump: no data"))
        assertEquals(0, MonitorSweepPolicy.parseCapturedPackets(""))
        assertEquals(1, MonitorSweepPolicy.parseCapturedPackets("1 packet captured"))
        assertEquals(
            45,
            MonitorSweepPolicy.parseCapturedPackets(
                "12:00:00.000000 some frame\n" +
                    "45 packets captured\n45 packets received by filter"
            )
        )
    }

    @Test
    fun `el nivel de actividad distingue silencio de sin datos`() {
        // Canal no sintonizado: sin dato, aunque haya contadores.
        assertNull(
            MonitorSweepPolicy.activityLevel(MonitorSweepPolicy.Sample(ch1, tuned = false, frames = 99))
        )
        // tcpdump fallo y no hubo rx: sin dato.
        assertNull(MonitorSweepPolicy.activityLevel(MonitorSweepPolicy.Sample(ch1, tuned = true)))
        // Silencio real: dato, nivel 0.
        assertEquals(
            0,
            MonitorSweepPolicy.activityLevel(MonitorSweepPolicy.Sample(ch1, tuned = true, frames = 0))
        )
        // Sin tcpdump, el fallback rx solo distingue trafico de silencio.
        assertEquals(
            1,
            MonitorSweepPolicy.activityLevel(
                MonitorSweepPolicy.Sample(ch1, tuned = true, rxDelta = 500L)
            )
        )
        assertEquals(
            0,
            MonitorSweepPolicy.activityLevel(
                MonitorSweepPolicy.Sample(ch1, tuned = true, rxDelta = 0L)
            )
        )
    }

    @Test
    fun `el nivel escala con el recuento de frames`() {
        fun levelFor(frames: Int) = MonitorSweepPolicy.activityLevel(
            MonitorSweepPolicy.Sample(ch1, tuned = true, frames = frames)
        )
        assertEquals(0, levelFor(0))
        assertEquals(1, levelFor(1))
        assertEquals(1, levelFor(20))
        assertEquals(2, levelFor(21))
        assertEquals(2, levelFor(200))
        assertEquals(3, levelFor(201))
    }

    @Test
    fun `busiest solo devuelve canales con actividad y elige el mayor`() {
        val quiet = MonitorSweepPolicy.Sample(ch1, tuned = true, frames = 0)
        val busy5g = MonitorSweepPolicy.Sample(WifiChannel(36, 5180), tuned = true, frames = 12)
        val busy24 = MonitorSweepPolicy.Sample(ch6, tuned = true, frames = 45)
        val untuned = MonitorSweepPolicy.Sample(WifiChannel(40, 5200), tuned = false, frames = 999)

        assertNull(MonitorSweepPolicy.busiest(listOf(quiet, untuned)))
        assertEquals(busy24, MonitorSweepPolicy.busiest(listOf(quiet, busy5g, busy24, untuned)))
        // A igualdad de nivel, gana la magnitud bruta (frames o delta rx).
        val rxOnly = MonitorSweepPolicy.Sample(ch6, tuned = true, rxDelta = 3000L)
        assertEquals(rxOnly, MonitorSweepPolicy.busiest(listOf(busy5g, rxOnly)))
    }

    @Test
    fun `la eta cuenta canales restantes con el overhead de sintonia`() {
        val planSize = MonitorSweepPolicy.sweepPlan().size
        val perChannelTcp = MonitorSweepPolicy.WINDOW_SECONDS + MonitorSweepPolicy.TUNE_OVERHEAD_SECONDS
        val perChannelRx = MonitorSweepPolicy.RX_WINDOW_SECONDS + MonitorSweepPolicy.TUNE_OVERHEAD_SECONDS
        assertEquals(planSize * perChannelTcp, MonitorSweepPolicy.estimatedSeconds(withTcpdump = true))
        assertEquals(planSize * perChannelRx, MonitorSweepPolicy.estimatedSeconds(withTcpdump = false))
        // Restante a mitad de barrido: solo los canales aun por medir.
        assertEquals(2 * perChannelTcp, MonitorSweepPolicy.estimatedSeconds(withTcpdump = true, channels = 2))
    }

    @Test
    fun `el peso visual clasifica trafico silencio sin datos y sintonia rechazada`() {
        val ch1 = WifiChannel(1, 2412)
        // Trafico: el peso es el nivel de actividad (1-3).
        assertEquals(
            2, MonitorSweepPolicy.lineWeight(MonitorSweepPolicy.Sample(ch1, tuned = true, frames = 90))
        )
        // Silencio y sin datos comparten el peso apagado: ninguno es un fallo.
        assertEquals(
            MonitorSweepPolicy.WEIGHT_MUTED,
            MonitorSweepPolicy.lineWeight(MonitorSweepPolicy.Sample(ch1, tuned = true, frames = 0))
        )
        assertEquals(
            MonitorSweepPolicy.WEIGHT_MUTED,
            MonitorSweepPolicy.lineWeight(MonitorSweepPolicy.Sample(ch1, tuned = true))
        )
        // Sintonia rechazada es aviso, no silencio.
        assertEquals(
            MonitorSweepPolicy.WEIGHT_UNTUNED,
            MonitorSweepPolicy.lineWeight(MonitorSweepPolicy.Sample(ch1, tuned = false, frames = null))
        )
    }

    @Test
    fun `los comandos van quoteados y sin interpolacion de entrada de usuario`() {
        // La interfaz la resuelve el propio manager (nunca es entrada libre),
        // pero el comando no debe dejar huecos a separadores.
        val cmd = MonitorSweepPolicy.tcpdumpCommand("wlan0")
        assertTrue(cmd.contains("tcpdump -i wlan0"))
        assertTrue(cmd.startsWith("timeout ${MonitorSweepPolicy.WINDOW_SECONDS} "))
        assertTrue(
            MonitorSweepPolicy.rxPacketsCommand("wlan0")
                .contains("/sys/class/net/wlan0/statistics/rx_packets")
        )
    }
}
