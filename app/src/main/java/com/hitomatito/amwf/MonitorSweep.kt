/*
 * AmWF - Android WiFi Monitor Mode Controller
 * Copyright (C) 2026 Hitomatito
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.hitomatito.amwf

/**
 * Barrido de actividad por canal (panel de monitor v1).
 *
 * En QCACLD no existe captura pasiva multicanal: el PHY solo escucha donde se
 * sintoniza, asi que "medir actividad" equivale a sintonizar canal por canal y
 * contar frames en una ventana. El barrido reutiliza exactamente las piezas ya
 * validadas por el test de captura de [DeviceCompatibilityChecker]:
 * - sintonia juzgada por el exit code de `iw set channel` ([MonitorChannelPolicy.isTuneAccepted]);
 * - frames contados del resumen "N packets captured" de tcpdump;
 * - fallback al delta de rx_packets cuando no hay tcpdump.
 *
 * El barrido RETUNEA la interfaz: quien lo ejecute debe restaurar el canal
 * persistido ([MonitorChannelStore]) al terminar, porque los chips de canal
 * reflejan el ultimo canal que AmWF aplico. Igual que el resto del modo
 * monitor, no debe solaparse con el check de compatibilidad, una restauracion
 * pendiente ni un retune: todos mueven esta misma radio.
 *
 * Las decisiones de abajo son puras y testeadas; la ejecucion (root, hilos,
 * progreso) vive en la capa que orquesta el barrido.
 */
internal object MonitorSweepPolicy {

    /** Ventana de medida tcpdump por canal, en segundos (paridad con el probe). */
    const val WINDOW_SECONDS = 2

    /** Ventana de la alternativa rx_packets; el checker usa 3 s para lo mismo. */
    const val RX_WINDOW_SECONDS = 3

    /**
     * Plan del barrido: los canales elegibles en orden determinista. El canal
     * preferido NO abre el plan: un orden estable hace que dos barridos sean
     * comparables entre si, que es la unica lectura util del panel.
     */
    fun sweepPlan(): List<WifiChannel> = MonitorChannelPolicy.SELECTABLE

    /**
     * Overhead medio de sintonia por canal (comando root + `iw set channel` +
     * asentado del driver), medido ~1,5-2 s por canal en el 11T Pro. Sin el,
     * la ETA prometia ~14 s para un barrido real de ~20 s.
     */
    const val TUNE_OVERHEAD_SECONDS = 2

    /** Segundos restantes estimados para los [channels] canales aun por medir. */
    fun estimatedSeconds(withTcpdump: Boolean, channels: Int = sweepPlan().size): Int =
        channels * ((if (withTcpdump) WINDOW_SECONDS else RX_WINDOW_SECONDS) + TUNE_OVERHEAD_SECONDS)

    /**
     * Ventana de medida en un canal. Sin `-c`: a diferencia del probe de captura
     * (que corta al primer frame), aqui interesa UNA ventana completa y su recuento.
     * `timeout` mata tcpdump al acabar la ventana y tcpdump imprime el resumen
     * "N packets captured" al recibir la senal; exit code 124 es el caso normal.
     */
    fun tcpdumpCommand(iface: String, windowSeconds: Int = WINDOW_SECONDS): String =
        "timeout $windowSeconds tcpdump -i $iface -n 2>&1"

    /** Delta de rx_packets para la alternativa sin tcpdump (misma tecnica del checker). */
    fun rxPacketsCommand(iface: String): String =
        "cat /sys/class/net/$iface/statistics/rx_packets 2>/dev/null"

    /**
     * Extrae el numero de frames "N packets captured" del resumen de tcpdump.
     * Misma semantica que el regex privado del checker: 0 cuando no hay resumen.
     */
    fun parseCapturedPackets(output: String): Int =
        Regex("(\\d+)\\s+packets? captured").find(output)
            ?.groupValues?.get(1)?.toIntOrNull() ?: 0

    /** Detecta "la herramienta no existe/fallo" con el mismo criterio del checker. */
    fun outputHasToolError(output: String): Boolean =
        output.contains("command not found") || output.contains("not found") ||
            output.contains("No such file") || output.contains("inaccessible") ||
            output.contains("can't open") || output.contains("No such device")

    /** Resultado de medir un canal del barrido. */
    data class Sample(
        val channel: WifiChannel,
        /** false = `iw set channel` rechazo la sintonia; el canal no se midio. */
        val tuned: Boolean,
        /** Frames contados via tcpdump; null si no hubo tcpdump o fallo. */
        val frames: Int? = null,
        /** Delta rx_packets via fallback; null si no se midio por esta via. */
        val rxDelta: Long? = null
    )

    /**
     * Nivel de actividad 0-3 para pintar el panel, o null cuando NO hay dato:
     * silencio (0) y sin datos (null) son cosas distintas y la UI no debe
     * confundirlos. Con fallback rx solo se distingue trafico (1) de silencio:
     * el delta crudo no es comparable con el recuento de frames.
     */
    fun activityLevel(sample: Sample): Int? = when {
        !sample.tuned -> null
        sample.frames != null -> when {
            sample.frames == 0 -> 0
            sample.frames <= 20 -> 1
            sample.frames <= 200 -> 2
            else -> 3
        }
        sample.rxDelta != null -> if (sample.rxDelta > 0) 1 else 0
        else -> null
    }

    /**
     * Canal con mas actividad medida, para sugerir donde apuntar la captura o
     * la auditoria. Solo entre canales con nivel > 0; null si todo esta mudo.
     */
    fun busiest(samples: List<Sample>): Sample? =
        samples.filter { (activityLevel(it) ?: 0) > 0 }
            .maxByOrNull { it.frames?.toLong() ?: it.rxDelta ?: 0L }

    // Pesos visuales de las lineas del panel: la politica los decide (puro y
    // testeado) y la UI los mapea a color/estilo sin repetir la clasificacion.
    const val WEIGHT_HIGHLIGHT = -1 // linea del canal con mas trafico
    const val WEIGHT_UNTUNED = -2   // sintonia rechazada por el driver
    const val WEIGHT_MUTED = -3     // silencio (0) o sin datos (null)

    /**
     * Peso de la linea de un canal: trafico normal usa su nivel de actividad
     * (1-3); silencio y sin datos comparten el peso apagado (son "no paso
     * nada", no un fallo); la sintonia rechazada es aviso, no silencio.
     */
    fun lineWeight(sample: Sample): Int = when {
        !sample.tuned -> WEIGHT_UNTUNED
        (activityLevel(sample) ?: 0) > 0 -> activityLevel(sample)!!
        else -> WEIGHT_MUTED
    }
}
