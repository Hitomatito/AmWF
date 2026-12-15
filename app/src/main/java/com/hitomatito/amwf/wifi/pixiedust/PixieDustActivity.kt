/*
 * AmWF - Android WiFi Monitor Mode Controller
 * Copyright (C) 2026 Hitomatito
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.hitomatito.amwf.wifi.pixiedust

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toDrawable
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.core.widget.NestedScrollView
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.shape.MaterialShapeDrawable
import com.google.android.material.shape.ShapeAppearanceModel
import com.hitomatito.amwf.LocaleHelper
import com.hitomatito.amwf.R
import com.hitomatito.amwf.databinding.ActivityPixieDustBinding
import com.hitomatito.amwf.databinding.DialogPixieVaultBinding
import com.hitomatito.amwf.databinding.ItemPixieVaultEntryBinding
import com.hitomatito.amwf.databinding.SheetPixieNetworkPickerBinding
import com.hitomatito.amwf.databinding.SheetPixieSessionBinding
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date
import java.util.function.Consumer

/**
 * Pantalla de auditoría WPS Pixie Dust.
 *
 * Flujo: escanear redes, elegir una red con WPS en el selector y ejecutar la
 * auditoría en el mismo toque. No hay un botón «ejecutar» aparte: tocar una red
 * auditable la marca como objetivo y arranca el ataque. La barra inferior solo
 * aparece mientras hay una auditoría o un escaneo en curso, para poder
 * detenerlo.
 *
 * Requiere acceso root, permiso de escaneo WiFi (ACCESS_FINE_LOCATION en todas
 * las versiones y NEARBY_WIFI_DEVICES desde Android 13) y los binarios nativos
 * empaquetados en assets/wifi/ (ver BINARIES_SETUP.md).
 */
class PixieDustActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPixieDustBinding
    private lateinit var viewModel: PixieDustViewModel
    private lateinit var networkAdapter: PixieNetworkAdapter
    // La sesión vive en su propia hoja (mismo cristal que el selector): el
    // renderer y su binding se crean al abrirla y mueren con ella; un recreate
    // a mitad de auditoría los re-instancia en onCreate.
    private var sessionRenderer: PixieSessionRenderer? = null
    private var sessionSheetBinding: SheetPixieSessionBinding? = null
    private var sessionSheetDialog: BottomSheetDialog? = null

    // Hoja inferior que contiene la búsqueda, los filtros y la lista de redes.
    private var sheetBinding: SheetPixieNetworkPickerBinding? = null
    private var sheetDialog: BottomSheetDialog? = null
    // Diálogo del QR de la bóveda: se guarda para cerrarlo si la Activity
    // muere (rotación) — no sobrevive a la recreación y dejaría una ventana
    // huérfana sobre la Activity nueva.
    private var vaultDialog: AlertDialog? = null
    // RenderEffect reutilizable: crearlo una vez evita reconstruir los shaders
    // del blur cada vez que se abre el selector.
    // Listener del estado de blur del sistema para la ventana activa (hoja o
    // dialogo de la boveda): no es lifecycle-aware, se anula en dismiss/destroy.
    private var windowBlurListener: Consumer<Boolean>? = null
    private var cachedSheetSheen: GradientDrawable? = null
    private var cachedVaultDialogBackground: Drawable? = null
    private var vaultDialogShowingSensitiveData = false

    // Evita repetir auto-scroll y animaciones en cada emisión de estado.
    private var wasAttacking = false

    private var lastListSignature = ""
    private var activeFilter = NetworkFilter.ALL
    // Evita reconstruir las filas de la bóveda en cada emisión de estado.
    private var lastVaultSignature = ""

    // Permite retomar el escaneo al volver de Ajustes (permisos o ubicación).
    // Se guarda en el estado de la instancia para sobrevivir a rotaciones y a
    // la muerte del proceso mientras el usuario está fuera de la app.
    private var awaitingSettingsResult = false

    // Distingue «nunca se pidió» de «el usuario bloqueó el permiso». Antes del
    // primer intento shouldShowRequestPermissionRationale también devuelve
    // false, así que no se puede consultar isPermanentlyDenied sin este flag.
    private var permissionRequestAttempted = false

    private val permissionLauncher = registerForActivityResult(
        RequestMultiplePermissions()
    ) { granted ->
        permissionRequestAttempted = true
        // Se valida solo lo obligatorio: COARSE se pide junto a FINE para que
        // Android 12 muestre la opción «precisa», pero el sistema puede
        // dejarlo sin conceder aunque FINE sí se haya concedido.
        val allGranted = WifiScanPermissions.requiredPermissions()
            .all { granted[it] == true }
        when {
            !allGranted -> handleDeniedScanPermissions()
            !WifiScanPermissions.isLocationServicesEnabled(this) ->
                showLocationServicesDialog()
            else -> startScanAndOpenPicker()
        }
    }

    // Mismo tratamiento que MainActivity: el locale persistido se aplica en
    // attachBaseContext para que toda la pantalla (y sus diálogos) siga el
    // idioma elegido por el usuario, no el del sistema.
    override fun attachBaseContext(newBase: Context) {
        LocaleHelper.init(newBase)
        super.attachBaseContext(LocaleHelper.applyLocale(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        awaitingSettingsResult = savedInstanceState
            ?.getBoolean(STATE_AWAITING_SETTINGS) ?: false
        permissionRequestAttempted = savedInstanceState
            ?.getBoolean(STATE_PERMISSION_REQUESTED) ?: false
        WindowCompat.setDecorFitsSystemWindows(window, false)

        binding = ActivityPixieDustBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.rootLayout) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            view.updatePadding(
                left = bars.left,
                top = bars.top,
                right = bars.right,
                bottom = maxOf(bars.bottom, ime.bottom)
            )
            insets
        }

        viewModel = ViewModelProvider(this).get(PixieDustViewModel::class.java)

        setupNetworkList()
        setupObservers()
        setupListeners()

        // Sesión viva tras un recreate (idioma, rotación, proceso conservado):
        // la hoja de sesión se re-abre con el estado del ViewModel — el ataque
        // nunca se detuvo y la ventana es su única representación en pantalla.
        if (viewModel.uiState.value.session.startedAt != null) {
            openSessionSheet()
        }

        // La pantalla debe abrirse arriba y sin que el buscador robe el foco.
        binding.rootLayout.isFocusableInTouchMode = true
        binding.rootLayout.requestFocus()

        viewModel.loadInterfaces()

        // Si una auditoría anterior murió a medias (swipe-away, force-stop o
        // crash), su marcador pendiente enciende el WiFi aquí. Cubre también
        // el reingreso directo a esta pantalla desde recents sin pasar por
        // MainActivity; la restauración es idempotente (marcador a disco).
        lifecycleScope.launch {
            val restored = withContext(Dispatchers.IO) {
                if (PixieAttackRestore.isAttackInFlight()) null
                else PixieAttackRestore.restoreIfPending(applicationContext).let { result ->
                    if (!result && PixieAttackRestore.isAttackInFlight()) null else result
                }
            }
            when {
                restored == true -> Toast.makeText(
                    this@PixieDustActivity,
                    getString(R.string.pixie_restore_toast),
                    Toast.LENGTH_LONG
                ).show()
                restored == false && withContext(Dispatchers.IO) {
                    PixieAttackRestore.isPending(applicationContext)
                } -> Toast.makeText(
                    this@PixieDustActivity,
                    getString(R.string.pixie_restore_failed),
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        binding.scrollContent.post { binding.scrollContent.scrollTo(0, 0) }
    }

    override fun onResume() {
        super.onResume()
        if (!awaitingSettingsResult) return
        awaitingSettingsResult = false
        when {
            WifiScanPermissions.hasRuntimePermissions(this) &&
                WifiScanPermissions.isLocationServicesEnabled(this) ->
                startScanAndOpenPicker()
            !WifiScanPermissions.hasRuntimePermissions(this) ->
                handleDeniedScanPermissions()
            else -> showLocationServicesDialog()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_AWAITING_SETTINGS, awaitingSettingsResult)
        outState.putBoolean(STATE_PERMISSION_REQUESTED, permissionRequestAttempted)
    }

    override fun onDestroy() {
        sheetDialog?.dismiss()
        sessionSheetDialog?.dismiss()
        vaultDialog?.dismiss()
        clearWindowBlur()
        super.onDestroy()
    }

    /**
     * La ventana de sesión: misma hoja de cristal con blur del sistema que el
     * selector de redes. Se abre al arrancar la auditoría, NO es descartable
     * mientras corre (el stop es la única salida — un back o toque fuera no
     * deja la auditoría a medias) y un recreate la re-abre con el estado vivo
     * del ViewModel. Al terminar muestra el resultado y pasa a descartable.
     */
    private fun openSessionSheet() {
        if (sessionSheetDialog?.isShowing == true) return

        val sheet = SheetPixieSessionBinding.inflate(layoutInflater)
        sessionRenderer = PixieSessionRenderer(this, sheet)

        // El registro pegado al final solo si el usuario no está leyendo más
        // arriba; la consola se aísla del gesto de la hoja (mismo trato que
        // tenía como tarjeta).
        sheet.svConsole.isNestedScrollingEnabled = false
        sheet.svConsole.setOnScrollChangeListener { view, _, _, _, _ ->
            val scroll = view as NestedScrollView
            val content = scroll.getChildAt(0)
            sessionRenderer?.consoleAtBottom = content == null ||
                scroll.scrollY + scroll.height >= content.height - 24
        }

        sheet.btnStopSession.setOnClickListener { viewModel.stopAttack() }

        sheet.btnToggleConsole.setOnClickListener {
            sessionRenderer?.let { renderer ->
                renderer.consoleExpanded = !renderer.consoleExpanded
                if (renderer.consoleExpanded) renderer.consoleAtBottom = true
                renderer.update(viewModel.uiState.value)
            }
        }

        sheet.btnClearConsole.setOnClickListener {
            sessionRenderer?.let { renderer ->
                renderer.consoleExpanded = true
                renderer.consoleAtBottom = true
            }
            viewModel.clearConsole()
            sessionRenderer?.update(viewModel.uiState.value)
        }

        sheet.btnCopyLog.setOnClickListener {
            val log = viewModel.uiState.value.consoleLines.joinToString("\n")
            if (log.isNotBlank()) {
                viewModel.emitEvent(PixieDustEvent.CopyToClipboard(log))
            }
        }

        sheet.btnCopyPin.setOnClickListener {
            val pin = (viewModel.uiState.value.session.result as? PixieDustResult.Success)?.wpsPin
            if (!pin.isNullOrBlank()) {
                viewModel.emitEvent(PixieDustEvent.CopyToClipboard(pin))
            }
        }

        sheet.btnCopyPsk.setOnClickListener {
            val psk = (viewModel.uiState.value.session.result as? PixieDustResult.Success)?.wpaPsk
            if (!psk.isNullOrBlank()) {
                viewModel.emitEvent(PixieDustEvent.CopyToClipboard(psk))
            }
        }

        sheet.btnCopyResult.setOnClickListener {
            val text = resultText(viewModel.uiState.value.session.result)
            if (text.isNotBlank()) {
                viewModel.emitEvent(PixieDustEvent.CopyToClipboard(text))
            }
        }

        // Fin de sesión: estas acciones cierran la hoja y abren el siguiente
        // paso. El ViewModel conserva el resultado hasta que una nueva
        // selección lo reinicie.
        sheet.btnRescanResult.setOnClickListener {
            closeSessionSheet()
            ensureScanPermissions()
        }

        sheet.btnChangeNetworkResult.setOnClickListener {
            closeSessionSheet()
            if (viewModel.uiState.value.scan.networks.isEmpty()) {
                ensureScanPermissions()
            } else {
                openNetworkPicker()
            }
        }

        val dialog = BottomSheetDialog(this)
        dialog.setContentView(sheet.root)
        // Mientras corre NO es descartable; render() lo relaja al terminar.
        dialog.setCancelable(false)
        dialog.setOnDismissListener {
            sessionSheetBinding = null
            sessionSheetDialog = null
            sessionRenderer = null
            clearWindowBlur()
        }
        dialog.setOnShowListener {
            val behavior = dialog.behavior
            behavior.maxHeight = (resources.displayMetrics.heightPixels * 0.92f).toInt()
            behavior.skipCollapsed = true
            behavior.state = BottomSheetBehavior.STATE_EXPANDED
            configureWindowBlur(dialog.window)
            styleSheetSurface(dialog, sheet.root)
        }

        sessionSheetBinding = sheet
        sessionSheetDialog = dialog
        // Primer render con el estado actual: una reapertura a mitad de sesión
        // aparece con el cronómetro y el registro ya en marcha.
        sessionRenderer?.update(viewModel.uiState.value)
        dialog.show()
    }

    private fun closeSessionSheet() {
        sessionSheetDialog?.dismiss()
    }

    private fun setupNetworkList() {
        networkAdapter = PixieNetworkAdapter { network ->
            if (network.isAuditable()) {
                viewModel.selectNetwork(network)
                closeNetworkPicker()
                // Tocar la red es la acción completa: la selecciona y arranca
                // la auditoría. No hay botón «ejecutar» aparte; el ataque root y
                // el corte temporal de WiFi son intencionales al elegir la red.
                // La ventana de sesión se abre sola al llegar el estado de
                // ataque (render), con el renderer nuevo y limpio.
                viewModel.startAttack()
            } else {
                Toast.makeText(
                    this,
                    getString(R.string.pixie_wps_required),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    /**
     * Abre la hoja inferior con el buscador, los filtros y la lista de redes.
     * Se reutiliza la misma instancia mientras está visible para no perder el
     * scroll ni el estado de los filtros.
     */
    private fun openNetworkPicker() {
        if (sheetDialog?.isShowing == true) return

        val sheet = SheetPixieNetworkPickerBinding.inflate(layoutInflater)
        sheet.rvNetworks.layoutManager = LinearLayoutManager(this)
        sheet.rvNetworks.adapter = networkAdapter

        // Evita que el buscador robe el foco y abra el teclado al mostrar la hoja.
        sheet.root.isFocusableInTouchMode = true
        sheet.root.requestFocus()

        sheet.etSearch.doAfterTextChanged { text ->
            viewModel.setSearchQuery(text?.toString().orEmpty())
        }

        // La hoja se infla de nuevo en cada apertura: refleja el filtro activo.
        sheet.chipGroupFilters.check(activeFilter.chipId)

        sheet.chipGroupFilters.setOnCheckedStateChangeListener { _, checkedIds ->
            val newFilter = networkFilterForChip(checkedIds.firstOrNull())
            if (newFilter != activeFilter) {
                activeFilter = newFilter
                render(viewModel.uiState.value)
            }
        }

        sheet.btnCloseSheet.setOnClickListener { closeNetworkPicker() }
        sheet.btnRescanSheet.setOnClickListener {
            ensureScanPermissions()
        }
        sheet.btnScanEmpty.setOnClickListener {
            ensureScanPermissions()
        }

        val dialog = BottomSheetDialog(this)
        dialog.setContentView(sheet.root)
        dialog.setOnDismissListener {
            sheetBinding = null
            sheetDialog = null
            lastListSignature = ""
            clearWindowBlur()
        }
        dialog.setOnShowListener {
            val behavior = dialog.behavior
            // Deja ver la pantalla principal detrás: se comporta como hoja, no
            // como una pantalla completa.
            behavior.maxHeight = (resources.displayMetrics.heightPixels * 0.92f).toInt()
            behavior.skipCollapsed = true
            behavior.state = BottomSheetBehavior.STATE_EXPANDED
            configureSheetWindow(dialog, sheet.root)
        }

        sheetBinding = sheet
        sheetDialog = dialog
        render(viewModel.uiState.value)
        dialog.show()
    }

    private fun closeNetworkPicker() {
        sheetDialog?.dismiss()
    }

    /**
     * Fondo de la hoja de redes: se sustituye el relleno opaco del tema del
     * diálogo (lo que se veía como un fondo negro) por una ventana transparente
     * con atenuación suave. En Android 12+ se difumina además la Activity que
     * queda detrás; la superficie de la lista sigue siendo opaca para que el
     * texto y los filtros se lean bien.
     */
    private fun configureSheetWindow(dialog: BottomSheetDialog, sheetContent: View) {
        val window = dialog.window ?: return
        // El diálogo tiene ventana y tema propios: sin esto, Android pinta la
        // navigation bar como una franja opaca al final del selector, ajena al
        // difuminado de la Activity. Edge-to-edge + barra transparente la
        // integran en el cristal (el padding se compensa abajo).
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
        ViewCompat.setOnApplyWindowInsetsListener(sheetContent) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            view.updatePadding(bottom = bars.bottom)
            insets
        }
        window.setDimAmount(SHEET_DIM_AMOUNT)
        window.setBackgroundDrawable(Color.TRANSPARENT.toDrawable())
        styleSheetSurface(dialog, sheetContent)
        configureWindowBlur(window)
    }

    /**
     * Cristal de la hoja: relleno de superficie translúcido (deja ver el blur
     * del sistema en toda la ventana) y un hairline claro que define el
     * borde. [mutate] conserva la forma redondeada del MaterialShapeDrawable
     * de Material; las tarjetas aplican el mismo lenguaje visual en el adapter.
     */
    private fun styleSheetSurface(dialog: BottomSheetDialog, content: View) {
        val background = dialog
            .findViewById<FrameLayout>(com.google.android.material.R.id.design_bottom_sheet)
            ?.background?.mutate() ?: return
        // El relleno no es la superficie pura: un +5% de blanco constante.
        // El blur-behind solo es perceptible donde detrás hay CONTENIDO
        // (desenfocar un color uniforme da ese mismo color), asi que sobre
        // las zonas vacias del fondo el panel se leeria como plastico plano.
        // El enfoque anterior lo disimulaba con un realce de brillo que el
        // blur del sistema no tiene; el alzado propio del cristal lo sustituye.
        val surface = ColorUtils.setAlphaComponent(
            ColorUtils.blendARGB(
                ContextCompat.getColor(this, R.color.md_theme_surface),
                Color.WHITE,
                GLASS_SURFACE_LIFT
            ),
            SHEET_SURFACE_ALPHA
        )
        if (background is MaterialShapeDrawable) {
            background.fillColor = ColorStateList.valueOf(surface)
            background.strokeColor = ColorStateList.valueOf(
                Color.argb(GLASS_STROKE_ALPHA, 255, 255, 255)
            )
            background.strokeWidth = resources.displayMetrics.density
        } else {
            background.alpha = SHEET_SURFACE_ALPHA
        }

        // Reflejo en ambos bordes: arriba da profundidad al cristal y abajo
        // evita que el pie se lea como una franja plana. Sobre fondo liso el
        // blur del sistema no se aprecia (desenfocar un color uniforme da ese
        // mismo color) y el pie solo tiene el alzado del relleno; el reflejo
        // es lo que mantiene el panel continuo de arriba abajo.
        content.background = sheetSheen()
    }

    /** Reflejo cacheado: no recrear el drawable en cada apertura de la hoja. */
    private fun sheetSheen(): GradientDrawable {
        cachedSheetSheen?.let { return it }
        val corner = SHEET_CORNER_RADIUS_DP * resources.displayMetrics.density
        return GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(
                Color.argb(GLASS_SHEEN_ALPHA, 255, 255, 255),
                Color.TRANSPARENT,
                Color.argb(GLASS_BOTTOM_SHEEN_ALPHA, 255, 255, 255)
            )
        ).apply {
            cornerRadii = floatArrayOf(corner, corner, corner, corner, 0f, 0f, 0f, 0f)
        }.also { cachedSheetSheen = it }
    }

    /**
     * Difuminado del fondo tras la hoja y el dialogo de la boveda: el camino
     * del sistema (FLAG_BLUR_BEHIND, Android 12+) en vez de un RenderEffect
     * propio sobre el decor. El compositor lo integra con la animacion de la
     * hoja (sin el pop de un frame), el coste no se paga re-difuminando los
     * ~2,6 Mpx del decor en cada frame del escaneo/sesion, y respeta los
     * interruptores del usuario («Quitar animaciones» de accesibilidad,
     * ahorro de bateria, el toggle propio de MIUI). El listener consulta el
     * estado del sistema y apaga el flag en caliente si lo prohibe; en API
     * < 31, o con blur del sistema desactivado, quedan la superficie
     * translucida + dim: el lenguaje cristal se mantiene sin difuminado
     * (fallback deliberado, no silencio).
     */
    private fun configureWindowBlur(window: Window?) {
        clearWindowBlur()
        if (window == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        window.attributes = window.attributes.also {
            it.flags = it.flags or WindowManager.LayoutParams.FLAG_BLUR_BEHIND
            // Radio en DP: el fijo en pixeles daba ~12 dp en densidades altas
            // y un vidrio de intensidad distinta en cada dispositivo.
            it.blurBehindRadius = (BLUR_RADIUS_DP * resources.displayMetrics.density).toInt()
        }
        val listener = Consumer<Boolean> { systemAllows ->
            window.attributes = window.attributes.also {
                it.flags = if (systemAllows) {
                    it.flags or WindowManager.LayoutParams.FLAG_BLUR_BEHIND
                } else {
                    it.flags and WindowManager.LayoutParams.FLAG_BLUR_BEHIND.inv()
                }
            }
        }
        windowBlurListener = listener
        windowManager.addCrossWindowBlurEnabledListener(listener)
    }

    private fun clearWindowBlur() {
        val listener = windowBlurListener ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            windowManager.removeCrossWindowBlurEnabledListener(listener)
        }
        windowBlurListener = null
    }

    private fun setupObservers() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState.collect { state -> render(state) }
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiEvent.collect { event ->
                    when (event) {
                        is PixieDustEvent.CopyToClipboard -> {
                            val clipboard =
                                getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            val clip = ClipData.newPlainText("pixie_dust", event.text)
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                clip.description.extras = PersistableBundle().apply {
                                    putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                                }
                            }
                            clipboard.setPrimaryClip(clip)
                            Toast.makeText(
                                this@PixieDustActivity,
                                getString(R.string.pixie_copied),
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                        is PixieDustEvent.AuditLogsDeleted -> {
                            val message = if (event.failed) {
                                resources.getQuantityString(
                                    R.plurals.pixie_logs_delete_partial,
                                    event.count,
                                    event.count
                                )
                            } else {
                                resources.getQuantityString(
                                    R.plurals.pixie_logs_deleted,
                                    event.count,
                                    event.count
                                )
                            }
                            Toast.makeText(
                                this@PixieDustActivity,
                                message,
                                Toast.LENGTH_SHORT
                            ).show()
                        }

                        PixieDustEvent.VaultStorageWarning -> {
                            Toast.makeText(
                                this@PixieDustActivity,
                                R.string.pixie_vault_storage_warning,
                                Toast.LENGTH_LONG
                            ).show()
                        }

                        is PixieDustEvent.VaultEntryDeleted -> {
                            Toast.makeText(
                                this@PixieDustActivity,
                                getString(R.string.pixie_vault_deleted_toast, event.ssid),
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }
            }
        }
    }

    private fun setupListeners() {
        binding.btnBack.setOnClickListener {
            onBackPressedDispatcher.onBackPressed()
        }

        binding.btnScan.setOnClickListener {
            // Si ya hay resultados, el botón solo abre el selector; volver a
            // escanear queda como acción explícita dentro de la hoja.
            val current = viewModel.uiState.value
            if (current.scan.hasScanned && !current.scan.isScanning) {
                openNetworkPicker()
            } else {
                ensureScanPermissions()
            }
        }

        binding.btnStop.setOnClickListener {
            viewModel.stopAttack()
        }

        // Higiene de credenciales: siempre visible (no depende de una sesión
        // en curso) y con confirmación, porque borra archivos con PIN/PSK.
        binding.btnDeleteLogs.setOnClickListener {
            confirmDeleteAuditLogs()
        }
    }

    /**
     * Comprueba permisos y servicios de ubicación antes de escanear. Si falta
     * algo, muestra el diálogo correspondiente; si todo está listo, arranca el
     * escaneo y abre el selector de redes.
     */
    private fun ensureScanPermissions() {
        if (!WifiScanPermissions.hasRuntimePermissions(this)) {
            // Antes del primer intento no se puede distinguir «nunca pedido» de
            // «bloqueado»: shouldShowRequestPermissionRationale devuelve false
            // en ambos casos. Solo tras un intento fallido se consulta.
            if (permissionRequestAttempted &&
                WifiScanPermissions.isPermanentlyDenied(this)
            ) {
                showPermissionSettingsDialog()
            } else {
                permissionRequestAttempted = true
                permissionLauncher.launch(WifiScanPermissions.runtimePermissions())
            }
            return
        }
        if (!WifiScanPermissions.isLocationServicesEnabled(this)) {
            showLocationServicesDialog()
            return
        }
        startScanAndOpenPicker()
    }

    private fun startScanAndOpenPicker() {
        viewModel.clearConsole()
        viewModel.scanNetworks()
        openNetworkPicker()
    }

    /**
     * El usuario denegó la solicitud. Distinguimos entre una denegación
     * recuperable (se puede volver a preguntar) y una definitiva (solo se
     * puede conceder desde Ajustes).
     */
    private fun handleDeniedScanPermissions() {
        if (WifiScanPermissions.isPermanentlyDenied(this)) {
            showPermissionSettingsDialog()
        } else {
            showPermissionRationaleDialog()
        }
    }

    private fun showPermissionRationaleDialog() {
        // El texto debe reflejar lo que realmente falta: en Android 13+ puede
        // estar concedido NEARBY y denegada solo la ubicación.
        val needsNearby = WifiScanPermissions.deniedPermissions(this)
            .contains(WifiScanPermissions.PERMISSION_NEARBY_WIFI_DEVICES)
        val message = if (needsNearby) {
            getString(R.string.pixie_permission_rationale_nearby)
        } else {
            getString(R.string.pixie_permission_rationale_location)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.pixie_permission_title)
            .setMessage(message)
            .setPositiveButton(R.string.pixie_permission_retry) { _, _ ->
                permissionLauncher.launch(WifiScanPermissions.runtimePermissions())
            }
            .setNegativeButton(R.string.pixie_permission_cancel, null)
            .show()
    }

    /**
     * Confirmación antes de borrar los logs guardados: es destructivo y los
     * archivos contienen credenciales en texto claro — justo lo que se busca
     * borrar, pero nunca sin pedirlo.
     */
    private fun confirmDeleteAuditLogs() {
        AlertDialog.Builder(this)
            .setTitle(R.string.pixie_logs_delete_title)
            .setMessage(R.string.pixie_logs_delete_message)
            .setPositiveButton(R.string.pixie_logs_delete_confirm) { _, _ ->
                viewModel.deleteAuditLogs()
            }
            .setNegativeButton(R.string.pixie_permission_cancel, null)
            .show()
    }

    private fun showPermissionSettingsDialog() {
        AlertDialog.Builder(this)
            .setTitle(R.string.pixie_permission_blocked_title)
            .setMessage(R.string.pixie_permission_blocked_message)
            .setPositiveButton(R.string.pixie_open_settings) { _, _ ->
                awaitingSettingsResult = true
                startActivity(WifiScanPermissions.appSettingsIntent(this))
            }
            .setNegativeButton(R.string.pixie_permission_cancel, null)
            .show()
    }

    private fun showLocationServicesDialog() {
        AlertDialog.Builder(this)
            .setTitle(R.string.pixie_location_services_title)
            .setMessage(R.string.pixie_location_services_message)
            .setPositiveButton(R.string.pixie_enable_location) { _, _ ->
                awaitingSettingsResult = true
                startActivity(WifiScanPermissions.locationSettingsIntent())
            }
            .setNegativeButton(R.string.pixie_permission_cancel, null)
            .show()
    }

    private fun render(state: PixieDustUiState) {
        updateSensitiveWindowFlag(
            state.session.result is PixieDustResult.Success || vaultDialogShowingSensitiveData
        )
        binding.btnScan.isEnabled = !state.scan.isScanning && !state.session.isAttacking
        binding.btnScan.text = when {
            state.scan.isScanning -> getString(R.string.pixie_scanning)
            state.scan.selectedNetwork != null -> getString(R.string.pixie_change_network_button)
            state.scan.hasScanned -> getString(R.string.pixie_choose_network_button)
            else -> getString(R.string.pixie_scan_networks)
        }

        binding.tvInterfaces.text = if (state.interfacesAvailable) {
            getString(R.string.pixie_interface_value, state.selectedInterface)
        } else {
            getString(R.string.pixie_no_interfaces)
        }

        val auditableCount = state.scan.networks.count { it.isAuditable() }
        val bands = bandsBySsid(state.scan.networks)
        val dualBandCount = countDualBandNetworks(bands)
        updateFilterChipCounts(state.scan.networks, bands)
        if (state.scan.isScanning && activeFilter != NetworkFilter.ALL) {
            activeFilter = NetworkFilter.ALL
            sheetBinding?.chipGroupFilters?.check(R.id.chipAll)
        }
        binding.tvScanStatus.text = when {
            state.scan.isScanning -> getString(R.string.pixie_scan_status_scanning)
            state.scan.hasScanned -> resources.getQuantityString(
                R.plurals.pixie_scan_status_done,
                state.scan.networks.size,
                state.scan.networks.size,
                auditableCount
            )
            else -> getString(R.string.pixie_scan_status_idle)
        }

        updateNetworkPicker(state, bands, dualBandCount)

        // Durante la auditoría la pantalla se centra en la sesión: se oculta
        // la tarjeta de escaneo para que el registro no compita ni desplace la vista.
        val running = state.session.isAttacking
        binding.cardScan.visibility = if (running) View.GONE else View.VISIBLE
        binding.tvLegalFooter.visibility = if (running) View.GONE else View.VISIBLE
        // La bóveda acompaña a la tarjeta de escaneo: fuera de la auditoría
        // llena la zona baja de la pantalla; durante el ataque no compite.
        binding.cardVault.root.visibility = if (running) View.GONE else View.VISIBLE
        updateVaultCard(state)

        val busy = state.session.isAttacking || state.scan.isScanning
        // La barra solo existe para poder detener lo que está en marcha.
        binding.bottomBar.visibility = if (busy) View.VISIBLE else View.GONE
        binding.btnStop.isEnabled = busy
        binding.btnStop.text = if (state.scan.isScanning && !state.session.isAttacking) {
            getString(R.string.pixie_stop_scan)
        } else {
            getString(R.string.pixie_stop_attack)
        }

        // El aviso de binarios nativos es persistente; el error de escaneo o
        // de selección es transitorio y tiene prioridad mientras esté visible.
        val visibleError = state.errorMessage ?: state.nativeError
        binding.tvError.text = visibleError ?: ""
        binding.tvError.visibility =
            if (visibleError.isNullOrBlank()) View.GONE else View.VISIBLE

        // La sesión vive en su propia hoja: se abre al arrancar la auditoría
        // (cerrando el selector si quedara abierto) y NO es descartable
        // mientras corre — el stop es la única salida, un back accidental no
        // puede dejar la auditoría a medias. Al terminar el resultado queda
        // en la hoja, que pasa a ser descartable (back o toque fuera).
        if (state.session.isAttacking && !wasAttacking) {
            closeNetworkPicker()
            openSessionSheet()
        }
        sessionSheetBinding?.let { sheet ->
            sessionRenderer?.update(state)
            sessionSheetDialog?.setCancelable(!state.session.isAttacking)
            sheet.btnStopSession.visibility =
                if (state.session.isAttacking) View.VISIBLE else View.GONE
        }
        wasAttacking = state.session.isAttacking
    }

    /**
     * Pinta la hoja inferior. Si no está abierta no hay nada que actualizar: la
     * lista se sincroniza al abrirla con [openNetworkPicker].
     */
    private fun updateNetworkPicker(
        state: PixieDustUiState,
        bands: Map<String, Set<WifiBand>>,
        dualBandCount: Int
    ) {
        val sheet = sheetBinding ?: return

        // Mantener el campo sincronizado cuando el ViewModel limpia la búsqueda.
        val query = state.scan.searchQuery
        if (sheet.etSearch.text?.toString() != query) {
            sheet.etSearch.setText(query)
            sheet.etSearch.setSelection(query.length)
        }

        val filtered = filterNetworks(state.scan.networks, activeFilter, query, bands)
        val searchVisible = state.scan.networks.isNotEmpty() && !state.scan.isScanning
        sheet.btnRescanSheet.isEnabled = !state.scan.isScanning && !state.session.isAttacking
        sheet.btnRescanSheet.setText(
            if (state.scan.isScanning) R.string.pixie_scanning else R.string.pixie_sheet_rescan_short
        )
        sheet.tilSearch.visibility = if (searchVisible) View.VISIBLE else View.GONE
        sheet.filterScroll.visibility = if (searchVisible) View.VISIBLE else View.GONE
        sheet.tvNetworksCount.visibility = if (searchVisible) View.VISIBLE else View.GONE
        if (searchVisible) {
            sheet.tvNetworksCount.text = when {
                activeFilter != NetworkFilter.ALL -> resources.getQuantityString(
                    R.plurals.pixie_networks_filtered,
                    state.scan.networks.size,
                    filtered.size,
                    state.scan.networks.size
                )
                dualBandCount > 0 -> resources.getQuantityString(
                    R.plurals.pixie_networks_summary,
                    state.scan.networks.size,
                    state.scan.networks.size,
                    dualBandCount
                )
                else -> resources.getQuantityString(
                    R.plurals.pixie_networks_count,
                    state.scan.networks.size,
                    state.scan.networks.size
                )
            }
        }

        networkAdapter.submitList(
            filtered.map {
                val allBands = bands[it.displayName].orEmpty()
                PixieNetworkAdapter.Item(
                    network = it,
                    selected = it.bssid == state.scan.selectedNetwork?.bssid,
                    otherBands = allBands - it.band()
                )
            }
        )
        resetListScrollIfResultsChanged(sheet, filtered)
        updateEmptyState(sheet, state, filtered)
    }

    private fun updateEmptyState(
        sheet: SheetPixieNetworkPickerBinding,
        state: PixieDustUiState,
        filtered: List<PixieDustNetwork>
    ) {
        val isEmpty = filtered.isEmpty()
        sheet.layoutNetworksEmpty.visibility = if (isEmpty) View.VISIBLE else View.GONE
        sheet.rvNetworks.visibility = if (isEmpty) View.GONE else View.VISIBLE
        sheet.pbScanEmpty.visibility = if (state.scan.isScanning) View.VISIBLE else View.GONE
        sheet.ivEmptyIcon.visibility = if (state.scan.isScanning) View.GONE else View.VISIBLE

        // El botón solo tiene sentido cuando de verdad no hay redes: si el
        // vacío viene de un filtro o una búsqueda, repetir el escaneo no ayuda.
        sheet.btnScanEmpty.visibility =
            if (!state.scan.isScanning && state.scan.networks.isEmpty()) View.VISIBLE else View.GONE

        val titleRes: Int
        val messageRes: Int
        when {
            state.scan.isScanning -> {
                titleRes = R.string.pixie_empty_scanning_title
                messageRes = R.string.pixie_empty_scanning_message
            }
            state.scan.networks.isEmpty() && !state.scan.hasScanned -> {
                titleRes = R.string.pixie_empty_idle_title
                messageRes = R.string.pixie_empty_idle_message
            }
            state.scan.networks.isEmpty() -> {
                titleRes = R.string.pixie_empty_none_title
                messageRes = R.string.pixie_empty_none_message
            }
            else -> {
                titleRes = R.string.pixie_empty_no_match_title
                messageRes = R.string.pixie_empty_no_match_message
            }
        }
        sheet.tvEmptyTitle.setText(titleRes)
        sheet.tvEmptyMessage.setText(messageRes)
    }

    /**
     * La lista conserva su scroll entre emisiones. Si cambian los resultados (no
     * solo la selección), volvemos arriba para no dejar una fila recortada.
     */
    private fun resetListScrollIfResultsChanged(
        sheet: SheetPixieNetworkPickerBinding,
        filtered: List<PixieDustNetwork>
    ) {
        val signature = filtered.joinToString("|") { it.bssid }
        if (signature == lastListSignature) return
        lastListSignature = signature
        sheet.rvNetworks.post { sheet.rvNetworks.scrollToPosition(0) }
    }

    private fun resultText(result: PixieDustResult?): String = when (result) {
        is PixieDustResult.Success -> getString(
            R.string.pixie_result_success,
            result.wpsPin ?: getString(R.string.pixie_not_available),
            result.wpaPsk ?: getString(R.string.pixie_not_available)
        )
        is PixieDustResult.Failure ->
            getString(R.string.pixie_result_failure, result.reason)
        null -> ""
    }

    /** Chip de la hoja que corresponde a cada filtro. */
    private val NetworkFilter.chipId: Int
        get() = CHIP_BY_FILTER.getValue(this)

    /**
     * Pinta el contador de cada chip con la lista actual del escaneo. La
     * decisión de qué entra en cada filtro es la función pura
     * [networksMatchingFilter]; aquí solo se formatea el texto.
     */
    private fun updateFilterChipCounts(
        networks: List<PixieDustNetwork>,
        bands: Map<String, Set<WifiBand>>
    ) {
        val sheet = sheetBinding ?: return
        fun count(filter: NetworkFilter) = networksMatchingFilter(networks, filter, bands).size
        sheet.chipAll.text = getString(R.string.pixie_filter_all, count(NetworkFilter.ALL))
        sheet.chipAuditable.text =
            getString(R.string.pixie_filter_auditable, count(NetworkFilter.AUDITABLE))
        sheet.chipGoodSignal.text =
            getString(R.string.pixie_filter_good_signal, count(NetworkFilter.STRONG_SIGNAL))
        sheet.chipLocked.text =
            getString(R.string.pixie_filter_locked, count(NetworkFilter.WPS_LOCKED))
        sheet.chipBand24.text = getString(R.string.pixie_filter_band24, count(NetworkFilter.BAND_24))
        sheet.chipBand5.text = getString(R.string.pixie_filter_band5, count(NetworkFilter.BAND_5))
        sheet.chipDualBand.text = getString(R.string.pixie_filter_dual, count(NetworkFilter.DUAL_BAND))
    }

    /** Traduce el chip marcado (o ninguno) al filtro que aplica la lista. */
    private fun networkFilterForChip(chipId: Int?): NetworkFilter =
        chipId?.let(FILTER_BY_CHIP::get) ?: NetworkFilter.ALL

    /**
     * Pinta la bóveda de claves recuperadas. Las filas solo se reconstruyen
     * cuando cambia la firma (BSSID + fecha): el resto de emisiones de estado
     * no debe parpadear la tarjeta.
     */
    private fun updateVaultCard(state: PixieDustUiState) {
        val card = binding.cardVault
        val empty = state.vault.isEmpty()
        card.tvVaultEmpty.visibility = if (empty) View.VISIBLE else View.GONE
        card.layoutVaultEntries.visibility = if (empty) View.GONE else View.VISIBLE

        val signature = state.vault.joinToString("|") { "${it.bssid}:${it.obtainedAtMs}" }
        if (signature == lastVaultSignature) return
        lastVaultSignature = signature

        card.layoutVaultEntries.removeAllViews()
        val dateFormat = DateFormat.getDateTimeInstance(
            DateFormat.MEDIUM,
            DateFormat.SHORT,
            resources.configuration.locales[0]
        )
        state.vault.forEach { entry ->
            val row = ItemPixieVaultEntryBinding.inflate(layoutInflater, card.layoutVaultEntries, false)
            row.tvVaultSsid.text = entry.ssid
            row.tvVaultDate.text = getString(R.string.pixie_vault_obtained_at, dateFormat.format(Date(entry.obtainedAtMs)))
            row.root.setOnClickListener { showVaultEntryDialog(entry) }
            card.layoutVaultEntries.addView(row.root)
        }
    }

    /**
     * Diálogo de una clave recuperada: QR para que otro dispositivo se conecte
     * y la contraseña a la vista, con copiar y olvidar. El QR se genera fuera
     * del hilo principal; mientras llega, el diálogo ya muestra la contraseña.
     *
     * El diálogo comparte el lenguaje visual de la hoja de redes: la Activity
     * detrás se difumina y el panel se vuelve cristal translúcido con
     * hairline (los botones estándar de Material quedan sobre el mismo panel).
     * El QR vive sobre un card BLANCO puro: es la única excepción de color del
     * tema porque el contraste del escáner lo exige.
     */
    private fun showVaultEntryDialog(entry: PixieVaultEntry) {
        val dialogBinding = DialogPixieVaultBinding.inflate(layoutInflater)
        dialogBinding.tvVaultPsk.text = entry.wpaPsk
        vaultDialogShowingSensitiveData = true
        updateSensitiveWindowFlag(true)
        dialogBinding.ivVaultQr.contentDescription =
            getString(R.string.pixie_vault_qr_description_arg, entry.ssid)

        val dialog = AlertDialog.Builder(this)
            .setTitle(entry.ssid)
            .setView(dialogBinding.root)
            .show()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        vaultDialog = dialog

        // Acciones en baldosas dentro del panel: nada de texto suelto del
        // sistema. Copiar mantiene el diálogo abierto (el QR sigue a la vista);
        // olvidar y cerrar lo terminan.
        dialogBinding.btnVaultCopy.setOnClickListener {
            viewModel.emitEvent(PixieDustEvent.CopyToClipboard(entry.wpaPsk))
        }
        dialogBinding.btnVaultForget.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle(R.string.pixie_vault_forget_title)
                .setMessage(R.string.pixie_vault_forget_message)
                .setPositiveButton(R.string.pixie_vault_forget_confirm) { _, _ ->
                    viewModel.deleteVaultEntry(entry.bssid)
                    dialog.dismiss()
                }
                .setNegativeButton(R.string.pixie_vault_dismiss, null)
                .show()
        }
        dialogBinding.btnVaultDismiss.setOnClickListener { dialog.dismiss() }

        dialog.window?.let { window ->
            window.setDimAmount(SHEET_DIM_AMOUNT)
            window.setBackgroundDrawable(vaultDialogBackground())
            configureWindowBlur(window)
        }
        dialog.setOnDismissListener {
            vaultDialog = null
            vaultDialogShowingSensitiveData = false
            updateSensitiveWindowFlag(
                viewModel.uiState.value.session.result is PixieDustResult.Success
            )
            clearWindowBlur()
        }

        lifecycleScope.launch {
            val bitmap = withContext(Dispatchers.Default) { buildWifiQrBitmap(entry) }
            if (!isFinishing && !isDestroyed) dialogBinding.ivVaultQr.setImageBitmap(bitmap)
        }
    }

    private fun updateSensitiveWindowFlag(showingCredentials: Boolean) {
        if (showingCredentials) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    /**
     * Cristal del diálogo de la bóveda: misma superficie translúcida con
     * hairline que la hoja de redes. Algo más opaca porque el diálogo es
     * pequeño y el texto necesita contraste — pero no tanto como antes
     * (0xD9 vs 0xE6): casi opaca, el difuminado de su ventana no asomaba
     * y el diálogo se leía como un AlertDialog plástico.
     */
    private fun vaultDialogBackground(): Drawable {
        cachedVaultDialogBackground?.let { return it }
        val shape = MaterialShapeDrawable()
        shape.fillColor = ColorStateList.valueOf(
            ColorUtils.setAlphaComponent(
                ColorUtils.blendARGB(
                    ContextCompat.getColor(this, R.color.md_theme_surface),
                    Color.WHITE,
                    GLASS_SURFACE_LIFT
                ),
                VAULT_DIALOG_SURFACE_ALPHA
            )
        )
        shape.strokeColor = ColorStateList.valueOf(
            Color.argb(GLASS_STROKE_ALPHA, 255, 255, 255)
        )
        shape.strokeWidth = resources.displayMetrics.density
        val corner = SHEET_CORNER_RADIUS_DP * resources.displayMetrics.density
        shape.shapeAppearanceModel = ShapeAppearanceModel.builder()
            .setAllCornerSizes(corner)
            .build()
        return shape.also { cachedVaultDialogBackground = it }
    }

    /** Matriz QR → Bitmap blanco/negro puro (máximo contraste para el escáner). */
    private fun buildWifiQrBitmap(entry: PixieVaultEntry): Bitmap {
        val size = 512
        val matrix = QRCodeWriter().encode(
            wifiQrPayload(entry.ssid, entry.wpaPsk),
            BarcodeFormat.QR_CODE,
            size,
            size
        )
        val pixels = IntArray(size * size) { index ->
            if (matrix[index % size, index / size]) Color.BLACK else Color.WHITE
        }
        return Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888)
    }

    private companion object {
        private const val STATE_AWAITING_SETTINGS = "awaiting_settings_result"
        private const val STATE_PERMISSION_REQUESTED = "permission_request_attempted"
        // Poco dim para que el difuminado se aprecie, y radio generoso: con un
        // fondo oscuro y casi uniforme, un blur débil no se nota.
        private const val SHEET_DIM_AMOUNT = 0.18f
        // Radio del difuminado del sistema, en DP (density-scaled).
        private const val BLUR_RADIUS_DP = 10
        // Superficie de cristal: translúcida en toda la hoja, con hairline y
        // reflejo superior redondeado como las esquinas de Material.
        private const val SHEET_SURFACE_ALPHA = 0x9E
        // Alzado de luminancia del cristal (+5% blanco): mantiene el panel
        // vivo sobre zonas vacias del fondo, donde el blur-behind no pinta
        // nada (desenfocar color uniforme da el mismo color).
        private const val GLASS_SURFACE_LIFT = 0.05f
        private const val GLASS_STROKE_ALPHA = 0x24
        private const val GLASS_SHEEN_ALPHA = 0x0F
        private const val GLASS_BOTTOM_SHEEN_ALPHA = 0x0A
        private const val SHEET_CORNER_RADIUS_DP = 28f
        // El diálogo de la bóveda es más pequeño: algo más opaco que la hoja
        // para que la contraseña se lea sin competencia del fondo difuminado,
        // pero translúcido de verdad (antes 0xE6 casi no dejaba ver el blur).
        private const val VAULT_DIALOG_SURFACE_ALPHA = 0xD9

        /** Fuente única chips ↔ filtros; el inverso se deriva del mismo mapa. */
        private val CHIP_BY_FILTER: Map<NetworkFilter, Int> = mapOf(
            NetworkFilter.ALL to R.id.chipAll,
            NetworkFilter.AUDITABLE to R.id.chipAuditable,
            NetworkFilter.STRONG_SIGNAL to R.id.chipGoodSignal,
            NetworkFilter.WPS_LOCKED to R.id.chipLocked,
            NetworkFilter.BAND_24 to R.id.chipBand24,
            NetworkFilter.BAND_5 to R.id.chipBand5,
            NetworkFilter.DUAL_BAND to R.id.chipDualBand
        )
        private val FILTER_BY_CHIP: Map<Int, NetworkFilter> =
            CHIP_BY_FILTER.entries.associate { (filter, chip) -> chip to filter }
    }
}
