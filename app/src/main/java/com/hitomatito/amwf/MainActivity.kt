/*
 * AmWF - Android WiFi Monitor Mode Controller
 * Copyright (C) 2026 Hitomatito
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.hitomatito.amwf

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.Log
import android.view.View
import android.widget.ImageView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.hitomatito.amwf.ShellExecutor.logE
import com.hitomatito.amwf.wifi.pixiedust.NativeBinaries
import com.hitomatito.amwf.wifi.pixiedust.PixieDustActivity
import com.hitomatito.amwf.wifi.pixiedust.PixieAttackRestore
import com.hitomatito.amwf.diagnostics.DiagnosticsCollector
import com.hitomatito.amwf.diagnostics.DiagnosticsExporter
import com.hitomatito.amwf.databinding.SheetCompatibilityBinding
import com.hitomatito.amwf.ui.GlassWindowStyler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

/** Decisión pura: sin verificación solo se permite desactivar o reintentar. */
internal fun toggleEnabledForState(isCompatVerified: Boolean, mode: MonitorMode): Boolean =
    isCompatVerified || mode != MonitorMode.MANAGED

/**
 * La auditoría WPS no comparte radio con el modo monitor: necesita el framework
 * WiFi en managed para escanear redes. En monitor (con_mode=4) Android no
 * devuelve resultados y el selector sale vacío (issue #8). El modo monitor es
 * para herramientas externas; la auditoría gestiona la radio por sí sola.
 */
internal fun pixieAuditNeedsNormalMode(mode: MonitorMode): Boolean =
    mode == MonitorMode.MONITOR

internal fun pixieAuditBlockedByRadioOperation(
    compatCheckInProgress: Boolean,
    pendingRestoreInProgress: Boolean,
    retuneInProgress: Boolean,
    sweepInProgress: Boolean
): Boolean = compatCheckInProgress || pendingRestoreInProgress || retuneInProgress || sweepInProgress

/** Fuente única chip ↔ canal del selector de monitor (espejo del patrón de filtros de Pixie). */
internal val CHANNEL_CHIP_IDS: Map<Int, Int> = mapOf(
    1 to R.id.chipChannel1,
    6 to R.id.chipChannel6,
    11 to R.id.chipChannel11,
    36 to R.id.chipChannel36,
    40 to R.id.chipChannel40,
    44 to R.id.chipChannel44,
    48 to R.id.chipChannel48
)

internal fun chipIdForChannel(number: Int?): Int? = number?.let(CHANNEL_CHIP_IDS::get)

internal fun channelForChipId(chipId: Int?): Int? =
    CHANNEL_CHIP_IDS.entries.firstOrNull { it.value == chipId }?.key

class MainActivity : AppCompatActivity() {

    private lateinit var tvStatus: TextView
    private lateinit var tvInfo: TextView
    private lateinit var tvCompatStatus: TextView
    private lateinit var tvCompatTitle: TextView
    private lateinit var tvLastCheck: TextView
    private lateinit var tvModeUpdatedAt: TextView
    private lateinit var rootLayout: ScrollView
    private lateinit var btnToggle: MaterialButton
    private lateinit var btnLanguage: MaterialButton
    private lateinit var btnPixieDust: MaterialButton
    private lateinit var btnOpenCompatibility: MaterialButton
    private lateinit var btnRefreshMode: MaterialButton
    private lateinit var statusIndicator: View
    private var compatibilitySheetBinding: SheetCompatibilityBinding? = null
    private var compatibilitySheetDialog: BottomSheetDialog? = null
    private var compatibilityGlassHandle: AutoCloseable? = null
    private var btnExportDiagnostics: MaterialButton? = null
    private var deviceInfoExpanded = false
    private var modeCheckInProgress = false

    private lateinit var tvChannelHeader: TextView
    private lateinit var chipGroupChannels: ChipGroup
    private lateinit var tvChannelHint: TextView
    private lateinit var tvSweepHeader: TextView
    private lateinit var btnMeasureActivity: MaterialButton
    private lateinit var progressSweep: LinearProgressIndicator
    private lateinit var tvSweepResults: TextView
    
    private val monitorManager by lazy {
        MonitorModeManager { NativeBinaries.iwCommand(applicationContext) }
    }
    private val compatibilityChecker by lazy { DeviceCompatibilityChecker(applicationContext) }
    private val diagnosticsCollector by lazy { DiagnosticsCollector() }
    
    private var currentMode = MonitorMode.UNKNOWN
    // Canal verificado en iw dev info durante el monitor; null = sin sintonizar.
    private var currentTunedChannel: WifiChannel? = null
    // false solo cuando el dispositivo no tiene `iw`: no hay forma de sintonizar.
    private var currentIwAvailable = true
    // Evita que un check() programático de los chips re-dispare el retune.
    private var updatingChannelChips = false
    private var isDeviceCompatible = false
    // True solo después de que el usuario haya ejecutado la comprobación en esta
    // sesión de proceso (o haya resultado cacheado). Sin verificar, la activación
    // de monitor mode está bloqueada; desactivarlo siempre está permitido.
    private var isCompatVerified = false

    companion object {
        private const val TAG = "AmWF"

        private const val TAG_ROW_ICON = "rowIcon"
        private const val TAG_ROW_LABEL = "rowLabel"
        private const val TAG_ROW_VALUE = "rowValue"
        private const val TAG_ROW_STATUS = "rowStatus"
        // La comprobación de compatibilidad NUNCA se ejecuta sola: solo desde el
        // botón "Verificar compatibilidad" (interrumpe el WiFi). El resultado se
        // cachea en statics para que recreate() (cambio de idioma, rotación) no
        // repita el test ni la Activity nueva lo dispare de nuevo.
        @Volatile
        private var cachedCompatResult: CompatibilityResult? = null
        // Fecha del resultado cacheado (0 = desconocida). Se persiste junto al
        // resultado: con la restauración en frío, el dato puede ser de hace
        // horas y la tarjeta debe decir cuándo se tomó.
        @Volatile
        private var cachedCompatCheckedAtMs: Long = 0L
        // True mientras hay una comprobación de compatibilidad en vuelo. Permite
        // que un recreate() durante la comprobación espere ese resultado en lugar
        // de lanzar un segundo test que volvería a cortar la WiFi.
        @Volatile
        private var compatCheckInProgress = false
        // True mientras se aplica una restauración pendiente del check anterior;
        // impide que un toque en "Verificar compatibilidad" interleavingue root
        // commands con la restauración y borre el marcador a mitad.
        @Volatile
        private var pendingRestoreInProgress = false
        // Serializa los retunes de los chips con todo lo demas que toca la radio
        // (toggle, check de compatibilidad, restauracion pendiente): dos taps
        // seguidos intercalarían comandos root en Dispatchers.IO y el radio
        // quedaría en un canal distinto al mostrado. Es static @Volatile como las
        // otras dos banderas para sobrevivir a un recreate() a mitad del retune.
        @Volatile
        private var retuneInProgress = false

        // True mientras corre el barrido de actividad por canal. Como las otras
        // banderas, es static @Volatile para sobrevivir a un recreate() a mitad
        // del barrido: el barrido retunea la radio canal por canal, asi que los
        // mismos botones que bloquea un retune deben quedar bloqueados aqui.
        @Volatile
        private var sweepInProgress = false
    }

    override fun attachBaseContext(newBase: Context) {
        LocaleHelper.init(newBase)
        super.attachBaseContext(LocaleHelper.applyLocale(newBase))
    }

    override fun onResume() {
        super.onResume()
        // El estado puede cambiar mientras otra app usa el modo monitor.
        // Consultamos al volver a primer plano y dejamos el refresco manual
        // disponible, evitando sondeos root continuos.
        if (isCompatVerified && isDeviceCompatible && radioBusyMessageRes() == 0) {
            checkCurrentMode()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_main)

        initViews()
        setupWindowInsets()
        setupListeners()
        updateLanguageButton()

        // La comprobación de compatibilidad es manual: nunca se ejecuta sola al
        // abrir la app (interrumpe el WiFi). Si hay un resultado en caché (p. ej.
        // tras recreate() por cambio de idioma) se reutiliza; si hay un test en
        // vuelo se espera; si no, se muestra el estado "sin verificar".
        val cached = cachedCompatResult
        if (compatCheckInProgress) {
            // Ya hay una comprobación en vuelo (p. ej. recreate() durante el test):
            // no relanzar el test ni tocar el radio; su finally hará la restauración.
            openCompatibilitySheet()
            waitForCompatCheckInProgress()
        } else {
            if (cached != null) {
                Log.d(TAG, "Using cached compatibility result")
                applyCompatResult(cached)
            } else {
                // Apertura en frío: restaurar la última verificación de esta
                // misma instalación para VER los datos sin repetir el test
                // disruptivo. El test sigue siendo exclusivamente manual;
                // tras una actualización de la app el snapshot se descarta
                // (binarios y rutas pudieron cambiar).
                val restored = CompatResultStore.load(applicationContext)
                if (restored != null &&
                    restored.appUpdateTimeMs == CompatResultStore.currentAppUpdateTime(applicationContext)
                ) {
                    Log.d(TAG, "Restoring persisted compatibility result")
                    cachedCompatResult = restored.result
                    cachedCompatCheckedAtMs = restored.checkedAtMs
                    applyCompatResult(restored.result)
                } else {
                    showCompatNotVerified()
                }
            }
            // Si una verificación anterior murió a mitad (la escritura de
            // con_mode puede llevarse por delante la app), aplicar la restauración
            // pendiente también cuando hay un resultado en caché: el finally pudo
            // fallar al encender el WiFi y el marcador seguir vivo.
            applyPendingCompatRestore()
            // Lo mismo para una auditoría Pixie Dust interrumpida: su cleanup
            // nunca corrió y el marcador debe encender el radio de nuevo.
            applyPendingPixieRestore()
        }
        // Recreate a mitad del barrido: el ciclo sigue corriendo en el hilo IO
        // de la instancia anterior (NonCancellable), pero sus publicaciones a
        // UI mueren en la guardia de isDestroyed. Esta instancia espera a que
        // la bandera global caiga, renderiza el estado final y re-aplica las
        // restauraciones pendientes que su onCreate saltó (radio ocupado).
        if (sweepInProgress) {
            // Sin progreso del barrido viejo: etiqueta y disabled coherentes.
            btnMeasureActivity.text = getString(R.string.sweep_measuring)
            lifecycleScope.launch {
                while (sweepInProgress) delay(500)
                renderChannelSelector()
                applyPendingCompatRestore()
                applyPendingPixieRestore()
            }
        }
    }

    private fun applyPendingCompatRestore() {
        // El barrido en curso (recreate a mitad) retunea la radio: la
        // restauracion se reintentara cuando termine, el marcador persiste.
        if (pendingRestoreInProgress || compatCheckInProgress || sweepInProgress) return
        pendingRestoreInProgress = true
        btnOpenCompatibility.isEnabled = false
        lifecycleScope.launch {
            try {
                val restored = withContext(Dispatchers.IO) {
                    if (compatCheckInProgress) return@withContext false
                    PendingCompatRestore.restoreIfPending(applicationContext)
                }
                if (restored) {
                    Toast.makeText(
                        this@MainActivity,
                        getString(R.string.compat_restore_toast),
                        Toast.LENGTH_LONG
                    ).show()
                } else {
                    val restoreStillPending = withContext(Dispatchers.IO) {
                        PendingCompatRestore.isPending(applicationContext)
                    }
                    if (restoreStillPending) {
                        Toast.makeText(
                            this@MainActivity,
                            getString(R.string.compat_restore_failed),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
                if (!compatCheckInProgress) checkCurrentMode()
            } finally {
                pendingRestoreInProgress = false
                btnOpenCompatibility.isEnabled = !compatCheckInProgress
            }
        }
    }

    /**
     * Enciende el WiFi si una auditoría Pixie Dust murió con el radio apagado
     * (marcador persistente de `PixieAttackRestore`). Es independiente del
     * marcador de compatibilidad, pero igual que él no se toca el radio
     * mientras un check esté en vuelo.
     */
    private fun applyPendingPixieRestore() {
        // Las dos restauraciones cambian el mismo radio. Esperar a que termine
        // la compatibilidad y usar su mismo guard evita comandos root concurrentes.
        if (compatCheckInProgress || sweepInProgress) return
        lifecycleScope.launch {
            while (pendingRestoreInProgress && !compatCheckInProgress && !sweepInProgress) {
                delay(50)
            }
            if (compatCheckInProgress || sweepInProgress) return@launch
            pendingRestoreInProgress = true
            btnOpenCompatibility.isEnabled = false
            try {
                val restored = withContext(Dispatchers.IO) {
                    if (compatCheckInProgress) return@withContext false
                    PixieAttackRestore.restoreIfPending(applicationContext)
                }
                if (restored) {
                    Toast.makeText(
                        this@MainActivity,
                        getString(R.string.pixie_restore_toast),
                        Toast.LENGTH_LONG
                    ).show()
                } else {
                    val restoreStillPending = withContext(Dispatchers.IO) {
                        PixieAttackRestore.isPending(applicationContext)
                    }
                    if (restoreStillPending) {
                        Toast.makeText(
                            this@MainActivity,
                            getString(R.string.pixie_restore_failed),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            } finally {
                pendingRestoreInProgress = false
                btnOpenCompatibility.isEnabled = !compatCheckInProgress
            }
        }
    }

    private fun initViews() {
        tvStatus = findViewById(R.id.tvStatus)
        tvInfo = findViewById(R.id.tvInfo)
        tvCompatStatus = findViewById(R.id.tvCompatStatus)
        tvCompatTitle = findViewById(R.id.tvCompatTitle)
        tvLastCheck = findViewById(R.id.tvLastCheck)
        tvModeUpdatedAt = findViewById(R.id.tvModeUpdatedAt)
        rootLayout = findViewById(R.id.rootLayout)
        btnToggle = findViewById(R.id.btnToggle)
        btnLanguage = findViewById(R.id.btnLanguage)
        btnPixieDust = findViewById(R.id.btnPixieDust)
        btnOpenCompatibility = findViewById(R.id.btnOpenCompatibility)
        btnRefreshMode = findViewById(R.id.btnRefreshMode)
        statusIndicator = findViewById(R.id.statusIndicator)
        tvChannelHeader = findViewById(R.id.tvChannelHeader)
        chipGroupChannels = findViewById(R.id.chipGroupChannels)
        tvChannelHint = findViewById(R.id.tvChannelHint)
        tvSweepHeader = findViewById(R.id.tvSweepHeader)
        btnMeasureActivity = findViewById(R.id.btnMeasureActivity)
        progressSweep = findViewById(R.id.progressSweep)
        tvSweepResults = findViewById(R.id.tvSweepResults)
        setupChannelChips()
        setupActivitySweep()
    }

    private fun setupChannelChips() {
        // El numero es local-neutro; los 5 GHz se marcan para no confundirlos.
        for (channel in MonitorChannelPolicy.SELECTABLE) {
            val chipId = chipIdForChannel(channel.number) ?: continue
            findViewById<Chip>(chipId).text =
                if (channel.is5GHz) "${channel.number}\u00B75G" else channel.number.toString()
        }
        chipGroupChannels.setOnCheckedStateChangeListener { _, checkedIds ->
            if (updatingChannelChips) return@setOnCheckedStateChangeListener
            // Igual que btnToggle/btnVerify: ningun comando root interleavea con
            // el check de compatibilidad, el barrido de actividad o una
            // restauracion pendiente (todos rotan canales sobre esta interfaz).
            if (compatCheckInProgress || pendingRestoreInProgress || retuneInProgress || sweepInProgress) {
                renderChannelSelector()
                return@setOnCheckedStateChangeListener
            }
            val number = channelForChipId(checkedIds.firstOrNull()) ?: return@setOnCheckedStateChangeListener
            val target = MonitorChannelPolicy.findChannel(number) ?: return@setOnCheckedStateChangeListener
            if (target.number == currentTunedChannel?.number) return@setOnCheckedStateChangeListener
            applyMonitorChannel(target)
        }
    }

    private fun applyMonitorChannel(target: WifiChannel) {
        lifecycleScope.launch {
            // La bandera se levanta DENTRO del cuerpo: si el scope se cancela
            // entre el click y el primer despacho (destroy/recreate rapidos),
            // el bloque nunca corre y una bandera statica puesta desde el
            // listener quedaría trabada hasta matar el proceso. Dos clicks en
            // el mismo iterador del loop principal no existen (cada tap es su
            // propio evento), así que el listener sigue serializando.
            retuneInProgress = true
            try {
                val outcome = withContext(Dispatchers.IO) {
                    monitorManager.retuneMonitor(target).also {
                        if (it.tunedChannel != null) {
                            MonitorChannelStore.save(applicationContext, target)
                        }
                    }
                }
                if (outcome.tunedChannel != null) {
                    Toast.makeText(
                        this@MainActivity,
                        resources.getQuantityString(
                            R.plurals.channel_applied,
                            target.number,
                            target.number
                        ),
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    Toast.makeText(
                        this@MainActivity,
                        getString(R.string.channel_apply_failed, target.number),
                        Toast.LENGTH_SHORT
                    ).show()
                }
                currentTunedChannel = outcome.tunedChannel
                currentIwAvailable = outcome.iwAvailable
            } finally {
                retuneInProgress = false
                renderChannelSelector()
            }
        }
    }

    private fun renderChannelSelector() {
        val visible = MonitorChannelPolicy.selectorVisible(currentMode)
        tvChannelHeader.visibility = if (visible) View.VISIBLE else View.GONE
        chipGroupChannels.visibility = if (visible) View.VISIBLE else View.GONE
        // El hint avisa solo cuando el dispositivo no puede sintonizar en
        // absoluto (sin `iw`); con `iw` el exit code ya se notifico por toast.
        tvChannelHint.visibility =
            if (visible && !currentIwAvailable) View.VISIBLE else View.GONE
        renderSweepSection(visible)
        if (!visible) return
        updatingChannelChips = true
        val checkedChipId = chipIdForChannel(
            currentTunedChannel?.number ?: MonitorChannelStore.load(applicationContext).number
        )
        if (checkedChipId != null) {
            chipGroupChannels.check(checkedChipId)
        }
        updatingChannelChips = false
    }

    private fun renderSweepSection(visible: Boolean) {
        // El panel vive con el selector de canal: solo en modo MONITOR.
        tvSweepHeader.visibility = if (visible) View.VISIBLE else View.GONE
        btnMeasureActivity.visibility = if (visible) View.VISIBLE else View.GONE
        btnMeasureActivity.isEnabled = visible && !sweepInProgress && currentIwAvailable
        // Durante el barrido el texto lo lleva postSweepProgress (canal en
        // curso); solo se restablece la etiqueta al terminar o al renderizar
        // sin barrido activo.
        if (!sweepInProgress) {
            btnMeasureActivity.text = getString(R.string.sweep_measure)
        }
        progressSweep.visibility = if (visible && sweepInProgress) View.VISIBLE else View.GONE
        tvSweepResults.visibility =
            if (visible && tvSweepResults.text.isNotEmpty()) View.VISIBLE else View.GONE
    }

    private fun setupActivitySweep() {
        btnMeasureActivity.setOnClickListener {
            // Mismos supuestos que los otros botones de radio: el barrido
            // sintoniza canal por canal, asi que no se interleava con nada
            // que tambien mueva la radio. El estado MONITOR ya limita la
            // visibilidad, pero se revalida por si llego un click tardio;
            // el bloqueo por otra operacion de radio avisa con toast.
            when {
                radioBusyMessageRes() != 0 -> showRadioBusyToast()
                currentMode != MonitorMode.MONITOR -> Unit
                else -> runActivitySweep()
            }
        }
    }

    private fun showRadioBusyToast() {
        Log.d(TAG, "Boton bloqueado: operacion de radio en curso (toast al usuario)")
        Toast.makeText(this, getString(R.string.radio_busy), Toast.LENGTH_SHORT).show()
    }

    private fun runActivitySweep() {
        lifecycleScope.launch {
            // La bandera se levanta DENTRO del cuerpo (mismo motivo que
            // retuneInProgress: recreate() entre el click y el primer despacho
            // no debe trabarla) y, al ser static, un recreate a mitad del
            // barrido hereda el bloqueo hasta que el finally la baja.
            sweepInProgress = true
            try {
                // NonCancellable + IO: NonCancellable SOLO desactiva la
                // cancelacion, no cambia de hilo — sin el dispatcher, todo el
                // barrido (root + sleeps de ~20 s) corria en Main y congelaba
                // la UI (visto con MIUIScout en el 11T Pro). El IO ejecuta el
                // bloque bloqueante; la UI se publica via runOnUiThread.
                withContext(NonCancellable + Dispatchers.IO) { executeActivitySweep() }
            } finally {
                sweepInProgress = false
                runOnUiThread {
                    if (isDestroyed || isFinishing) return@runOnUiThread
                    renderChannelSelector()
                    revealToggleAfterSweep()
                }
            }
        }
    }

    // El selector de canales y los resultados viven en el area desplazable;
    // al terminar el barrido mostramos esos datos mientras las acciones de
    // modo y WPS permanecen fijadas en el pie.
    private fun revealToggleAfterSweep() {
        fun revealPass() {
            if (isDestroyed || isFinishing) return
            rootLayout.fullScroll(View.FOCUS_DOWN)
        }
        rootLayout.post { revealPass() }
        rootLayout.postDelayed({ revealPass() }, 400)
    }

    private fun executeActivitySweep() {
        val useTcpdump = monitorManager.sweepTcpdumpAvailable()
        val plan = MonitorSweepPolicy.sweepPlan()
        val samples = mutableListOf<MonitorSweepPolicy.Sample>()
        // Lineas con su peso visual: la clasificacion es politica pura
        // (MonitorSweepPolicy.lineWeight); el color se resuelve solo en UI.
        val lines = mutableListOf<Pair<String, Int>>()
        plan.forEachIndexed { index, channel ->
            postSweepProgress(
                getString(
                    R.string.sweep_progress, index + 1, plan.size,
                    MonitorSweepPolicy.estimatedSeconds(useTcpdump, plan.size - index)
                ),
                (index * 100) / plan.size
            )
            val measurement = monitorManager.sweepChannel(channel, useTcpdump)
            samples += MonitorSweepPolicy.Sample(
                channel = channel,
                tuned = measurement.tuned,
                frames = measurement.frames,
                rxDelta = measurement.rxDelta
            )
            lines += getString(R.string.sweep_channel_line, channel.number, describeSweepSample(samples.last())) to
                MonitorSweepPolicy.lineWeight(samples.last())
            postSweepProgress(
                getString(
                    R.string.sweep_progress, index + 1, plan.size,
                    MonitorSweepPolicy.estimatedSeconds(useTcpdump, plan.size - index - 1)
                ),
                ((index + 1) * 100) / plan.size
            )
            postSweepResults(lines)
        }
        // Restaurar el canal persistido: los chips reflejan el ultimo canal
        // que AmWF aplico y el barrido acaba en el ultimo canal del plan. Sin
        // toast (el retune silencioso ya es suficientemente visible en chips).
        val persisted = MonitorChannelStore.load(applicationContext)
        val restore = monitorManager.retuneMonitor(persisted)
        val busiest = MonitorSweepPolicy.busiest(samples)
        if (busiest != null) {
            lines += getString(R.string.sweep_busiest, busiest.channel.number) to
                MonitorSweepPolicy.WEIGHT_HIGHLIGHT
        }
        runOnUiThread {
            if (isDestroyed || isFinishing) return@runOnUiThread
            currentTunedChannel = restore.tunedChannel
            currentIwAvailable = restore.iwAvailable
            tvSweepResults.text = sweepSpannable(lines)
            renderChannelSelector()
        }
    }

    /** Progreso y resultados del barrido: publica en UI si sigue viva. */
    private fun postSweepProgress(text: String, percent: Int) {
        runOnUiThread {
            if (isDestroyed || isFinishing) return@runOnUiThread
            progressSweep.progress = percent
            btnMeasureActivity.text = text
        }
    }

    private fun postSweepResults(styled: List<Pair<String, Int>>) {
        runOnUiThread {
            if (isDestroyed || isFinishing) return@runOnUiThread
            tvSweepResults.text = sweepSpannable(styled)
            renderSweepSection(MonitorChannelPolicy.selectorVisible(currentMode))
        }
    }

    /**
     * Jerarquia visual del bloque de resultados (misma fuente mono para todos):
     * el canal con mas trafico en teal negrita (el heroe del panel), sintonia
     * rechazada en ambar (aviso), silencio/sin datos apagados, trafico normal
     * sin tratar.
     */
    private fun sweepSpannable(styled: List<Pair<String, Int>>): CharSequence {
        val builder = SpannableStringBuilder()
        styled.forEachIndexed { index, (text, weight) ->
            val start = builder.length
            builder.append(text)
            if (index < styled.lastIndex) builder.append('\n')
            val colorRes = when (weight) {
                MonitorSweepPolicy.WEIGHT_HIGHLIGHT -> R.color.monitor_active
                MonitorSweepPolicy.WEIGHT_UNTUNED -> R.color.warning
                MonitorSweepPolicy.WEIGHT_MUTED -> R.color.md_theme_onSurfaceVariant
                else -> return@forEachIndexed
            }
            builder.setSpan(
                ForegroundColorSpan(getColor(colorRes)),
                start, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            if (weight == MonitorSweepPolicy.WEIGHT_HIGHLIGHT) {
                builder.setSpan(
                    StyleSpan(Typeface.BOLD),
                    start, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
        }
        return builder
    }

    private fun describeSweepSample(sample: MonitorSweepPolicy.Sample): String =
        when (val level = MonitorSweepPolicy.activityLevel(sample)) {
            null -> if (sample.tuned) getString(R.string.sweep_level_nodata)
            else getString(R.string.sweep_level_untuned)
            0 -> getString(R.string.sweep_level_silent)
            else -> sample.frames?.let {
                resources.getQuantityString(R.plurals.sweep_frames, it, it)
            }
                ?: getString(R.string.sweep_level_traffic)
        }

    private fun setupWindowInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(findViewById<View>(R.id.mainRoot)) { view, windowInsets ->
            val insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.updatePadding(
                left = insets.left,
                top = insets.top,
                right = insets.right,
                bottom = insets.bottom
            )
            WindowInsetsCompat.CONSUMED
        }
    }

    // Razon de bloqueo de radio para el feedback de los botones: 0 = libre.
    // Un guard silencioso (return sin nada) deja el control pintado como
    // activo pero muerto: el usuario toca, no pasa nada y no sabe por que.
    private fun radioBusyMessageRes(): Int = when {
        compatCheckInProgress || pendingRestoreInProgress ||
            retuneInProgress || sweepInProgress || modeCheckInProgress -> R.string.radio_busy
        else -> 0
    }

    private fun setupListeners() {
        btnRefreshMode.setOnClickListener {
            if (radioBusyMessageRes() == 0) checkCurrentMode() else showRadioBusyToast()
        }

        btnLanguage.setOnClickListener {
            val newLang = LocaleHelper.toggleLanguage(this)
            recreate()
        }

        btnOpenCompatibility.setOnClickListener {
            if (radioBusyMessageRes() != 0) {
                showRadioBusyToast()
                return@setOnClickListener
            }
            openCompatibilitySheet()
            if (!isCompatVerified && !compatCheckInProgress) {
                requestCompatibilityCheck()
            }
        }

        btnToggle.setOnClickListener {
            // Ningun comando root interleavea con un retune en curso, con el
            // check de compatibilidad, con el barrido de actividad o con una
            // restauracion pendiente (todos mueven la misma radio en IO).
            // Es el camino de RECUPERACION del radio: el bloqueo nunca es
            // silencioso (toast con la razon).
            if (radioBusyMessageRes() != 0) {
                showRadioBusyToast()
                return@setOnClickListener
            }
            when (currentMode) {
                MonitorMode.MANAGED -> enableMonitorMode()
                MonitorMode.MONITOR -> disableMonitorMode()
                MonitorMode.UNKNOWN -> checkCurrentMode()
            }
        }

        btnPixieDust.setOnClickListener {
            if (pixieAuditBlockedByRadioOperation(
                    compatCheckInProgress,
                    pendingRestoreInProgress,
                    retuneInProgress,
                    sweepInProgress
                )
            ) {
                showRadioBusyToast()
                return@setOnClickListener
            }
            // Monitor y auditoría WPS son funcionalidades separadas: en monitor
            // el framework no puede escanear y el picker sale vacío (issue #8).
            // El botón sigue habilitado; el toque explica qué hacer.
            if (pixieAuditNeedsNormalMode(currentMode)) {
                Toast.makeText(
                    this,
                    getString(R.string.pixie_needs_normal_mode),
                    Toast.LENGTH_LONG
                ).show()
                return@setOnClickListener
            }
            // El botón debe abrir la auditoría con un solo toque. Solo se
            // bloquea si la comprobación ya confirmó que faltan binarios;
            // mientras está en curso (o si falló), se abre la pantalla y ella
            // muestra el error concreto al abrirse.
            val missing = cachedCompatResult?.deviceInfo?.pixieDustBinaries?.missing
            if (missing.isNullOrEmpty()) {
                startActivity(Intent(this, PixieDustActivity::class.java))
            } else {
                // El mensaje lo centraliza NativeBinaries para incluir también
                // la explicación de armeabi-v7a cuando aplica.
                NativeBinaries.missingBinariesSummary(this, missing)?.let { detail ->
                    Toast.makeText(this, detail, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun openCompatibilitySheet() {
        if (compatibilitySheetDialog?.isShowing == true) return

        val sheet = SheetCompatibilityBinding.inflate(layoutInflater)
        compatibilitySheetBinding = sheet
        btnExportDiagnostics = sheet.btnExportDiagnostics

        sheet.btnCloseCompatibility.setOnClickListener {
            compatibilitySheetDialog?.dismiss()
        }
        sheet.btnVerifyCompatibility.setOnClickListener {
            requestCompatibilityCheck()
        }
        sheet.btnToggleDeviceInfo.setOnClickListener {
            deviceInfoExpanded = !deviceInfoExpanded
            sheet.layoutDeviceInfo.visibility = if (deviceInfoExpanded) View.VISIBLE else View.GONE
            sheet.btnToggleDeviceInfo.setText(
                if (deviceInfoExpanded) R.string.device_details_hide
                else R.string.device_details_show
            )
        }
        sheet.btnExportDiagnostics.setOnClickListener { exportDiagnostics() }

        val dialog = BottomSheetDialog(this)
        dialog.setContentView(sheet.root)
        dialog.setCancelable(!compatCheckInProgress)
        dialog.setCanceledOnTouchOutside(!compatCheckInProgress)
        dialog.setOnDismissListener {
            compatibilityGlassHandle?.close()
            compatibilityGlassHandle = null
            if (compatibilitySheetDialog === dialog) {
                compatibilitySheetDialog = null
                compatibilitySheetBinding = null
                btnExportDiagnostics = null
            }
        }
        dialog.setOnShowListener {
            dialog.behavior.apply {
                maxHeight = (resources.displayMetrics.heightPixels * 0.92f).toInt()
                skipCollapsed = true
                state = BottomSheetBehavior.STATE_EXPANDED
            }
            compatibilityGlassHandle = GlassWindowStyler.styleBottomSheet(
                context = this,
                windowManager = windowManager,
                dialog = dialog,
                content = sheet.sheetCompatRoot
            )
        }
        compatibilitySheetDialog = dialog

        when {
            compatCheckInProgress -> {
                tvCompatTitle.text = getString(R.string.device_compatibility)
                tvCompatStatus.text = getString(R.string.checking_compatibility)
                setCompatTitleIcon(tvCompatTitle, R.drawable.ic_info, R.color.md_theme_onSurfaceVariant)
                sheet.tvSheetCompatTitle.text = getString(R.string.device_compatibility)
                sheet.tvSheetCompatStatus.text = getString(R.string.checking_compatibility)
                setCompatTitleIcon(
                    sheet.tvSheetCompatTitle,
                    R.drawable.ic_info,
                    R.color.md_theme_onSurfaceVariant
                )
                setVerifyButtonRunning(true)
            }
            cachedCompatResult != null -> {
                updateCompatibilityUI(cachedCompatResult!!)
                updateLastCheckTime()
                setVerifyButtonRunning(false)
            }
            else -> {
                showCompatNotVerified()
                setVerifyButtonRunning(false)
            }
        }
        dialog.show()
    }

    private fun updateLanguageButton() {
        val currentLang = LocaleHelper.getCurrentLocale(this)
        // El boton muestra el idioma DESTINO (la accion al tocar), no el
        // actual: un "ES" que al cambiar de idioma pasa a ingles describia
        // un estado, no la accion que ejecuta.
        btnLanguage.text = if (currentLang == LocaleHelper.SPANISH) "EN" else "ES"
        btnLanguage.contentDescription = getString(
            if (currentLang == LocaleHelper.SPANISH) {
                R.string.language_switch_to_english
            } else {
                R.string.language_switch_to_spanish
            }
        )
    }

    // Genera el informe de diagnostico (datos pasivos + buffer de logs) y lo
    // comparte para que el usuario pueda adjuntarlo en un reporte.
    private fun exportDiagnostics() {
        val exportButton = btnExportDiagnostics ?: return
        exportButton.isEnabled = false
        val previousText = exportButton.text
        exportButton.text = getString(R.string.diagnostics_exporting)

        lifecycleScope.launch {
            try {
                val uri = withContext(Dispatchers.IO) {
                    val report = diagnosticsCollector.collect(this@MainActivity, cachedCompatResult)
                    DiagnosticsExporter.write(
                        this@MainActivity,
                        report,
                        diagnosticsCollector.ssidSecrets
                    )
                }
                DiagnosticsExporter.share(
                    this@MainActivity,
                    uri,
                    getString(R.string.diagnostics_subject)
                )
            } catch (e: Exception) {
                Log.e(TAG, "Failed to export diagnostics: ${e.message}", e)
                Toast.makeText(
                    this@MainActivity,
                    getString(R.string.diagnostics_error),
                    Toast.LENGTH_LONG
                ).show()
            } finally {
                if (exportButton.isAttachedToWindow) {
                    exportButton.isEnabled = true
                    exportButton.text = previousText
                }
            }
        }
    }

    private fun requestCompatibilityCheck() {
        when {
            radioBusyMessageRes() != 0 -> showRadioBusyToast()
            currentMode == MonitorMode.MONITOR -> Toast.makeText(
                this,
                getString(R.string.verify_needs_normal),
                Toast.LENGTH_LONG
            ).show()
            else -> checkDeviceCompatibility()
        }
    }

    private fun checkDeviceCompatibility() {
        if (compatibilitySheetDialog?.isShowing != true) openCompatibilitySheet()
        // El control principal debe indicar que el resultado se está consultando.
        setToggleEnabled(false)
        setVerifyButtonRunning(true)
        tvCompatTitle.text = getString(R.string.device_compatibility)
        tvCompatStatus.text = getString(R.string.checking_compatibility)
        tvCompatStatus.setTextColor(getColor(R.color.md_theme_onSurfaceVariant))
        compatibilitySheetBinding?.let { sheet ->
            sheet.tvSheetCompatTitle.text = getString(R.string.device_compatibility)
            sheet.tvSheetCompatStatus.text = getString(R.string.checking_compatibility)
            sheet.tvSheetCompatStatus.setTextColor(getColor(R.color.md_theme_onSurfaceVariant))
            sheet.btnToggleDeviceInfo.visibility = View.GONE
            sheet.layoutDeviceInfo.visibility = View.GONE
            setCompatTitleIcon(
                sheet.tvSheetCompatTitle,
                R.drawable.ic_info,
                R.color.md_theme_onSurfaceVariant
            )
        }

        compatCheckInProgress = true
        lifecycleScope.launch {
            var shouldCheckModeAfterVerification = false
            try {
                val result = withContext(Dispatchers.IO) {
                    // Cachear desde el hilo IO: si llega un recreate() durante la
                    // comprobación, la nueva Activity podrá reutilizar el resultado.
                    compatibilityChecker.checkCompatibility { percent, phase ->
                        runOnUiThread { updateCompatProgress(percent, phase) }
                    }.also { result ->
                        cachedCompatResult = result
                        cachedCompatCheckedAtMs = System.currentTimeMillis()
                        // Persistir también: la muerte del proceso no debe
                        // exigir repetir el test disruptivo solo para volver a
                        // VER los datos. commit=true, mismo patrón que los
                        // marcadores de restauración.
                        CompatResultStore.save(
                            applicationContext,
                            CompatResultStore.Snapshot(
                                result = result,
                                checkedAtMs = cachedCompatCheckedAtMs,
                                appUpdateTimeMs = CompatResultStore.currentAppUpdateTime(applicationContext)
                            )
                        )
                    }
                }
                applyCompatResult(result)
                shouldCheckModeAfterVerification = result.isCompatible
            } catch (e: CancellationException) {
                // Un recreate() cancela esta coroutine. El bloque IO pudo escribir
                // ya el resultado en la caché; borrarla aquí lo perdería y la
                // nueva Activity repetiría el check (que corta el WiFi).
                throw e
            } catch (e: Exception) {
                // Un fallo inesperado no debe tumbar la app: el radio ya se
                // restauró en el finally de checkCompatibility(); aquí solo
                // se refleja el error en la tarjeta. Se invalida también el
                // resultado cacheado: un éxito anterior no puede sobrevivir a
                // una verificación fallida (dejaría el modo monitor abierto).
                logE(TAG, "Unexpected error during compatibility check", e)
                cachedCompatResult = null
                cachedCompatCheckedAtMs = 0L
                // El snapshot persistido tampoco puede sobrevivir a una
                // verificación fallida: un éxito de la instalación anterior
                // no puede desbloquear el modo monitor tras el fallo.
                CompatResultStore.clear(applicationContext)
                isCompatVerified = false
                isDeviceCompatible = false
                showCompatNotVerified()
                tvCompatStatus.text = getString(R.string.compat_check_unexpected_error)
                compatibilitySheetBinding?.tvSheetCompatStatus?.text =
                    getString(R.string.compat_check_unexpected_error)
                showCompatError(getString(R.string.compat_check_unexpected_error))
            } finally {
                compatCheckInProgress = false
                setVerifyButtonRunning(false)
                // applyCompatResult() también sirve para resultados en caché,
                // pero durante este flujo el guard compatCheckInProgress impide
                // consultar el modo. Reintentamos ahora, cuando el guard ya cayó.
                if (shouldCheckModeAfterVerification && !isDestroyed && !isFinishing) {
                    checkCurrentMode()
                }
            }
        }
    }

    // Refleja en la UI un hito real del check (llega desde Dispatchers.IO a través
    // de runOnUiThread). Los porcentajes son los hitos del flujo en el checker,
    // no una animación simulada.
    private fun updateCompatProgress(percent: Int, phase: String) {
        val sheet = compatibilitySheetBinding ?: return
        sheet.progressCompatibility.visibility = View.VISIBLE
        sheet.progressCompatibility.isIndeterminate = false
        sheet.progressCompatibility.setProgressCompat(percent, true)
        sheet.tvSheetCompatStatus.text = getString(R.string.progress_phase_percent, phase, percent)
        sheet.btnVerifyCompatibility.text = getString(
            R.string.checking_compatibility_progress,
            getString(R.string.checking_compatibility),
            percent
        )
    }

    // Espera a que termine una comprobación que ya está en vuelo (lanzada desde otra
    // instancia de la Activity) y aplica su resultado. Evita relanzar el test, que
    // volvería a cortar la WiFi.
    private fun waitForCompatCheckInProgress() {
        setToggleEnabled(false)
        setVerifyButtonRunning(true)
        tvCompatTitle.text = getString(R.string.device_compatibility)
        tvCompatStatus.text = getString(R.string.checking_compatibility)
        compatibilitySheetBinding?.tvSheetCompatStatus?.text =
            getString(R.string.checking_compatibility)

        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                while (compatCheckInProgress) {
                    delay(100)
                }
                cachedCompatResult
            }

            if (result != null) {
                applyCompatResult(result)
            } else {
                // La comprobación en vuelo terminó sin resultado (p. ej. cancelada):
                // reintentar.
                checkDeviceCompatibility()
            }
        }
    }

    private fun setCompatTitleIcon(target: TextView, iconRes: Int, tintColorRes: Int) {
        val sizePx = (28 * resources.displayMetrics.density).toInt()
        val drawable = ContextCompat.getDrawable(this, iconRes)?.mutate()
        drawable?.setBounds(0, 0, sizePx, sizePx)
        drawable?.setTint(getColor(tintColorRes))
        target.setCompoundDrawablesRelative(drawable, null, null, null)
    }

    // Presentación compartida de un fallo de compatibilidad: icono, color,
    // bloqueo del toggle y aviso al usuario.
    private fun showCompatError(message: String) {
        setCompatTitleIcon(tvCompatTitle, R.drawable.ic_close_circle, R.color.check_failed)
        tvCompatStatus.setTextColor(getColor(R.color.check_failed))
        compatibilitySheetBinding?.let { sheet ->
            setCompatTitleIcon(sheet.tvSheetCompatTitle, R.drawable.ic_close_circle, R.color.check_failed)
            sheet.tvSheetCompatStatus.setTextColor(getColor(R.color.check_failed))
        }
        setToggleEnabled(false)
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    // Estado inicial cuando el usuario aún no ha solicitado la comprobación: la
    // tarjeta muestra "sin verificar" y el resultado detallado queda oculto.
    private fun showCompatNotVerified() {
        isCompatVerified = false
        tvLastCheck.visibility = View.GONE
        setCompatTitleIcon(tvCompatTitle, R.drawable.ic_info, R.color.md_theme_onSurfaceVariant)
        tvCompatTitle.text = getString(R.string.device_compatibility)
        tvCompatStatus.text = getString(R.string.compat_not_verified_short)
        tvCompatStatus.setTextColor(getColor(R.color.md_theme_onSurfaceVariant))
        btnOpenCompatibility.text = getString(R.string.compat_open_check)
        compatibilitySheetBinding?.let { sheet ->
            setCompatTitleIcon(sheet.tvSheetCompatTitle, R.drawable.ic_info, R.color.md_theme_onSurfaceVariant)
            sheet.tvSheetCompatTitle.text = getString(R.string.device_compatibility)
            sheet.tvSheetCompatStatus.text = getString(R.string.compat_not_verified)
            sheet.tvSheetCompatStatus.setTextColor(getColor(R.color.md_theme_onSurfaceVariant))
            sheet.tvSheetLastCheck.visibility = View.GONE
            sheet.btnToggleDeviceInfo.visibility = View.GONE
            sheet.layoutDeviceInfo.visibility = View.GONE
        }
        tvStatus.text = getString(R.string.mode_not_checked)
        tvInfo.text = getString(R.string.mode_check_requires_compat)
        tvModeUpdatedAt.visibility = View.GONE
        btnRefreshMode.isEnabled = false
        setVerifyButtonRunning(false)
    }

    /**
     * Fecha del dato que se está mostrando. Con persistencia, el resultado
     * puede venir de un check de hace horas: el usuario debe saber qué está
     * mirando antes de fiarse del estado (y de si merece repetir el test).
     */
    private fun updateLastCheckTime() {
        if (cachedCompatCheckedAtMs <= 0L) {
            tvLastCheck.visibility = View.GONE
            compatibilitySheetBinding?.tvSheetLastCheck?.visibility = View.GONE
            return
        }
        val label = getString(
            R.string.compat_last_check,
            DateFormat.getDateTimeInstance(
                DateFormat.MEDIUM,
                DateFormat.SHORT,
                resources.configuration.locales[0]
            ).format(Date(cachedCompatCheckedAtMs))
        )
        tvLastCheck.visibility = View.VISIBLE
        tvLastCheck.text = label
        compatibilitySheetBinding?.tvSheetLastCheck?.apply {
            visibility = View.VISIBLE
            text = label
        }
    }

    // Estado del botón "Verificar compatibilidad": mientras hay un test en vuelo el
    // botón se atenúa, y la barra de progreso se muestra indeterminada hasta que
    // llega el primer hito real (updateCompatProgress la pasa a determinada).
    private fun setVerifyButtonRunning(running: Boolean) {
        btnOpenCompatibility.isEnabled = !running && !pendingRestoreInProgress
        btnOpenCompatibility.alpha = if (running) 0.6f else 1f
        btnOpenCompatibility.text = getString(
            when {
                running -> R.string.checking_compatibility
                isCompatVerified -> R.string.compat_open_details
                else -> R.string.compat_open_check
            }
        )
        compatibilitySheetBinding?.let { sheet ->
            sheet.btnVerifyCompatibility.isEnabled = !running && radioBusyMessageRes() == 0
            sheet.btnCloseCompatibility.visibility = if (running) View.GONE else View.VISIBLE
            sheet.progressCompatibility.isIndeterminate = running
            sheet.progressCompatibility.visibility = if (running) View.VISIBLE else View.GONE
            if (!running) sheet.progressCompatibility.setProgressCompat(0, false)
            sheet.btnVerifyCompatibility.text = getString(
                if (running) R.string.checking_compatibility else R.string.verify_compatibility
            )
        }
        compatibilitySheetDialog?.let { dialog ->
            dialog.setCancelable(!running)
            dialog.setCanceledOnTouchOutside(!running)
        }
    }

    private fun applyCompatResult(result: CompatibilityResult) {
        isCompatVerified = true
        isDeviceCompatible = result.isCompatible
        setVerifyButtonRunning(false)
        updateCompatibilityUI(result)
        updateLastCheckTime()

        if (isDeviceCompatible) {
            checkCurrentMode()
        } else {
            tvModeUpdatedAt.visibility = View.GONE
            btnRefreshMode.isEnabled = false
            tvStatus.text = getString(R.string.device_incompatible)
            btnToggle.text = getString(R.string.not_compatible)
            btnToggle.backgroundTintList = ColorStateList.valueOf(getColor(R.color.unknown))

            val reason = result.issues.find { it.severity == Severity.CRITICAL }
                ?.let { it.suggestion.ifBlank { it.message } }
                ?: getString(R.string.not_compatible)
            tvInfo.text = reason
            showCompatError(reason)
        }
    }

    private fun updateCompatibilityUI(result: CompatibilityResult) {
        val titleRes = if (result.isCompatible) R.string.device_compatible else R.string.device_incompatible
        val statusRes = if (result.isCompatible) R.string.ready_to_use else R.string.not_compatible
        val iconRes = if (result.isCompatible) R.drawable.ic_check_circle else R.drawable.ic_close_circle
        val tintRes = if (result.isCompatible) R.color.monitor_active else R.color.check_failed

        setCompatTitleIcon(tvCompatTitle, iconRes, tintRes)
        tvCompatTitle.text = getString(titleRes)
        tvCompatStatus.text = getString(statusRes)
        tvCompatStatus.setTextColor(getColor(tintRes))
        btnOpenCompatibility.text = getString(R.string.compat_open_details)

        val pdb = result.deviceInfo.pixieDustBinaries
        val sheet = compatibilitySheetBinding
        if (sheet != null) {
            setCompatTitleIcon(sheet.tvSheetCompatTitle, iconRes, tintRes)
            sheet.tvSheetCompatTitle.text = getString(titleRes)
            sheet.tvSheetCompatStatus.text = getString(statusRes)
            sheet.tvSheetCompatStatus.setTextColor(getColor(tintRes))
            sheet.btnToggleDeviceInfo.visibility = View.VISIBLE
            sheet.layoutDeviceInfo.visibility = if (deviceInfoExpanded) View.VISIBLE else View.GONE
            sheet.btnToggleDeviceInfo.setText(
                if (deviceInfoExpanded) R.string.device_details_hide
                else R.string.device_details_show
            )

            updateInfoRow(
                sheet.rowChipset.root,
                R.drawable.ic_chipset,
                getString(R.string.label_chipset),
                result.deviceInfo.chipset,
                result.issues.none { it.type == IssueType.CHIPSET }
            )

        val driverKnown = result.deviceInfo.wlanDriver.isNotBlank() &&
            !result.deviceInfo.wlanDriver.equals("Unknown", ignoreCase = true)
        updateInfoRow(
            sheet.rowDriver.root,
            R.drawable.ic_driver,
            getString(R.string.label_driver),
            result.deviceInfo.wlanDriver.ifEmpty { getString(R.string.not_found) },
            driverKnown
        )

        // "Root Installed" mezclaba datos sin localizar: el nombre del root es
        // dato, pero "Installed" no es una version — solo se anade el sufijo
        // cuando parece una (contiene digitos, p. ej. "Magisk 28.4").
        val rootVersion = result.deviceInfo.rootInfo.version.takeIf { it.matches(Regex(".*\\d.*")) }
        val rootText = if (result.deviceInfo.rootInfo.isRooted) {
            "${result.deviceInfo.rootInfo.rootName}${rootVersion?.let { " $it" } ?: ""}"
        } else getString(R.string.no)
        updateInfoRow(
            sheet.rowRoot.root,
            R.drawable.ic_root,
            getString(R.string.label_root),
            rootText,
            result.deviceInfo.rootInfo.isRooted
        )

        updateInfoRow(
            sheet.rowSysfs.root,
            R.drawable.ic_sysfs,
            getString(R.string.label_sysfs),
            result.deviceInfo.conModePath?.substringAfterLast('/') ?: getString(R.string.not_found),
            result.deviceInfo.conModePath != null)

        val capInfo = result.deviceInfo.capabilities
        val capText = when {
            result.deviceInfo.conModePath == null -> getString(R.string.capability_unavailable)
            !capInfo.tested -> getString(R.string.capability_unknown)
            capInfo.canInject == true && capInfo.canCapture == true -> getString(R.string.capability_full)
            capInfo.canInject == true -> getString(R.string.capability_injection)
            capInfo.canCapture == true -> getString(R.string.capability_capture)
            else -> getString(R.string.capability_not_verified)
        }
        // Tres estados: captura+inyeccion verificadas → ok; alguna fallida →
        // fallo; inyeccion sin probar (p. ej. sin aireplay-ng) → null, que la
        // fila pinta con icono informativo y NO como error.
        val capState = when {
            capInfo.canInject == true && capInfo.canCapture == true -> true
            capInfo.canCapture == false || capInfo.canInject == false -> false
            else -> null
        }
        updateInfoRow(
            sheet.rowCapabilities.root,
            R.drawable.ic_capabilities,
            getString(R.string.label_capabilities),
            capText,
            capState
        )

        // Mostrar estado de los binarios Pixie Dust (wpa_supplicant, wpa_cli, pixiewps)
        val pdbText = NativeBinaries.missingBinariesSummary(this, pdb.missing)
            ?: getString(R.string.pixie_binaries_available)
        updateInfoRow(
            sheet.rowPixieDustBinaries.root,
            R.drawable.ic_wifi,
            getString(R.string.label_pixie_dust_binaries),
            pdbText,
            pdb.allAvailable
        )
        }

        // El botón permanece siempre habilitado y con un solo listener: si la
        // comprobación ya confirmó que faltan binarios, el toque explica cuáles
        // en vez de fallar en silencio o abrir una pantalla inutilizable.
        // El alpha reducido solo comunica «aún no listo»; no deshabilita nada.
        btnPixieDust.alpha = if (pdb.allAvailable) 1f else 0.45f
    }

    private fun updateInfoRow(row: View, iconRes: Int, label: String, value: String, passed: Boolean?) {
        // Las filas comparten un único layout con tags: los ids reasignados
        // por <include> solo existen en los wrappers rowChipset…rowPixieDustBinaries.
        // Tres estados, no dos: passed=null («sin probar») no es un fallo —
        // pintarlo con el mismo ✗ que un fallo real convertía una capacidad
        // a medias verificada en un error a todos los efectos.
        row.findViewWithTag<ImageView>(TAG_ROW_ICON)?.setImageResource(iconRes)
        row.findViewWithTag<TextView>(TAG_ROW_LABEL)?.text = label
        row.findViewWithTag<TextView>(TAG_ROW_VALUE)?.text = value
        row.findViewWithTag<ImageView>(TAG_ROW_STATUS)?.visibility = View.VISIBLE

        val checkIcon = when (passed) {
            true -> R.drawable.ic_check_circle
            false -> R.drawable.ic_close_circle
            null -> R.drawable.ic_info
        }
        val color = when (passed) {
            true -> R.color.monitor_active
            false -> R.color.check_failed
            null -> R.color.md_theme_onSurfaceVariant
        }

        row.findViewWithTag<ImageView>(TAG_ROW_STATUS)?.apply {
            setImageResource(checkIcon)
            setColorFilter(getColor(color))
        }
        row.findViewWithTag<ImageView>(TAG_ROW_ICON)?.setColorFilter(getColor(color))

        row.findViewWithTag<TextView>(TAG_ROW_VALUE)?.setTextColor(
            getColor(if (passed == false) R.color.check_failed else R.color.md_theme_onSurface)
        )
    }

    private fun checkCurrentMode() {
        if (modeCheckInProgress || compatCheckInProgress || pendingRestoreInProgress ||
            retuneInProgress || sweepInProgress
        ) return
        modeCheckInProgress = true
        btnRefreshMode.isEnabled = false
        lifecycleScope.launch {
            try {
                // Una restauración puede empezar después de encolar esta
                // corrutina; no consultar el radio en paralelo con ella.
                if (compatCheckInProgress || pendingRestoreInProgress ||
                    retuneInProgress || sweepInProgress
                ) return@launch
                setToggleEnabled(false)
                tvStatus.text = getString(R.string.checking)
                tvModeUpdatedAt.visibility = View.VISIBLE
                tvModeUpdatedAt.text = getString(R.string.mode_refreshing)

                val result = withContext(Dispatchers.IO) {
                    monitorManager.getCurrentMode()
                }

                currentMode = result.type
                updateUI(result)
            } finally {
                modeCheckInProgress = false
                btnRefreshMode.isEnabled = isCompatVerified && isDeviceCompatible &&
                    radioBusyMessageRes() == 0
            }
        }
    }

    private fun enableMonitorMode() {
        // Sin comprobación manual no se activa el modo monitor (interrumpe el WiFi);
        // desactivarlo sí está siempre permitido para poder recuperar el dispositivo.
        if (!isCompatVerified) {
            Toast.makeText(this, getString(R.string.verify_first), Toast.LENGTH_SHORT).show()
            return
        }
        if (!isDeviceCompatible) {
            Toast.makeText(this, getString(R.string.not_compatible), Toast.LENGTH_SHORT).show()
            return
        }
        
        lifecycleScope.launch {
            setLoading(true, isActivating = true)
            tvStatus.text = getString(R.string.activating)
            tvInfo.text = ""

            val result = withContext(Dispatchers.IO) {
                monitorManager.enableMonitorMode(MonitorChannelStore.load(applicationContext))
            }

            currentMode = result.type
            updateUI(result)
            setLoading(false)

            if (result.type == MonitorMode.UNKNOWN) {
                Toast.makeText(this@MainActivity, getString(result.statusRes), Toast.LENGTH_LONG).show()
            }
            // Monitor activo pero con la sintonia rechazada: la radio escucha en
            // vacio (0 frames) y las herramientas externas no verian nada.
            if (result.type == MonitorMode.MONITOR && result.tunedChannel == null) {
                Toast.makeText(
                    this@MainActivity,
                    getString(R.string.channel_tune_warn),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun disableMonitorMode() {
        lifecycleScope.launch {
            setLoading(true, isActivating = false)
            tvStatus.text = getString(R.string.deactivating)
            tvInfo.text = ""

            val result = withContext(Dispatchers.IO) {
                monitorManager.disableMonitorMode()
            }

            currentMode = result.type
            updateUI(result)
            setLoading(false)

            if (result.type == MonitorMode.UNKNOWN) {
                Toast.makeText(this@MainActivity, getString(result.statusRes), Toast.LENGTH_LONG).show()
            }
        }
    }

    // Sin verificación previa solo se permite desactivar (recuperación) o
    // reintentar la detección; activar monitor sigue bloqueado aunque updateUI
    // o setLoading terminen con el toggle visualmente habilitado.
    private fun toggleEnabledByState(): Boolean =
        toggleEnabledForState(isCompatVerified, currentMode)

    // Centraliza el estado del boton: ademas de bloquear el click, lo atenua
    // visualmente para que el usuario vea que no esta disponible.
    private fun setToggleEnabled(enabled: Boolean) {
        btnToggle.isEnabled = enabled
        btnToggle.alpha = if (enabled) 1f else 0.45f
    }

    private fun setLoading(loading: Boolean, isActivating: Boolean = true) {
        setToggleEnabled(!loading && toggleEnabledByState())
        if (loading) {
            btnToggle.text = if (isActivating) getString(R.string.activating) else getString(R.string.deactivating)
        }
    }

    private fun updateUI(result: MonitorResult) {
        currentTunedChannel = result.tunedChannel
        currentIwAvailable = result.iwAvailable
        tvModeUpdatedAt.visibility = View.VISIBLE
        tvModeUpdatedAt.text = getString(
            R.string.mode_updated_at,
            DateFormat.getTimeInstance(DateFormat.SHORT, resources.configuration.locales[0])
                .format(Date(System.currentTimeMillis()))
        )
        btnRefreshMode.isEnabled = isCompatVerified && isDeviceCompatible &&
            !modeCheckInProgress && radioBusyMessageRes() == 0
        tvStatus.text = getString(result.statusRes)
        tvInfo.text = if (result.infoRes != 0) {
            if (result.infoArg.isNotEmpty()) {
                getString(result.infoRes, result.infoArg)
            } else {
                getString(result.infoRes)
            }
        } else {
            result.info
        }

        when (currentMode) {
            MonitorMode.MONITOR -> {
                tvStatus.setTextColor(getColor(R.color.monitor_active))
                btnToggle.text = getString(R.string.disable_monitor)
                btnToggle.backgroundTintList = ColorStateList.valueOf(getColor(R.color.managed))
                btnToggle.setTextColor(getColor(R.color.md_theme_onPrimary))
                setToggleEnabled(toggleEnabledByState())
            }
            MonitorMode.MANAGED -> {
                tvStatus.setTextColor(getColor(R.color.managed))
                btnToggle.text = getString(R.string.enable_monitor)
                btnToggle.backgroundTintList = ColorStateList.valueOf(getColor(R.color.monitor_active))
                btnToggle.setTextColor(getColor(R.color.md_theme_onPrimary))
                setToggleEnabled(toggleEnabledByState())
            }
            MonitorMode.UNKNOWN -> {
                tvStatus.setTextColor(getColor(R.color.unknown))
                btnToggle.text = getString(R.string.retry)
                btnToggle.backgroundTintList = ColorStateList.valueOf(getColor(R.color.unknown))
                btnToggle.setTextColor(getColor(R.color.md_theme_onPrimary))
                setToggleEnabled(toggleEnabledByState())
            }
        }
        renderChannelSelector()
    }
}
