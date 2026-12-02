/*
 * AmWF - Android WiFi Monitor Mode Controller
 * Copyright (C) 2026 Hitomatito
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.hitomatito.amwf.wifi.pixiedust

import android.content.Context
import androidx.core.content.edit

/**
 * Memoria de APs cuyo WPS respondió Setup Locked (`config_error=15`).
 *
 * El badge «WPS» del escaneo viene del beacon y va con retraso frente a la
 * realidad: un AP bloqueado sigue anunciándose auditable y la única forma de
 * descubrirlo es gastar una auditoría. Esta memoria registra la BSSID cuando
 * una auditoría termina en NACK-15 para que el selector la pinte como
 * bloqueada de inmediato (chip «Bloqueado», fuera del contador de auditables).
 *
 * Dos salidas honestas:
 *  - [LOCK_TTL_MS]: el bloqueo del router se limpia con el tiempo o con un
 *    reinicio que AmWF no ve, así que la entrada caduca sola.
 *  - Evidencia contraria: una sesión que capturó material completo
 *    (`config_error=18`, PIN de sonda incorrecto) o tuvo éxito demuestra que
 *    el AP ya no está bloqueado; [clear] borra la entrada antes de tiempo.
 *
 * Las claves van normalizadas con [M3Parser.normalizeBssid] (12 hex, sin
 * `:`), igual que en el resto de la app, para que el origen del BSSID
 * (escaneo, selección, runner) no afecte al cruce.
 */
internal object PixieWpsLockStore {

    private const val PREFS = "amwf_pixie_wps_locks"
    private const val KEY_ENTRIES = "setup_locked_bssids"

    /** Cuánto se recuerda un bloqueo observado. Los routers liberan el candado
     *  en minutos-horas; pasado el plazo, un AP que siga bloqueado se vuelve a
     *  registrar con la siguiente auditoría fallida. */
    const val LOCK_TTL_MS = 30L * 60_000L

    /** Código WPS `config_error` con el que el AP declara el setup bloqueado. */
    const val WPS_CONFIG_ERROR_SETUP_LOCKED = 15

    /** Código WPS `config_error=18`: NACK a un PIN de sonda incorrecto DESPUÉS
     *  de entregar el material completo del handshake. Prueba que el AP no
     *  está bloqueado (véase M3Parser). */
    const val WPS_CONFIG_ERROR_HANDSHAKE_DELIVERED = 18

    /** Codec puro, una entrada por línea `bssid=timestamp`, ordenadas por BSSID. */
    fun encode(entries: Map<String, Long>): String =
        entries.entries.sortedBy { it.key }.joinToString("\n") { "${it.key}=${it.value}" }

    /** Parseo puro sin filtrar: descarta líneas vacías, malformadas y BSSIDs
     *  inválidos; conserva las vencidas (el filtrado por tiempo es de [decode]). */
    fun decodeAll(raw: String): Map<String, Long> =
        raw.lineSequence().mapNotNull { line ->
            val idx = line.indexOf('=')
            if (idx <= 0) return@mapNotNull null
            val bssid = M3Parser.normalizeBssid(line.take(idx)) ?: return@mapNotNull null
            val stamp = line.substring(idx + 1).toLongOrNull() ?: return@mapNotNull null
            bssid to stamp
        }.toMap()

    /** Como [decodeAll] pero descarta las entradas con más de [ttlMs] de antigüedad. */
    fun decode(raw: String, now: Long, ttlMs: Long = LOCK_TTL_MS): Map<String, Long> =
        decodeAll(raw).filter { (_, stamp) -> now - stamp < ttlMs }

    /** true si la BSSID (sin normalizar) tiene un bloqueo vigente. */
    fun isLocked(
        entries: Map<String, Long>,
        bssid: String,
        now: Long,
        ttlMs: Long = LOCK_TTL_MS
    ): Boolean {
        val key = M3Parser.normalizeBssid(bssid) ?: return false
        val stamp = entries[key] ?: return false
        return now - stamp < ttlMs
    }

    /** BSSIDs con bloqueo vigente para el overlay del selector. */
    fun load(context: Context, now: Long): Set<String> =
        decode(currentRaw(context), now).keys

    /** Registra o re-estampa el bloqueo de una BSSID. Commit síncrono: igual
     *  que los marcadores de restauración, debe sobrevivir un kill inmediato. */
    fun record(context: Context, bssid: String, now: Long) {
        val key = M3Parser.normalizeBssid(bssid) ?: return
        val entries = decodeAll(currentRaw(context)) + (key to now)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit(commit = true) {
            putString(KEY_ENTRIES, encode(entries))
        }
    }

    /** Borra la entrada de una BSSID (la auditoría posterior demostró que el
     *  AP ya negocia). No falla si no existía. */
    fun clear(context: Context, bssid: String) {
        val key = M3Parser.normalizeBssid(bssid) ?: return
        val entries = decodeAll(currentRaw(context)) - key
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit(commit = true) {
            putString(KEY_ENTRIES, encode(entries))
        }
    }

    private fun currentRaw(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_ENTRIES, "").orEmpty()
}
