/*
 * AmWF - Android WiFi Monitor Mode Controller
 * Copyright (C) 2026 Hitomatito
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.hitomatito.amwf.wifi.pixiedust

/**
 * Reductores puros de estado para la pantalla Pixie Dust.
 *
 * Toda decisión de estado que el ViewModel aplica sobre [PixieDustUiState]
 * vive aquí como función pura, igual que [shouldApplyStageUpdate],
 * [filterNetworks] o [PixieDustNetworkFilter.countDualBandNetworks]. El
 * ViewModel solo orquesta IO (escaneo, procesos, corutinas) y delega en estas
 * funciones, de modo que la máquina de estados se pueda testear en la JVM sin
 * Android ni procesos.
 */

/** Motivo por el que no se puede iniciar un ataque; null si todo está en orden. */
enum class AttackStartError {
    /** No hay red seleccionada. */
    NO_NETWORK,

    /** La red no es auditable (sin WPS o con WPS bloqueado). */
    NOT_AUDITABLE,

    /** Ya hay una auditoría/escaneo/limpieza en curso. */
    BUSY
}

/** true si WPS aparece en las capabilities del ScanResult. */
fun isWpsCapable(capabilities: String): Boolean =
    capabilities.contains("WPS", ignoreCase = true)

/** true si el router tiene el WPS bloqueado (basado en las capabilities). */
fun isWpsLocked(capabilities: String): Boolean =
    capabilities.contains("WPS_LOCKED", ignoreCase = true) ||
        (capabilities.contains("[WPS]", ignoreCase = true) &&
            capabilities.contains("LOCKED", ignoreCase = true))

/**
 * true si la BSSID aparece en la memoria de bloqueos aprendidos
 * ([PixieWpsLockStore]): APs que contestaron Setup Locked en una auditoría
 * previa y que el beacon sigue anunciando como auditables. Las claves del
 * conjunto van normalizadas ([M3Parser.normalizeBssid]).
 */
fun learnedWpsLock(bssid: String, lockedBssids: Set<String>): Boolean =
    M3Parser.normalizeBssid(bssid)?.let { it in lockedBssids } ?: false

/**
 * Overlay de un aprendizaje de auditoría sobre la lista viva del selector.
 *
 * Con [locked] la BSSID hereda el candado (chip «Bloqueado», fuera del
 * contador de auditables). Con false —sesión que completó el handshake o tuvo
 * éxito— se le devuelve el valor del beacon, recomputado desde `capabilities`
 * para que el overlay sea idempotente: nunca pega ni arranca un candado falso.
 */
fun scanLearnedLockState(
    state: PixieDustUiState,
    bssid: String,
    locked: Boolean
): PixieDustUiState {
    val key = M3Parser.normalizeBssid(bssid) ?: return state

    fun PixieDustNetwork.withLearnedLock(): PixieDustNetwork =
        // `this.bssid` explícito: el parámetro `bssid` de la función envolvente
        // sombrearía la propiedad del receiver y marcaría todas las filas.
        if (M3Parser.normalizeBssid(this.bssid) == key) {
            copy(wpsLocked = locked || isWpsLocked(capabilities))
        } else {
            this
        }

    return state.copy(
        scan = state.scan.copy(
            networks = state.scan.networks.map { it.withLearnedLock() },
            selectedNetwork = state.scan.selectedNetwork?.withLearnedLock()
        )
    )
}

/**
 * Pre-condición para iniciar un ataque. El orden importa: se informa primero
 * de la ausencia de red, después de su no auditabilidad y por último de la
 * ocupación, porque es el orden en que la UI debe mostrarlos.
 */
fun attackStartError(
    network: PixieDustNetwork?,
    session: SessionState,
    scan: ScanState,
    cleanupInProgress: Boolean
): AttackStartError? {
    if (network == null) return AttackStartError.NO_NETWORK
    if (!network.isAuditable()) return AttackStartError.NOT_AUDITABLE
    if (session.isAttacking || scan.isScanning || cleanupInProgress) return AttackStartError.BUSY
    return null
}

/** true si se puede arrancar un escaneo: no hay uno en curso, ni ataque, ni limpieza pendiente. */
fun canStartScan(
    scan: ScanState,
    session: SessionState,
    cleanupInProgress: Boolean
): Boolean = !scan.isScanning && !session.isAttacking && !cleanupInProgress

/**
 * Ordena los resultados del escaneo: auditables primero y, dentro de cada
 * grupo, las de mayor nivel. Lo que el usuario puede auditar aparece antes.
 */
fun sortNetworksForList(networks: List<PixieDustNetwork>): List<PixieDustNetwork> =
    networks.sortedWith(
        compareByDescending<PixieDustNetwork> { it.isAuditable() }
            .thenByDescending { it.level }
    )

/**
 * Etapa con la que termina una sesión: COMPLETED si el ataque tuvo éxito; en
 * caso contrario se conserva la última fase real (el tracker no debe marcar
 * CREDENTIALS para un fallo en CAPTURE o ANALYZE).
 */
fun attackOutcomeStage(
    result: PixieDustResult,
    lastActiveStage: PixieDustStage
): PixieDustStage =
    if (result is PixieDustResult.Success) PixieDustStage.COMPLETED else lastActiveStage

// ---------- Transiciones de PixieDustUiState ----------

/** Estado con el que arranca el escaneo: resetea la sesión y la consola. */
fun scanStartingState(state: PixieDustUiState): PixieDustUiState = state.copy(
    scan = ScanState(isScanning = true),
    session = SessionState(),
    errorMessage = null,
    consoleLines = emptyList()
)

/** Estado con los resultados del escaneo ya ordenados. */
fun scanFinishedState(
    state: PixieDustUiState,
    sorted: List<PixieDustNetwork>,
    completedAtMs: Long
): PixieDustUiState = state.copy(
    scan = state.scan.copy(
        isScanning = false,
        networks = sorted,
        hasScanned = true,
        completedAtMs = completedAtMs
    )
)

/** Estado tras un escaneo fallido. */
fun scanFailedState(
    state: PixieDustUiState,
    message: String
): PixieDustUiState = state.copy(
    scan = state.scan.copy(isScanning = false, hasScanned = true),
    errorMessage = message
)

/** Seleccionar otra red reinicia la sesión mostrada y limpia el error. */
fun selectionState(state: PixieDustUiState, network: PixieDustNetwork): PixieDustUiState =
    state.copy(
        scan = state.scan.copy(selectedNetwork = network),
        errorMessage = null,
        session = state.session.copy(
            stage = null,
            startedAt = null,
            finishedAt = null,
            cancelled = false,
            result = null
        )
    )

/** Estado con el que arranca un ataque. */
fun attackStartingState(state: PixieDustUiState, now: Long): PixieDustUiState = state.copy(
    session = state.session.copy(
        isAttacking = true,
        stage = PixieDustStage.PREPARING,
        startedAt = now,
        finishedAt = null,
        cancelled = false,
        result = null
    ),
    errorMessage = null,
    consoleLines = emptyList()
)

/** Estado con el que termina el ataque (éxito o fallo retornado por el runner). */
fun attackFinishedState(
    state: PixieDustUiState,
    result: PixieDustResult,
    stage: PixieDustStage,
    finishedAt: Long
): PixieDustUiState = state.copy(
    session = state.session.copy(
        isAttacking = false,
        stage = stage,
        finishedAt = finishedAt,
        result = result
    )
)

/** Estado con el que termina el ataque por excepción inesperada. */
fun attackFailedState(
    state: PixieDustUiState,
    failure: PixieDustResult.Failure,
    stage: PixieDustStage,
    finishedAt: Long
): PixieDustUiState = state.copy(
    session = state.session.copy(
        isAttacking = false,
        stage = stage,
        finishedAt = finishedAt,
        result = failure
    )
)

/**
 * Estado con el que termina la limpieza tras una cancelación. Conserva la
 * fase capturada antes de que cleanup() emitiera RESTORING.
 */
fun attackStoppedState(
    state: PixieDustUiState,
    wasAttacking: Boolean,
    stageBeforeStop: PixieDustStage?,
    now: Long
): PixieDustUiState =
    if (wasAttacking) {
        state.copy(
            scan = state.scan.copy(isScanning = false),
            session = state.session.copy(
                isAttacking = false,
                stage = stageForCancelledSession(stageBeforeStop, state.session.stage),
                finishedAt = now,
                cancelled = true
            )
        )
    } else {
        state.copy(
            session = state.session.copy(isAttacking = false),
            scan = state.scan.copy(isScanning = false)
        )
    }

/** Estado con el que carga la pantalla: interfaces e interfaz elegida. */
fun interfacesLoadedState(
    state: PixieDustUiState,
    ifaces: List<String>,
    binariesError: String?
): PixieDustUiState = state.copy(
    interfacesAvailable = ifaces.isNotEmpty(),
    selectedInterface =
        if (ifaces.isNotEmpty()) ifaces.first() else state.selectedInterface,
    nativeError = binariesError
)

/**
 * Interfaces WiFi candidatas a partir de la salida de `ls /sys/class/net`.
 *
 * Respaldo con root para cuando la detección sin root no encuentra nada:
 * `NetworkInterface` exige el permiso `INTERNET` (que la app no declara por
 * diseño, así que su enumeración siempre sale vacía) y `ConnectivityManager`
 * solo responde con una red WiFi ya conectada. Misma prioridad que la
 * detección sin root: wlan0 primero, después el resto de wlan* ordenadas y
 * por último las auxiliares (p2p0 y swlan).
 */
fun interfacesFromSysfsListing(output: String): List<String> {
    val names = output.lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .filter { name -> name.startsWith("wlan") || name == "p2p0" || name.startsWith("swlan") }
        .distinct()
        .toList()
    return names.filter { it == "wlan0" } +
        names.filter { it != "wlan0" && it.startsWith("wlan") }.sorted() +
        names.filter { !it.startsWith("wlan") }.sorted()
}

/** Estado tras «Limpiar resultado»: borra el marcador de auditoría visible. */
fun clearResultState(state: PixieDustUiState): PixieDustUiState = state.copy(
    session = state.session.copy(
        stage = null,
        startedAt = null,
        finishedAt = null,
        cancelled = false,
        result = null
    ),
    errorMessage = null
)

/** Bóveda cargada de disco al abrir la pantalla. */
fun vaultLoadedState(
    state: PixieDustUiState,
    entries: List<PixieVaultEntry>
): PixieDustUiState = state.copy(vault = entries)

/**
 * Inserta o actualiza la entrada de un AP auditado con éxito. La clave es el
 * BSSID: re-auditar el mismo AP refresca su entrada (y su fecha) en lugar de
 * duplicarla. El orden es siempre «la más reciente primero».
 */
fun vaultUpsertState(
    state: PixieDustUiState,
    entry: PixieVaultEntry
): PixieDustUiState = state.copy(
    vault = (
        state.vault.filterNot { it.bssid.equals(entry.bssid, ignoreCase = true) } + entry
        ).sortedByDescending { it.obtainedAtMs }
)

/** La entrada se olvidó: desaparece de la bóveda visible. */
fun vaultRemoveState(
    state: PixieDustUiState,
    bssid: String
): PixieDustUiState = state.copy(
    vault = state.vault.filterNot { it.bssid.equals(bssid, ignoreCase = true) }
)

/**
 * Línea tal como debe verse en la consola de la sesión.
 *
 * Las líneas con material crudo (el comando de pixiewps con dos claves DH de
 * 384 caracteres, los campos M3 en hex) son legales en el log de auditoría
 * —allí van completas—, pero en pantalla una sola de ellas ocupa todo el
 * registro envuelta y desplaza los hitos que el usuario sí lee. Se recortan a
 * [maxChars] con elipsis; todo lo demás pasa intacto. El recorte ocurre solo
 * en el camino de la consola: `auditEvents` ya guardó la línea completa.
 */
fun consoleDisplayLine(line: String, maxChars: Int = 200): String =
    if (line.length > maxChars) line.take(maxChars) + "…" else line
