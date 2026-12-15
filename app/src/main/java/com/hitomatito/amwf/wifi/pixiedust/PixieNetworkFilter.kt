/*
 * AmWF - Android WiFi Monitor Mode Controller
 * Copyright (C) 2026 Hitomatito
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.hitomatito.amwf.wifi.pixiedust

import java.util.Locale

/**
 * Filtros de la hoja de selección de red.
 *
 * Vive fuera de `PixieDustActivity` para que el filtrado y la búsqueda sean
 * funciones puras y se puedan probar en JVM. La correspondencia con los chips
 * (`R.id.chip*`) es responsabilidad de la pantalla.
 */
enum class NetworkFilter {
    ALL,
    AUDITABLE,
    STRONG_SIGNAL,
    WPS_LOCKED,
    BAND_24,
    BAND_5,
    DUAL_BAND
}

/** Empty-state reason shown by the network picker. */
enum class NetworkPickerEmptyState {
    SCANNING,
    IDLE,
    NO_NETWORKS,
    NO_FILTER_MATCHES,
    NO_SEARCH_MATCHES
}

/**
 * Separates an empty scan from an empty result caused by the user's filters.
 * The UI uses this to show a useful recovery action instead of asking for a
 * different search term when the selected filter is the actual cause.
 */
fun networkPickerEmptyState(
    networkCount: Int,
    hasScanned: Boolean,
    isScanning: Boolean,
    filter: NetworkFilter,
    query: String
): NetworkPickerEmptyState = when {
    isScanning -> NetworkPickerEmptyState.SCANNING
    networkCount == 0 && !hasScanned -> NetworkPickerEmptyState.IDLE
    networkCount == 0 -> NetworkPickerEmptyState.NO_NETWORKS
    query.isNotBlank() -> NetworkPickerEmptyState.NO_SEARCH_MATCHES
    filter != NetworkFilter.ALL -> NetworkPickerEmptyState.NO_FILTER_MATCHES
    else -> NetworkPickerEmptyState.NO_SEARCH_MATCHES
}

/**
 * Umbral de "buena señal" para elegir objetivo.
 *
 * No es una medida de calidad de radio, sino un heurístico de campo: todas
 * las auditorías exitosas registradas ocurrieron entre −61 y −71 dBm, y el
 * único AP visible que nunca respondió al registro WPS estaba a −77 dBm.
 * −70 separa ambos grupos con margen; por debajo, el AP puede enmudecer por
 * alcance aunque aparezca en los escaneos.
 */
const val GOOD_SIGNAL_MIN_LEVEL_DBM = -70

/**
 * Bandas detectadas por SSID visible. Se usa para marcar en el listado las
 * redes que también existen en otra banda y para el filtro [NetworkFilter.DUAL_BAND].
 *
 * Las redes ocultas (SSID vacío) se excluyen: compartirían la etiqueta «red
 * oculta» y se agruparían entre sí como si fueran la misma red en dos bandas.
 */
fun bandsBySsid(networks: List<PixieDustNetwork>): Map<String, Set<WifiBand>> =
    networks.filter { it.ssid.isNotEmpty() }
        .groupBy { it.displayName }
        .mapValues { (_, group) -> group.map { it.band() }.toSet() }

/** Número de SSID visibles con presencia en más de una banda. */
fun countDualBandNetworks(bandsBySsid: Map<String, Set<WifiBand>>): Int =
    bandsBySsid.count { it.value.size > 1 }

/**
 * Aplica solo el chip activo, sin la búsqueda de texto. Compartida por el
 * listado y por los contadores que pinta la pantalla en cada chip (ver
 * `PixieDustActivity.updateFilterChipCounts`).
 */
fun networksMatchingFilter(
    networks: List<PixieDustNetwork>,
    filter: NetworkFilter,
    bands: Map<String, Set<WifiBand>>
): List<PixieDustNetwork> = when (filter) {
    NetworkFilter.ALL -> networks
    NetworkFilter.AUDITABLE -> networks.filter { it.isAuditable() }
    NetworkFilter.STRONG_SIGNAL -> networks.filter { it.level >= GOOD_SIGNAL_MIN_LEVEL_DBM }
    NetworkFilter.WPS_LOCKED -> networks.filter { it.wpsLocked }
    NetworkFilter.BAND_24 -> networks.filter { it.band() == WifiBand.BAND_24_GHZ }
    NetworkFilter.BAND_5 -> networks.filter { it.band() == WifiBand.BAND_5_GHZ }
    NetworkFilter.DUAL_BAND -> networks.filter {
        (bands[it.displayName]?.size ?: 0) > 1
    }
}

/**
 * Aplica el chip activo y la búsqueda de texto a la lista de redes.
 *
 * La búsqueda acepta coincidencias parciales por SSID o BSSID, con o sin
 * separadores: "0011" encuentra 00:11:22:33:44:55. Las consultas de menos de
 * tres caracteres sin separadores solo buscan en el SSID para no devolver
 * coincidencias demasiado amplias.
 */
fun filterNetworks(
    networks: List<PixieDustNetwork>,
    filter: NetworkFilter,
    query: String,
    bands: Map<String, Set<WifiBand>>
): List<PixieDustNetwork> {
    val byFilter = networksMatchingFilter(networks, filter, bands)
    val trimmed = query.trim()
    if (trimmed.isEmpty()) return byFilter
    return byFilter.filter { it.matchesQuery(trimmed.lowercase(Locale.ROOT)) }
}

/** [query] ya viene en minúsculas y sin espacios en los extremos. */
private fun PixieDustNetwork.matchesQuery(query: String): Boolean {
    if (displayName.lowercase(Locale.ROOT).contains(query)) return true
    val compactBssid = query.replace(":", "").replace(" ", "")
    // El límite se aplica antes de cualquier comparación con el BSSID, tanto
    // con separadores como sin ellos; si no, "aa" seguía coincidiendo aquí.
    if (compactBssid.length < 3) return false
    return bssid.lowercase(Locale.ROOT).contains(query) ||
        bssid.replace(":", "").lowercase(Locale.ROOT).contains(compactBssid)
}
