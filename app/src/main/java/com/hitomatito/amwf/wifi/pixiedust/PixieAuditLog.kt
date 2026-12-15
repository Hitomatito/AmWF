/*
 * AmWF - Android WiFi Monitor Mode Controller
 * Copyright (C) 2026 Hitomatito
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.hitomatito.amwf.wifi.pixiedust

import android.content.Context
import android.os.Build
import android.os.Environment
import com.hitomatito.amwf.ShellExecutor
import java.io.File
import java.text.Normalizer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Persistencia del log de auditoría de Pixie Dust.
 *
 * El archivo conserva material técnico de la auditoría. Las credenciales
 * recuperadas se excluyen del registro persistido. [PixieDustRunner] debe
 * llamar a [persist] en todos los caminos de salida del ataque.
 */
internal object PixieAuditLog {

    data class DeleteResult(val deleted: Int, val failed: Boolean)

    /** Datos del objetivo que acompañan a todo log de auditoría. */
    data class Target(
        val bssid: String,
        val ssid: String?,
        val freqMHz: Int?,
        val interfaceName: String,
        /** Señal (RSSI) del objetivo al seleccionarlo, en dBm. */
        val levelDbm: Int? = null
    )

    /**
     * Un hito de tiempo del ataque (nanosegundos monotónicos de
     * `System.nanoTime`). El resumen del log deriva duraciones entre hitos;
     * si una etiqueta se repite entre rondas, gana la última ocurrencia.
     */
    data class AuditTiming(val label: String, val elapsedNs: Long)

    /**
     * Datos estructurados del ataque que de otro modo quedan dispersos en
     * los eventos: rondas usadas, tipo de escaneo y modo de pixiewps. Los
     * pinta [buildAuditSummaryLines] en la sección «Resumen» para que el
     * análisis cruzado de muchos logs sea un simple grep.
     */
    data class Summary(
        val timings: List<AuditTiming>,
        val roundsUsed: Int,
        val maxRounds: Int,
        /** true si el objetivo traía frecuencia (escaneo dirigido `freq_list`). */
        val directedScan: Boolean,
        /** true si se consumió la ronda de rescate full-band. */
        val fullBandFallbackUsed: Boolean,
        /** Modo de pixiewps de la última ronda que llegó a ejecutarse. */
        val pixiewpsMode: Int?
    )

    private const val TAG = "PixieAuditLog"

    /**
     * Guarda el estado y los logs del ataque Pixie Dust en
     * /sdcard/AmWF/pixie-logs/ para análisis offline.
     *
     * La escritura se hace con `su` porque en Android 11+ la app no puede
     * crear directorios arbitrarios en /sdcard sin MANAGE_EXTERNAL_STORAGE.
     * Si el dispositivo no tiene root o /sdcard no está disponible, se cae
     * de regreso al directorio privado de la app (filesDir/pixie-logs), que
     * no se borra al limpiar la caché.
     *
     * El fichero contiene:
     *   - Marca de tiempo formateada
     *   - BSSID, SSID, frecuencia, señal e interfaz del objetivo
     *   - Versión de la app y Android/dispositivo (correlaciona logs con código)
     *   - Resultado (éxito/falla) y razón
     *   - Estado del resultado, sin copiar las credenciales recuperadas
     *   - Eventos de la app y salida cruda de wpa_supplicant/wpa_cli/pixiewps
     *   - Resumen final con duraciones por fase, rondas y modo de pixiewps
     */
    fun persist(
        context: Context,
        result: PixieDustResult?,
        target: Target,
        eventLines: List<String>,
        rawLines: List<String>,
        summary: Summary,
        log: (String) -> Unit
    ) {
        // El nombre de la red abre el fichero (es lo que el usuario reconoce de
        // un vistazo al listar la carpeta); la fecha y el BSSID van detrás:
        // la fecha ordena sesiones del mismo AP y el BSSID desambigua bandas
        // del mismo router. Sin UUID: dos auditorías del mismo AP no pueden
        // terminar en el mismo segundo (cada una dura >=10 s), así que un
        // nombre a resolución de segundos nunca pisa a otro.
        val timeText = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = buildAuditLogFileName(timeText, target.ssid, target.bssid)

        val content = buildString {
            appendLine("=== AmWF Pixie Dust Audit Log ===")
            appendLine("Aviso: contiene identificadores del objetivo y material técnico WPS; protégelo.")
            appendLine("Fecha: ${Date()}")
            appendLine("BSSID: ${target.bssid}")
            appendLine("SSID: ${target.ssid?.takeIf { it.isNotBlank() } ?: "(desconocido)"}")
            appendLine("Frecuencia: ${target.freqMHz?.let { "$it MHz" } ?: "(desconocida)"}")
            appendLine("Señal: ${target.levelDbm?.let { "$it dBm" } ?: "(desconocida)"}")
            appendLine("Interfaz: ${target.interfaceName}")
            appendLine("Arquitectura: ${Build.SUPPORTED_ABIS.firstOrNull() ?: "desconocida"}")
            appendLine("Versión: ${appVersionLabel(context)}")
            appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine("Dispositivo: ${Build.MODEL}")
            when (result) {
                is PixieDustResult.Success -> {
                    appendLine("Resultado: ÉXITO")
                    appendLine("Credenciales recuperadas: ${if (result.wpaPsk != null) "sí" else "PIN solamente"}")
                }
                is PixieDustResult.Failure -> {
                    appendLine("Resultado: FALLA")
                    appendLine("Razón: ${result.reason}")
                }
                null -> appendLine("Resultado: SIN RESULTADO (ataque cancelado o interrumpido)")
            }
            appendLine()
            appendLine("=== Eventos de la app ===")
            eventLines.forEach { appendLine(redactAuditCredentialLine(it)) }
            appendLine()
            appendLine("=== Salida cruda (wpa_supplicant / wpa_cli / pixiewps) ===")
            // Redacción de vecinos (ver [redactNeighborMentions]): el valor
            // forense del volcado está en el objetivo y sus campos M3, no en
            // el inventario de SSIDs/MACs de terceros que comparten canal.
            rawLines.forEach {
                appendLine(redactAuditCredentialLine(redactNeighborMentions(it, target.bssid, target.ssid)))
            }
            appendLine()
            appendLine("=== Resumen ===")
            buildAuditSummaryLines(summary).forEach { appendLine(it) }
            appendLine()
            appendLine("=== Fin del log ===")
        }

        // 1) Ruta principal: almacenamiento compartido (/sdcard/AmWF/pixie-logs/)
        //    mediante root. Se construye con la API pública (equivalente a /sdcard
        //    en almacenamiento emulado) para no depender del literal.
        @Suppress("DEPRECATION")
        val sdcardDir = File(Environment.getExternalStorageDirectory(), "AmWF/pixie-logs").absolutePath
        val sdcardPath = "$sdcardDir/$fileName"
        val tempPath = "$sdcardPath.tmp"
        val staged = File(context.cacheDir, fileName)
        var writtenToSdcard = false
        try {
            staged.writeText(content)
            // El nombre ya es seguro, pero las rutas también se citan como
            // defensa en profundidad. mv deja el log completo de forma atómica.
            val dirArg = PixieProcessSupport.shellQuote(sdcardDir)
            val tempArg = PixieProcessSupport.shellQuote(tempPath)
            val pathArg = PixieProcessSupport.shellQuote(sdcardPath)
            val written = ShellExecutor.execRootWithInput(
                command = "mkdir -p $dirArg && cat > $tempArg && " +
                    "chmod 600 $tempArg && mv -f $tempArg $pathArg",
                input = staged,
                timeoutMs = 10_000
            )
            if (written.exitCode == 0) {
                writtenToSdcard = true
                log("[+] Log de auditoría guardado en almacenamiento compartido")
                return
            }
            ShellExecutor.logW(
                TAG,
                "No se pudo escribir el log de auditoría en almacenamiento compartido " +
                    "(exit=${written.exitCode})"
            )
        } catch (e: Exception) {
            ShellExecutor.logE(TAG, "Error escribiendo el log de auditoría en almacenamiento compartido", e)
        } finally {
            staged.delete()
            if (!writtenToSdcard) {
                // Si el shell falla o expira antes del mv, el temporal puede
                // quedar con credenciales en el almacenamiento compartido; se elimina best-effort.
                ShellExecutor.execRoot(
                    "rm -f ${PixieProcessSupport.shellQuote(tempPath)}",
                    timeoutMs = 3_000
                )
            }
        }

        // 2) Fallback: almacenamiento privado de la app. filesDir no se
        // limpia automáticamente como cacheDir, así que el log sobrevive.
        try {
            val fallbackDir = File(context.filesDir, "pixie-logs")
            if (!fallbackDir.exists() && !fallbackDir.mkdirs()) {
                ShellExecutor.logE(TAG, "No se pudo crear el directorio privado de registros")
                return
            }
            val fallbackFile = File(fallbackDir, fileName)
            fallbackFile.writeText(content)
            log("[+] Log guardado en el directorio privado de AmWF")
        } catch (e: Exception) {
            ShellExecutor.logE(TAG, "Fallo también el guardado en directorio privado", e)
        }
    }

    /**
     * Borra todos los logs de auditoría guardados y devuelve cuántos eran.
     *
     * Elimina registros de almacenamiento compartido y privado, temporales de
     * staging en caché y temporales `.log.tmp` de una escritura interrumpida.
     * El resultado informa fallos parciales para que la UI no afirme que todo
     * se borró cuando alguna ubicación no respondió.
     */
    fun deleteAll(context: Context): DeleteResult {
        var deleted = 0
        var failed = false

        // 1) Directorio privado de la app: sin root.
        val privateDir = File(context.filesDir, "pixie-logs")
        val privateLogs = privateDir
            .listFiles { file -> file.isFile && isAuditLogArtifactName(file.name) }
            .orEmpty()
        privateLogs.forEach { file ->
            if (file.delete()) deleted++ else failed = true
        }
        if (privateDir.isDirectory && privateDir.listFiles().isNullOrEmpty()) {
            privateDir.delete()
        }

        // A process death can leave the staged plaintext report in cacheDir
        // before the root copy or its finally cleanup completes.
        val stagedLogs = context.cacheDir
            .listFiles { file -> file.isFile && isAuditLogArtifactName(file.name) }
            .orEmpty()
        stagedLogs.forEach { file ->
            if (file.delete()) deleted++ else failed = true
        }

        // Almacenamiento compartido: root. Los nombres provienen del propio
        // `ls` del directorio y se citan uno a uno por si contienen espacios.
        @Suppress("DEPRECATION")
        val sdcardDir = File(Environment.getExternalStorageDirectory(), "AmWF/pixie-logs")
        val dirArg = PixieProcessSupport.shellQuote(sdcardDir.absolutePath)
        val listing = ShellExecutor.execRoot(
            "if [ -d $dirArg ]; then ls -A $dirArg; else echo __AMWF_NO_AUDIT_DIR__; fi"
        )
        if (listing.exitCode != 0) {
            failed = true
        } else if ("__AMWF_NO_AUDIT_DIR__" !in listing.output) {
            val names = listing.output.lineSequence()
                .map { it.trim() }
                .filter(::isAuditLogArtifactName)
                .toList()
            if (names.isNotEmpty()) {
                val targets = names.joinToString(" ") {
                    PixieProcessSupport.shellQuote("${sdcardDir.absolutePath}/$it")
                }
                val removed = ShellExecutor.execRoot("rm -f $targets 2>/dev/null", timeoutMs = 10_000)
                if (removed.exitCode == 0) {
                    deleted += names.size
                } else {
                    failed = true
                }
            }
        }
        return DeleteResult(deleted, failed)
    }

    /**
     * Versión de la app tal como la muestra el log («name (code)»). Se lee
     * del PackageManager en lugar de habilitar buildConfig solo para esto;
     * si el paquete no responde, el log queda con un marcador honesto.
     */
    private fun appVersionLabel(context: Context): String = try {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION") info.versionCode.toLong()
        }
        "${info.versionName} ($code)"
    } catch (_: Exception) {
        "desconocida"
    }
}

private val AUDIT_BSSID_REGEX = Regex("^[0-9A-Fa-f]{12}$")

/** MAC en formato dos-puntos, tal como la imprime el supplicant. */
private val RAW_MAC_REGEX = Regex("\\b[0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){5}\\b")

/** SSID entrecomillado tras la clave «ssid» (con o sin «=»), en simple o doble comilla. */
private val RAW_SSID_REGEX = Regex("(?i)(\\bssid\\b\\s*=?\\s*)'([^']*)'")
private val RAW_DQ_SSID_REGEX = Regex("(?i)(\\bssid\\b\\s*=?\\s*)\"([^\"]*)\"")

private val AUDIT_CREDENTIAL_REGEX = Regex(
    "(?i)(WPS PIN found|PIN WPS|WPS PIN|WPA PSK obtained|WPA PSK|PSK WPA|Clave WPA|WPA key)(\\s*:?\\s*).*"
)

internal fun redactAuditCredentialLine(line: String): String =
    AUDIT_CREDENTIAL_REGEX.replace(line) { "${it.groupValues[1]}${it.groupValues[2]}<redacted>" }

private val AUDIT_CRYPTO_MATERIAL_REGEX = Regex(
    "(?i)(E-Nonce|PKE|PKR|AuthKey|E-Hash[12]|R-Nonce|pixiewps command)(\\s*:?\\s*).*"
)

/** Removes protocol secrets from system logcat while preserving the in-app audit view. */
internal fun redactSensitiveSystemLogLine(line: String): String {
    if (line.startsWith("[supplicant]")) return "[supplicant] <protocol output redacted>"
    if (line.startsWith("[pixiewps-stderr]")) return "[pixiewps-stderr] <native output redacted>"
    val credentialsRedacted = redactAuditCredentialLine(line)
    if (credentialsRedacted != line) return credentialsRedacted
    return AUDIT_CRYPTO_MATERIAL_REGEX.replace(line) {
        "${it.groupValues[1]}${it.groupValues[2]}<redacted>"
    }
}

/**
 * Redacta en la sección cruda del log las menciones de redes ajenas al
 * objetivo: la MAC de cada vecino queda reducida a su OUI y su SSID se
 * sustituye por `<redacted>`. Las líneas y valores del objetivo (su BSSID, su
 * SSID, los campos M3 en hex — que usan espacios, no dos-puntos) quedan
 * intactos: el propósito del log es el objetivo auditado, no el inventario
 * del canal. Con SSID oculto (objetivo desconocido) se redactan todos los
 * SSID; la cabecera ya dice «(desconocido)».
 *
 * Función pura y unit-testeada. La sección de eventos no pasa por aquí: solo
 * contiene hitos de la app y datos del propio objetivo.
 */
internal fun redactNeighborMentions(line: String, targetBssid: String, targetSsid: String?): String {
    val targetMac = targetBssid.trim().lowercase()
    var out = RAW_MAC_REGEX.replace(line) { match ->
        if (targetMac.isNotEmpty() && match.value.lowercase() == targetMac) {
            match.value
        } else {
            match.value.split(":").take(3).joinToString(":") + ":xx:xx:xx"
        }
    }
    val keepSsid = targetSsid?.trim().takeUnless { it.isNullOrEmpty() }
    // El reemplazo elimina las dos comillas (no solo la de apertura): dejar
    // una comilla huérfana tras <redacted> sería ruido visual en el volcado.
    out = RAW_SSID_REGEX.replace(out) { match ->
        val value = match.groupValues[2]
        if (keepSsid != null && value == keepSsid) match.value
        else "${match.groupValues[1]}<redacted>"
    }
    out = RAW_DQ_SSID_REGEX.replace(out) { match ->
        val value = match.groupValues[2]
        if (keepSsid != null && value == keepSsid) match.value
        else "${match.groupValues[1]}<redacted>"
    }
    return out
}

/**
 * Etiquetas de los hitos de tiempo que [PixieDustRunner] registra vía
 * [PixieAuditLog.AuditTiming]. Viven aquí para que el runner y
 * [buildAuditSummaryLines] no puedan divergir.
 */
internal object AuditTimingLabels {
    const val START = "start"
    const val BINARIES_READY = "binaries_ready"
    const val M3_CAPTURED = "m3_captured"
    const val PIXIEWPS_START = "pixiewps_start"
    const val PIXIEWPS_DONE = "pixiewps_done"
    const val PSK_START = "psk_start"
    const val PSK_DONE = "psk_done"
    const val CLEANUP_START = "cleanup_start"
    const val CLEANUP_DONE = "cleanup_done"
    const val END = "end"
}

/**
 * Líneas de la sección «Resumen» del log de auditoría.
 *
 * Función pura: solo decide qué duraciones pueden calcularse con los hitos
 * presentes (un fallo temprano no tiene M3 ni pixiewps, y sus líneas simplemente
 * no aparecen) y las formatea con punto decimal para que `grep` no dependa del
 * idioma. Si una etiqueta se repitió entre rondas, gana la última ocurrencia.
 */
internal fun buildAuditSummaryLines(summary: PixieAuditLog.Summary): List<String> {
    val ns = summary.timings.associate { it.label to it.elapsedNs }
    fun durationSec(from: String, to: String): String? {
        val start = ns[from] ?: return null
        val end = ns[to] ?: return null
        return String.format(Locale.US, "%.1f", (end - start) / 1_000_000_000.0)
    }
    return buildList {
        durationSec(AuditTimingLabels.START, AuditTimingLabels.END)
            ?.let { add("Duración total: $it s") }
        durationSec(AuditTimingLabels.START, AuditTimingLabels.BINARIES_READY)
            ?.let { add("Preparación: $it s") }
        durationSec(AuditTimingLabels.START, AuditTimingLabels.M3_CAPTURED)
            ?.let { add("Hasta M3: $it s") }
        durationSec(AuditTimingLabels.PIXIEWPS_START, AuditTimingLabels.PIXIEWPS_DONE)
            ?.let { add("Pixiewps: $it s") }
        durationSec(AuditTimingLabels.PSK_START, AuditTimingLabels.PSK_DONE)
            ?.let { add("Extracción PSK: $it s") }
        durationSec(AuditTimingLabels.CLEANUP_START, AuditTimingLabels.CLEANUP_DONE)
            ?.let { add("Cleanup: $it s") }
        add("Rondas: ${summary.roundsUsed}/${summary.maxRounds}")
        add(
            "Escaneo: " + when {
                summary.directedScan && summary.fullBandFallbackUsed ->
                    "dirigido (freq_list) con fallback a banda completa"
                summary.directedScan -> "dirigido (freq_list)"
                else -> "banda completa"
            }
        )
        summary.pixiewpsMode?.let { add("Modo pixiewps: $it") }
    }
}

/**
 * Componente de nombre de fichero derivado del BSSID.
 *
 * La validación del ataque informa del error pero conserva el valor original
 * en el log. Por eso la persistencia no puede confiar en que el BSSID ya sea
 * válido: solo un MAC exacto pasa al nombre; cualquier otra entrada usa un
 * marcador constante y nunca llega a un comando shell.
 */
internal fun auditBssidForFileName(bssid: String): String =
    bssid.replace(":", "").takeIf { AUDIT_BSSID_REGEX.matches(it) } ?: "invalid"

internal fun isAuditLogArtifactName(name: String): Boolean =
    name.startsWith("pixie_") && (name.endsWith(".log") || name.endsWith(".log.tmp"))

/** Tope del SSID en el nombre: el listado del directorio debe seguir legible. */
private const val MAX_SSID_NAME_CHARS = 32

/**
 * SSID apto para nombre de fichero.
 *
 * Los SSID son bytes arbitrarios elegidos por el dueño de cada red: nunca
 * llegan crudos a un nombre (ni, por el `shellQuote` de la persistencia, a un
 * comando). Se conserva lo legible: letras y números tras plegar los acentos
 * (NFD, así «CAFÉ» no se vuelve «CAF_»), más '-' y '_'; cualquier otro byte se
 * convierte en '_' y las corridas se colapsan. Una red oculta (SSID vacío o
 * ilegible) usa el marcador fijo «red_oculta»: su log se identifica por fecha
 * y BSSID.
 */
internal fun sanitizeSsidForFileName(ssid: String?): String =
    Normalizer.normalize(ssid.orEmpty(), Normalizer.Form.NFD)
        .replace(Regex("\\p{M}+"), "")
        .replace(Regex("[^A-Za-z0-9_-]"), "_")
        .replace(Regex("_+"), "_")
        .trim('_')
        .take(MAX_SSID_NAME_CHARS)
        .trim('_')
        .ifEmpty { "red_oculta" }

/**
 * Ensambla el nombre del log: el nombre saneado de la red abre (es lo que el
 * usuario reconoce de un vistazo) y la fecha y la MAC van detrás — «lo demás».
 * Puro para poder fijar el formato en tests.
 */
internal fun buildAuditLogFileName(timeText: String, ssid: String?, bssid: String): String =
    "pixie_${sanitizeSsidForFileName(ssid)}_${timeText}_${auditBssidForFileName(bssid)}.log"
