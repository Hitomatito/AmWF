/*
 * AmWF - Android WiFi Monitor Mode Controller
 * Copyright (C) 2026 Hitomatito
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.hitomatito.amwf.wifi.pixiedust

import android.annotation.SuppressLint
import android.content.Context
import androidx.core.content.edit
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Bóveda de credenciales recuperadas: cada auditoría que termina con clave
 * WPA se persiste aquí para que el usuario pueda verla de nuevo, copiarla y
 * compartirla como QR sin repetir la auditoría.
 *
 * La clave primaria es el BSSID (un mismo AP auditado dos veces actualiza su
 * entrada en lugar de duplicarla). Las credenciales viven en las prefs
 * PRIVADAS de la app (MODE_PRIVATE), nunca en almacenamiento compartido, y
 * este archivo no las loguea: el registro de sesión ya las muestra y los
 * logs de auditoría ya las persisten en /sdcard con su aviso.
 *
 * El códec es puro (línea a línea, con escape) y unit-testeable en JVM; la
 * decodificación es estricta: una entrada malformada se trata como ausente y
 * no tumba el resto de la bóveda.
 */
/**
 * Una clave WPA recuperada por una auditoría exitosa. Modelo público: viaja
 * en el estado UI; la implementación que la persiste es [PixieVaultStore].
 */
data class PixieVaultEntry(
    val bssid: String,
    val ssid: String,
    val wpaPsk: String,
    val obtainedAtMs: Long
)

internal data class VaultLoadResult(
    val entries: List<PixieVaultEntry>,
    val migrationFailed: Boolean
)

internal object PixieVaultStore {
    private const val PREFS = "pixie_vault_store"
    private const val KEY_PREFIX = "net_"
    private const val KEY_ALIAS = "amwf_pixie_vault_aes"
    private const val ENCRYPTED_PREFIX = "vault-enc-v1:"
    private const val ANDROID_KEY_STORE = "AndroidKeyStore"
    private const val AES_GCM = "AES/GCM/NoPadding"
    private const val GCM_TAG_BITS = 128

    /** Encrypts before writing; on failure no plaintext fallback is used. */
    // commit() provides the Boolean durability result used to report storage
    // failures; callers run this on the IO dispatcher.
    @SuppressLint("ApplySharedPref", "UseKtx")
    fun save(context: Context, entry: PixieVaultEntry): Boolean {
        if (!isValidBssid(entry.bssid)) return false
        return try {
            val encrypted = encrypt(encodeEntry(entry)) ?: return false
            prefs(context).edit()
                .putString(KEY_PREFIX + entry.bssid.lowercase(), encrypted)
                .commit()
        } catch (_: Exception) {
            false
        }
    }

    fun delete(context: Context, bssid: String) {
        if (!isValidBssid(bssid)) return
        prefs(context).edit(commit = true) { remove(KEY_PREFIX + bssid.lowercase()) }
    }

    /** Reads encrypted entries and migrates legacy plaintext entries in place. */
    fun loadAll(context: Context): VaultLoadResult {
        val preferences = prefs(context)
        var migrationFailed = false
        val entries = preferences.all.entries
            .filter { it.key.startsWith(KEY_PREFIX) }
            .mapNotNull { (key, raw) ->
                val bssid = key.removePrefix(KEY_PREFIX)
                if (!isValidBssid(bssid)) return@mapNotNull null
                val value = raw as? String ?: return@mapNotNull null
                if (value.startsWith(ENCRYPTED_PREFIX)) {
                    val plaintext = decrypt(value)
                    if (plaintext == null) {
                        migrationFailed = true
                        null
                    } else {
                        decodeEntry(plaintext)?.copy(bssid = bssid)
                            ?: run { migrationFailed = true; null }
                    }
                } else {
                    val legacyEntry = decodeEntry(value)?.copy(bssid = bssid)
                        ?: return@mapNotNull null
                    val encrypted = try { encrypt(value) } catch (_: Exception) { null }
                    if (encrypted == null) {
                        migrationFailed = true
                    } else {
                        val persisted = preferences.edit()
                            .putString(key, encrypted)
                            .commit()
                        if (!persisted) migrationFailed = true
                    }
                    legacyEntry
                }
            }
            .sortedByDescending { it.obtainedAtMs }
        return VaultLoadResult(entries, migrationFailed)
    }

    /** Un BSSID no validado jamás llega a ser clave de prefs o de comando. */
    fun isValidBssid(bssid: String): Boolean =
        Regex("^([0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}$").matches(bssid)

    private fun encrypt(plaintext: String): String {
        val cipher = Cipher.getInstance(AES_GCM)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val packed = cipher.iv + ciphertext
        return ENCRYPTED_PREFIX + Base64.encodeToString(packed, Base64.NO_WRAP)
    }

    private fun decrypt(envelope: String): String? {
        return try {
            val packed = Base64.decode(envelope.removePrefix(ENCRYPTED_PREFIX), Base64.NO_WRAP)
            if (packed.size <= 12 + GCM_TAG_BITS / 8) return null
            val iv = packed.copyOfRange(0, 12)
            val ciphertext = packed.copyOfRange(12, packed.size)
            val cipher = Cipher.getInstance(AES_GCM)
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(ciphertext), Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    @Synchronized
    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEY_STORE).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEY_STORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}

// ---------------------------------------------------------------------------
// Códec puro (sin Android): las funciones son internal para los tests JVM.
// Mismo formato que CompatResultStore: la primera «=» separa clave y valor,
// el escape es de un solo pase y la decodificación es estricta.
// ---------------------------------------------------------------------------

private const val ENTRY_HEADER = "vault-v1"

/** Escapa lo estructural: barra invertida, salto de línea y tubería. */
private fun esc(value: String): String = value
    .replace("\\", "\\\\")
    .replace("\n", "\\n")
    .replace("|", "\\p")

private fun unesc(value: String): String {
    val out = StringBuilder(value.length)
    var cursor = 0
    while (cursor < value.length) {
        val ch = value[cursor]
        if (ch == '\\' && cursor + 1 < value.length) {
            when (value[cursor + 1]) {
                'n' -> out.append('\n')
                'p' -> out.append('|')
                else -> out.append(value[cursor + 1])
            }
            cursor += 2
        } else {
            out.append(ch)
            cursor += 1
        }
    }
    return out.toString()
}

internal fun encodeEntry(entry: PixieVaultEntry): String = buildString {
    appendLine(ENTRY_HEADER)
    appendLine("ssid=${esc(entry.ssid)}")
    appendLine("psk=${esc(entry.wpaPsk)}")
    appendLine("at=${entry.obtainedAtMs}")
}

internal fun decodeEntry(raw: String): PixieVaultEntry? {
    // lineSequence emite una última línea vacía cuando el texto acaba en \n;
    // además el XmlSerializer de SharedPreferences indenta esa línea. Es el
    // terminador del formato, no contenido: una línea en blanca INTERNA sigue
    // siendo inválida y anula la entrada.
    val lines = raw.lineSequence().toList().dropLastWhile { it.isBlank() }
    // Formato actual: 4 líneas. Se siguen leyendo las entradas de 5 líneas
    // guardadas antes de retirar el PIN de la bóveda; el campo pin se ignora.
    if (lines.size !in 4..5 || lines.first() != ENTRY_HEADER) return null

    val scalars = mutableMapOf<String, String>()
    for (line in lines.drop(1)) {
        val key = line.substringBefore("=", "")
        val value = line.substringAfter("=", "")
        if (key.isEmpty() || key !in setOf("ssid", "psk", "at", "pin")) return null
        if (key != "pin") scalars[key] = value
    }
    // Comprobar las claves requeridas antes de getValue: una entrada con claves
    // duplicadas podría dejar fuera «psk» y lanzar NoSuchElementException
    // fuera del catch al cargar la bóveda en el ViewModel.
    if (!scalars.containsKey("ssid") || !scalars.containsKey("psk") ||
        !scalars.containsKey("at")
    ) return null

    return try {
        val ssid = unesc(scalars.getValue("ssid"))
        val psk = unesc(scalars.getValue("psk"))
        val at = scalars.getValue("at").toLongOrNull() ?: error("bad at")
        // Una entrada sin SSID ni clave no tiene sentido en la bóveda.
        if (ssid.isBlank() || psk.isBlank()) return null
        PixieVaultEntry(
            bssid = "", // lo aporta la clave de prefs; no se serializa
            ssid = ssid,
            wpaPsk = psk,
            obtainedAtMs = at
        )
    } catch (_: IllegalStateException) {
        null
    }
}
