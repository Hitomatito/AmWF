/*
 * AmWF - Android WiFi Monitor Mode Controller
 * Copyright (C) 2026 Hitomatito
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.hitomatito.amwf.diagnostics

import android.content.Context
import android.os.Build
import com.hitomatito.amwf.CompatibilityResult
import com.hitomatito.amwf.MonitorChannelStore
import com.hitomatito.amwf.MonitorModeManager
import com.hitomatito.amwf.ShellExecutor
import com.hitomatito.amwf.ShellExecutor.Result
import com.hitomatito.amwf.wifi.pixiedust.NativeBinaries
import com.hitomatito.amwf.resolveConModePath
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Reune el estado del dispositivo y de la app para el informe de diagnostico.
 *
 * Todo es **pasivo**: no se ejecuta la prueba de capacidades (que corta el WiFi)
 * ni se modifica `con_mode`. Solo se leen propiedades, sysfs e `iw`.
 *
 * Formato v2: cada comando se ejecuta —según qué información aporte— en el
 * contexto del proceso de la app (`[user]`) y/o vía `su` (`[root]`), siempre con
 * la etiqueta y el código de salida visibles. Un reporte sin esta comparación
 * no permite distinguir un fallo del radio de un `su` denegado (issue #8: el
 * usuario reportó "monitor mode no funciona" con una versión anterior y sin
 * reporte adjunto).
 */
class DiagnosticsCollector {

    /**
     * SSID(s) visibles al generar el informe. El SSID se imprime como texto
     * plano en el kernel log, asi que se guardan aqui para ocultarlos en todo
     * el documento.
     */
    var ssidSecrets: List<String> = emptyList()
        private set

    fun collect(context: Context, compatResult: CompatibilityResult?): String {
        val sb = StringBuilder()
        val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(Date())

        ssidSecrets = querySsids(context)

        sb.appendLine("AmWF Diagnostic Report")
        sb.appendLine("Generated: $timestamp")
        sb.appendLine("App version: ${appVersion(context)}")
        sb.appendLine("Report format: v2 (privilege-labelled, root+user context)")
        sb.appendLine(
            "Commands are labelled [user] (app process) or [root] (via su); " +
                "non-zero exit codes and stderr are shown. WiFi state is captured in both contexts."
        )
        sb.appendLine("=".repeat(64))
        sb.appendLine()

        appendDevice(sb)
        appendRoot(sb)
        appendChipset(sb)
        appendWifi(sb, context)
        appendDriverModules(sb)
        appendKernelLog(sb)
        appendTools(sb, context)
        appendCompatibility(sb, compatResult)
        appendLog(sb)

        return sb.toString()
    }

    private fun appendDevice(sb: StringBuilder) {
        heading(sb, "DEVICE")
        prop(sb, "Build.MANUFACTURER", Build.MANUFACTURER)
        prop(sb, "Build.MODEL", Build.MODEL)
        prop(sb, "Build.DEVICE", Build.DEVICE)
        prop(sb, "Build.PRODUCT", Build.PRODUCT)
        prop(sb, "Build.HARDWARE", Build.HARDWARE)
        prop(sb, "Build.BOARD", Build.BOARD)
        prop(sb, "Build.FINGERPRINT", Build.FINGERPRINT)
        prop(sb, "Android", "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        prop(sb, "ABIs", Build.SUPPORTED_ABIS.joinToString(", "))
        command(sb, "uname -a", "uname -a", root = false)
        sb.appendLine()
    }

    private fun appendRoot(sb: StringBuilder) {
        heading(sb, "ROOT & SELINUX")
        // Reutilizamos los resultados para no lanzar `id` tres veces: cada `su`
        // puede mostrar un prompt y su coste importa en un reporte que ya es
        // largo. La comparación user/root es la pieza clave del formato v2.
        val userId = ShellExecutor.execNoRoot("id")
        val rootId = ShellExecutor.execRoot("id")
        appendResult(sb, "id", userId, root = false)
        appendResult(sb, "id", rootId, root = true)
        prop(
            sb,
            "rootAvailable",
            (rootId.exitCode == 0 && rootId.output.contains("uid=0")).toString()
        )
        commandBoth(sb, "getenforce", "getenforce")
        command(sb, "su binary (PATH of app process)", "command -v su || echo 'not found'", root = false)
        sb.appendLine()
    }

    private fun appendChipset(sb: StringBuilder) {
        heading(sb, "CHIPSET")
        command(sb, "getprop ro.hardware", "getprop ro.hardware", root = false)
        command(sb, "getprop ro.product.board", "getprop ro.product.board", root = false)
        command(sb, "getprop ro.board.platform", "getprop ro.board.platform", root = false)
        command(sb, "CPU part", "grep -i 'CPU part' /proc/cpuinfo | sort -u", root = false)
        sb.appendLine()
    }

    private fun appendWifi(sb: StringBuilder, context: Context) {
        val (iface, ifaceSource) = findInterfaceWithSource()
        val iwCommand = NativeBinaries.iwCommand(context)
        heading(sb, "WIFI")

        val currentMode = MonitorModeManager { iwCommand }.getCurrentMode().type.name
        prop(sb, "Current mode (app)", currentMode)
        prop(sb, "Interface", iface)
        prop(sb, "Interface source", ifaceSource)
        prop(sb, "Persisted channel (app)", MonitorChannelStore.load(context).number.toString())

        val conModePath = resolveConModePath()
        prop(sb, "con_mode path", conModePath ?: "not found")

        // Todo lo que cambia con el privilegio se captura en los dos contextos:
        // con su denegado, la línea [root] queda con exit=-1 y la [user] sigue
        // aportando estado real. Es la información que faltó en el issue #8.
        commandBoth(sb, "con_mode value", "cat $conModePath 2>/dev/null")
        commandBoth(sb, "ip -o link show", "ip -o link show")
        commandBoth(sb, "ip -d link show $iface", "ip -d link show $iface")
        commandBoth(sb, "iw dev", "$iwCommand dev 2>/dev/null")
        commandBoth(sb, "iw dev $iface info", "$iwCommand dev $iface info 2>/dev/null")
        commandBoth(
            sb,
            "iw list (monitor-related lines)",
            "$iwCommand list 2>/dev/null | grep -iE 'Supported interface modes|monitor|managed' | head -40"
        )
        commandBoth(sb, "interfaces in /sys/class/net", "ls /sys/class/net 2>/dev/null")

        // Estado del framework WiFi: el modo monitor puede estar activo a nivel
        // de driver con el framework en otro estado; ambas fuentes importan.
        commandBoth(sb, "wifi_on setting", "settings get global wifi_on 2>/dev/null")
        commandBoth(
            sb,
            "framework WiFi state",
            "dumpsys wifi 2>/dev/null | grep -m1 -i -E 'Wi-?Fi is'"
        )
        sb.appendLine()
    }

    private fun appendDriverModules(sb: StringBuilder) {
        heading(sb, "WIFI DRIVER MODULES")
        commandBoth(
            sb,
            "wifi-related modules in /sys/module",
            "ls /sys/module 2>/dev/null | grep -iE 'wlan|hdd|kiwi|wcn|cld|qca|cnss'"
        )
        sb.appendLine()
    }

    private fun appendKernelLog(sb: StringBuilder) {
        heading(sb, "KERNEL LOG (dmesg, wifi-related, last 80)")
        val filter = "dmesg 2>/dev/null | grep -iE 'wlan|cnss|icnss|wifi|qca|cld|hdd|firmware' | tail -n 80"
        command(sb, filter, filter, root = false)
        command(sb, filter, filter, root = true)
        sb.appendLine()
    }

    private fun appendTools(sb: StringBuilder, context: Context) {
        heading(sb, "TOOLS")
        // El PATH del proceso de la app y el del shell `su` no coinciden: un
        // `iw` presente para root puede ser invisible sin él (y viceversa).
        sb.appendLine("iw command (app): ${NativeBinaries.iwCommand(context)}")
        commandBoth(
            sb,
            "availability",
            "for t in tcpdump aireplay-ng airmon-ng mdk4 nexutil; do " +
                "printf '%-14s ' \"\$t\"; command -v \"\$t\" || echo 'not found'; done"
        )
        sb.appendLine()
    }

    private fun appendCompatibility(sb: StringBuilder, result: CompatibilityResult?) {
        heading(sb, "COMPATIBILITY (last run)")
        if (result == null) {
            sb.appendLine("Not available yet.")
            sb.appendLine()
            return
        }
        val info = result.deviceInfo
        prop(sb, "isCompatible", result.isCompatible.toString())
        prop(sb, "chipset", info.chipset)
        prop(sb, "wlanDriver", info.wlanDriver)
        prop(sb, "conModePath", info.conModePath ?: "not found")
        prop(sb, "kernelArch", info.kernelArch)
        prop(sb, "cpuAbi", info.cpuAbi)
        prop(
            sb,
            "root",
            if (info.rootInfo.isRooted) "${info.rootInfo.rootName} ${info.rootInfo.version}".trim()
            else "none"
        )
        val caps = info.capabilities
        prop(sb, "capabilities.tested", caps.tested.toString())
        prop(sb, "capabilities.canInject", caps.canInject?.toString() ?: "unverified")
        prop(sb, "capabilities.canCapture", caps.canCapture?.toString() ?: "unverified")
        prop(sb, "capabilities.isPassiveOnly", caps.isPassiveOnly.toString())
        prop(sb, "capabilities.conModeWriteOk", caps.conModeWriteOk?.toString() ?: "unverified")
        if (result.issues.isEmpty()) {
            sb.appendLine("issues: none")
        } else {
            sb.appendLine("issues:")
            result.issues.forEach { issue ->
                sb.appendLine("  - [${issue.severity}] ${issue.type}: ${issue.message}")
                if (issue.suggestion.isNotBlank()) {
                    sb.appendLine("      suggestion: ${issue.suggestion}")
                }
            }
        }
        sb.appendLine()
    }

    private fun appendLog(sb: StringBuilder) {
        heading(sb, "APP LOG (in-memory, last ${AppLogger.snapshot().size} lines)")
        val lines = AppLogger.snapshot()
        if (lines.isEmpty()) {
            sb.appendLine("(empty)")
        } else {
            lines.forEach { sb.appendLine(it) }
        }
        sb.appendLine()
    }

    private fun appVersion(context: Context): String {
        return try {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                info.versionCode.toLong()
            }
            "${info.versionName} ($code)"
        } catch (e: Exception) {
            "unknown"
        }
    }

    private fun querySsids(context: Context): List<String> {
        val iwCommand = NativeBinaries.iwCommand(context)
        // Sin root, `iw dev` no muestra el SSID: se recogen ambas salidas para
        // que la redacción funcione también cuando `su` fue denegado.
        val outputs = listOf(
            ShellExecutor.execRoot("$iwCommand dev 2>/dev/null").output,
            ShellExecutor.execNoRoot("$iwCommand dev 2>/dev/null").output
        )
        return outputs.flatMap(DiagnosticsFormat::ssidsFromIwDev).distinct()
    }

    /** Interfaz real y cómo se encontró; el origen es parte del diagnóstico. */
    private fun findInterfaceWithSource(): Pair<String, String> {
        for (iface in listOf("wlan0", "wlan1", "p2p0", "swlan0")) {
            val result = ShellExecutor.execRoot("ip link show $iface 2>/dev/null")
            if (result.exitCode == 0 && result.output.isNotEmpty()) {
                return iface to "root ip link"
            }
        }
        val sysfs = ShellExecutor.execNoRoot("ls /sys/class/net 2>/dev/null").output
            .lineSequence()
            .map { it.trim() }
            .firstOrNull { it in listOf("wlan0", "wlan1", "p2p0", "swlan0") }
        if (sysfs != null) return sysfs to "sysfs (no root)"
        return "wlan0" to "fallback (not detected)"
    }

    private fun heading(sb: StringBuilder, title: String) {
        sb.appendLine("[ $title ]")
    }

    private fun prop(sb: StringBuilder, key: String, value: String) {
        sb.appendLine("$key: $value")
    }

    private fun command(sb: StringBuilder, label: String, command: String, root: Boolean = true) {
        val result = if (root) {
            ShellExecutor.execRoot(command)
        } else {
            ShellExecutor.execNoRoot(command)
        }
        appendResult(sb, label, result, root)
    }

    /** Mismo comando en ambos contextos, uno al lado del otro para comparar. */
    private fun commandBoth(sb: StringBuilder, label: String, command: String) {
        command(sb, label, command, root = false)
        command(sb, label, command, root = true)
    }

    private fun appendResult(sb: StringBuilder, label: String, result: Result, root: Boolean) {
        sb.appendLine(
            DiagnosticsFormat.commandLabel(label, root) +
                DiagnosticsFormat.commandStatus(result.exitCode, result.error)
        )
        val output = result.output.ifBlank { "(no output)" }
        sb.appendLine(DiagnosticsFormat.truncateOutput(output, MAX_COMMAND_OUTPUT))
    }

    private companion object {
        private const val MAX_COMMAND_OUTPUT = 4000
    }
}
