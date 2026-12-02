/*
 * AmWF - Android WiFi Monitor Mode Controller
 * Copyright (C) 2026 Hitomatito
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.hitomatito.amwf.wifi.pixiedust

/**
 * Resultado de una auditoría Pixie Dust.
 *
 * Cada auditoría termina en éxito (PIN y/o PSK recuperados) o en error
 * (objetivo no vulnerable, timeout, interfaz no disponible, fallo de binarios, etc.).
 */
sealed interface PixieDustResult {
    data class Success(
        val bssid: String,
        val ssid: String?,
        val wpsPin: String?,
        val wpaPsk: String?,
        val rawOutput: String,
    ) : PixieDustResult

    data class Failure(
        val bssid: String,
        val reason: String,
        val rawOutput: String,
        /**
         * Código WPS `config_error` con el que el AP abortó la negociación, si
         * lo hubo. 15 = Setup Locked y alimenta la memoria de APs bloqueados
         * del selector ([PixieWpsLockStore]); 18 prueba lo contrario (el AP
         * entregó el material completo). null en fallos sin sesión WPS.
         */
        val wpsConfigError: Int? = null,
    ) : PixieDustResult
}
