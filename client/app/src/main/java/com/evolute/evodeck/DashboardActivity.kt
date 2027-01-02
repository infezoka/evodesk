package com.evolute.evodeck

import com.evolute.evodeck.core.Journal
import com.evolute.evodeck.core.climate.HvacServiceClient

import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.evolute.evodeck.ui.home.featureIcon
import com.evolute.evodeck.ui.theme.EvoIcon
import kotlin.math.roundToInt
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import com.evolute.evodeck.core.Adb
import com.evolute.evodeck.core.Applier
import com.evolute.evodeck.core.CapabilityExecutor
import com.evolute.evodeck.core.CatalogApp
import com.evolute.evodeck.core.CatalogClient
import com.evolute.evodeck.core.CatalogFilter
import com.evolute.evodeck.core.CatalogInfo
import com.evolute.evodeck.core.FstrimGuard
import com.evolute.evodeck.core.CatalogSource
import com.evolute.evodeck.core.EvodInstaller
import com.evolute.evodeck.core.AdbShell
import com.evolute.evodeck.core.InstallJournal
import com.evolute.evodeck.core.InstallNotice
import com.evolute.evodeck.core.LogUploader
import com.evolute.evodeck.core.autostart.Autostart
import com.evolute.evodeck.core.backup.Backup
import com.evolute.evodeck.core.backup.BackupManifest
import com.evolute.evodeck.core.filter as catalogFilter
import com.evolute.evodeck.core.perm.PermissionManager
import com.evolute.evodeck.core.weather.WeatherClient
import com.evolute.evodeck.core.Updater
import com.evolute.evodeck.core.UpdateProgressFormat
import com.evolute.evodeck.core.UpdateSession
import com.evolute.evodeck.core.UpdateStage
import com.evolute.evodeck.core.UpdateState
import com.evolute.evodeck.core.Vin
import com.evolute.evodeck.core.VehicleGateway
import com.evolute.evodeck.core.climate.ClimateCalibration
import com.evolute.evodeck.core.climate.ClimateCalibrationRuntime
import com.evolute.evodeck.core.maps.MapsController
import com.evolute.evodeck.core.maps.MapsRuntime
import com.evolute.evodeck.core.wheel.WheelKeyService
import com.evolute.evodeck.core.voice.VoiceBridgeService
import com.evolute.evodeck.core.voice.VoiceConfig
import com.evolute.evodeck.core.voice.VoiceSettings
import com.evolute.evodeck.core.fogbrake.FogBrakeRuntime
import com.evolute.evodeck.core.fogbrake.FogBrakeSettings
import com.evolute.evodeck.core.fogbrake.FogBrakeStore
import com.evolute.evodeck.core.fogbrake.FogMode
import com.evolute.evodeck.core.fogbrake.FogState
import com.evolute.evodeck.core.fogbrake.FogStatusKind
import com.evolute.evodeck.feature.Feature
import com.evolute.evodeck.feature.FeatureCatalog
import com.evolute.evodeck.feature.Kind
import com.evolute.evodeck.feature.Risk
import com.evolute.evodeck.profile.ProfileStore
import com.evolute.evodeck.scenario.ScenarioRepository
import com.evolute.evodeck.ui.files.FilesActivity
import com.evolute.evodeck.ui.home.AboutDialog
import com.evolute.evodeck.ui.home.AppRail
import com.evolute.evodeck.ui.home.AppRailActions
import com.evolute.evodeck.ui.home.AppRailModel
import com.evolute.evodeck.ui.home.DecorZones
import com.evolute.evodeck.ui.home.RailMetrics
import com.evolute.evodeck.ui.home.RailTarget
import com.evolute.evodeck.ui.home.icon
import com.evolute.evodeck.ui.home.HomeActivity
import com.evolute.evodeck.core.autostart.SelfLaunch
import com.evolute.evodeck.core.perm.SelfGrant
import com.evolute.evodeck.ui.home.LineIcon
import com.evolute.evodeck.ui.home.LineIcons
import com.evolute.evodeck.ui.home.OrbitLogo
import com.evolute.evodeck.ui.home.PanelDecor
import com.evolute.evodeck.ui.theme.EvoAccent
import com.evolute.evodeck.ui.theme.EvoAccent2
import com.evolute.evodeck.ui.theme.EvoAccentEdge
import com.evolute.evodeck.ui.theme.EvoAccentFill
import com.evolute.evodeck.ui.theme.EvoBgGradient
import com.evolute.evodeck.ui.theme.EvoCard
import com.evolute.evodeck.ui.theme.EvoCard2
import com.evolute.evodeck.ui.theme.EvoDanger
import com.evolute.evodeck.ui.theme.EvoFg
import com.evolute.evodeck.ui.theme.EvoGlass
import com.evolute.evodeck.ui.theme.EvoGlassGradient
import com.evolute.evodeck.ui.theme.EvoLine
import com.evolute.evodeck.ui.theme.EvoMuted
import com.evolute.evodeck.ui.theme.EvoOk
import com.evolute.evodeck.ui.theme.EvoOnAccent
import com.evolute.evodeck.ui.theme.EvoPanelGradient
import com.evolute.evodeck.ui.theme.EvoRailGradient
import com.evolute.evodeck.ui.theme.EvoTheme
import com.evolute.evodeck.ui.theme.EvoWarn
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.concurrent.thread

/**
 * Разделы функций EvoDeck в дизайне «Космос» v2 (docs/DESIGN.md, docs/mockups/cosmic-v2.html):
 * рейл разделов, заголовок с описанием, обзор раздела (2–4 показателя/быстрых действия)
 * и стеклянные карточки функций, сгруппированные по типу. Действия и диалоги — без изменений.
 */
/** Состояние тумблера после неудачного применения: откат к противоположному. */
internal fun failedToggleState(attemptedOn: Boolean): Boolean = !attemptedOn

class DashboardActivity : ComponentActivity() {

    private data class PendingInstall(
        val file: File,
        val info: com.evolute.evodeck.core.InstallVerifier.ApkInfo?,
        val source: String,
        val temp: Boolean,
        /** Машиночитаемый источник для журнала: `catalog:<url>`, `file:<path>` и т.п. */
        val origin: String = ""
    )

    /** Тон показателя обзора: цвет точки и (для предупреждений) значения. */
    private enum class Tone(val color: Color) {
        OK(EvoOk), WARN(EvoWarn), DANGER(EvoDanger), ACCENT(EvoAccent), MUTED(EvoMuted)
    }

    /** Показатель или быстрое действие в обзоре раздела. */
    private class Stat(
        val label: String,
        val value: String,
        val hint: String,
        val tone: Tone = Tone.MUTED,
        val onClick: (() -> Unit)? = null
    )

    /** Результат последней проверки обновления — только для показа. */
    private data class UpdateUi(val value: String, val hint: String, val tone: Tone)

    /** Сведения для обзоров, читаются вне UI-потока. */
    private data class SideInfo(
        val crash: Boolean = false,
        val rulesOn: Int = 0,
        val rulesTotal: Int = 0,
        val profile: String = "—"
    )

    private val prefs by lazy { getSharedPreferences("features", MODE_PRIVATE) }
    private lateinit var adbShell: AdbShell
    private val toggleStates = mutableStateMapOf<String, Boolean>()
    private val coverModes = mutableStateMapOf<String, com.evolute.evodeck.core.CoverBridge.CoverMode>()
    private val coverPrefsListener =
        android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == com.evolute.evodeck.core.CoverBridge.PREF_MODE || key == "f_cluster_cover") {
                runOnUiThread {
                    coverModes[com.evolute.evodeck.core.CoverBridge.FEATURE_ID] =
                        com.evolute.evodeck.core.CoverBridge.mode(this)
                    toggleStates[com.evolute.evodeck.core.CoverBridge.FEATURE_ID] =
                        com.evolute.evodeck.core.CoverBridge.isEnabled(this)
                    uiTick++
                }
            }
        }
    private var pendingInstall by mutableStateOf<PendingInstall?>(null)

    /** Тумблеры, для которых сейчас работает apply-скрипт. */
    private val busy = mutableStateMapOf<String, Boolean>()
    /** Счётчик «что-то могло измениться» (возврат на экран, результат действия) — перечитать обзор. */
    private var uiTick by mutableIntStateOf(0)
    private var updateUi by mutableStateOf(UpdateUi("проверяю…", "сервер обновлений", Tone.MUTED))
    /** Диалог прогресса свёрнут пользователем (прогресс остаётся в уведомлении). */
    private var updateDialogHidden by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Journal.installCrashHandler(applicationContext)
        adbShell = AdbShell(this)
        thread {
            val adb = runCatching { adbShell.ensureAdb() }.getOrNull()
            // Само-выдача прав только пакету EvoDeck (docs/SELF-GRANT.md); не чаще раза в 10 мин.
            runCatching { SelfGrant.run(applicationContext, adb, "start") }
            // Страховка к BootReceiver: задание idle maintenance не должно
            // дождаться ACC off и запустить FITRIM в окно сна. Adb здесь
            // кэшированный — не закрываем его (им пользуются другие потоки).
            // Повтор — через свежую сессию adbShell.adb() (кэш пересоздаётся, если оборван).
            runCatching { FstrimGuard.apply(adbShell.adb(), reopen = { adbShell.adb() }) }
        }
        if (com.evolute.evodeck.BuildConfig.DEBUG) {
            intent.getStringExtra("install_path")?.takeIf { it.isNotBlank() }?.let { installByPath(it) }
            intent.getStringExtra("extras_install")?.takeIf { it.isNotBlank() }?.let { installFromExtras(it) }
            // Диагностика климата с adb:
            //   am start -n com.evolute.evodeck/.DashboardActivity -e hvac_set "ID_HVAC_TEMP_FL=235"
            intent.getStringExtra("hvac_set")?.takeIf { it.isNotBlank() }?.let { spec ->
                thread {
                    val kv = spec.split("=", limit = 2)
                    if (kv.size == 2) {
                        HvacServiceClient.set(applicationContext, kv[0].trim(), kv[1].trim())
                    }
                }
            }
            // Диагностика возможностей сервиса:
            //   am start ... -e hvac_probe "ID_HVAC_TEMP_FL" [-e hvac_probe_val 23.0]
            intent.getStringExtra("hvac_probe")?.takeIf { it.isNotBlank() }?.let { key ->
                val value = intent.getStringExtra("hvac_probe_val")
                thread { HvacServiceClient.probe(applicationContext, key.trim(), value) }
            }
        }
        // Те же источники читает AppRailState.toggleStates (бейджи рельсы на главном
        // экране) — при добавлении спецслучая обновить оба места.
        FeatureCatalog.features.filter { it.kind == Kind.TOGGLE }.forEach {
            toggleStates[it.id] = prefs.getBoolean("f_${it.id}", false)
        }
        toggleStates[SelfLaunch.FEATURE_ID] = SelfLaunch.isEnabled(this)
        toggleStates[com.evolute.evodeck.core.ScriptLogs.FEATURE_ID] =
            com.evolute.evodeck.core.ScriptLogs.isEnabled(this)
        toggleStates[com.evolute.evodeck.core.InstallAllowBridge.FEATURE_ID] =
            com.evolute.evodeck.core.InstallAllowBridge.isEnabled(this)
        toggleStates[com.evolute.evodeck.core.InstallAutoGrant.FEATURE_ID] =
            com.evolute.evodeck.core.InstallAutoGrant.isEnabled(this)
        toggleStates[com.evolute.evodeck.core.LogFixBridge.FEATURE_ID] =
            com.evolute.evodeck.core.LogFixBridge.isEnabled(this)
        // Обложка по умолчанию ВКЛ: без сохранённого значения prefs дали бы false.
        toggleStates[com.evolute.evodeck.core.CoverBridge.FEATURE_ID] =
            com.evolute.evodeck.core.CoverBridge.isEnabled(this)
        coverModes[com.evolute.evodeck.core.CoverBridge.FEATURE_ID] =
            com.evolute.evodeck.core.CoverBridge.mode(this)
        setContent { EvoTheme { DashboardScreen() } }
        if (intent.getBooleanExtra(EXTRA_PICK_APK, false)) pickApk()
        if (intent.getBooleanExtra(EXTRA_PICK_APK_ROOT, false)) pickApk()
        if (intent.getBooleanExtra(EXTRA_FOG_BRAKE, false)) {
            intent.removeExtra(EXTRA_FOG_BRAKE)
            window.decorView.post { fogBrakeDialog() }
        }
        UpdateSession.clearStaleNotification(applicationContext)
        observeUpdate()
        checkUpdate(manual = false)
        reconcileEvod()
        syncStates()
        runCatching { VoiceBridgeService.refresh(applicationContext) }
    }

    override fun onStart() {
        super.onStart()
        runCatching { prefs.registerOnSharedPreferenceChangeListener(coverPrefsListener) }
    }

    override fun onStop() {
        runCatching { prefs.unregisterOnSharedPreferenceChangeListener(coverPrefsListener) }
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        uiTick++
        runCatching {
            coverModes[com.evolute.evodeck.core.CoverBridge.FEATURE_ID] =
                com.evolute.evodeck.core.CoverBridge.mode(this)
            toggleStates[com.evolute.evodeck.core.CoverBridge.FEATURE_ID] =
                com.evolute.evodeck.core.CoverBridge.isEnabled(this)
        }
        // Вернулись из настроек ГУ, где включили «Отладку по USB» (так советует ошибка обновления).
        thread { runCatching { com.evolute.evodeck.core.AdbPersist.catchUp(applicationContext, "dashboard") } }
    }

    /**
     * Периодические обновления открытых диалогов (Handler.postDelayed каждые 500 мс).
     * Снимаются в onDismiss; но при уничтожении Activity с открытым диалогом onDismiss
     * может не прийти — тогда Runnable крутился бы вечно и держал Activity.
     */
    private val dialogTickers = ArrayList<Pair<android.os.Handler, Runnable>>()
    private val dialogFeedOwners = HashSet<String>()

    private fun trackTicker(handler: android.os.Handler, r: Runnable) {
        dialogTickers += handler to r
    }

    private fun untrackTicker(handler: android.os.Handler, r: Runnable) {
        handler.removeCallbacks(r)
        dialogTickers.removeAll { it.second === r }
    }

    /** Диалог держит поток машины под своим именем до закрытия или уничтожения экрана. */
    private fun holdDialogFeed(): String {
        val owner = com.evolute.evodeck.core.FeedOwners.unique("dialog")
        dialogFeedOwners += owner
        VehicleGateway.start(this, owner = owner)
        return owner
    }

    private fun releaseDialogFeed(owner: String) {
        if (dialogFeedOwners.remove(owner)) VehicleGateway.stop(owner)
    }

    override fun onDestroy() {
        dialogTickers.forEach { (h, r) -> h.removeCallbacks(r) }
        dialogTickers.clear()
        dialogFeedOwners.toList().forEach { VehicleGateway.stop(it) }
        dialogFeedOwners.clear()
        super.onDestroy()
    }

    // --------------------------------------------------------------- UI (Compose)

    @Composable
    private fun DashboardScreen() {
        var section by remember {
            mutableStateOf(
                intent.getStringExtra(EXTRA_SECTION)
                    ?.takeIf { it in FeatureCatalog.sections }
                    ?: FeatureCatalog.sections.first()
            )
        }
        val zones = remember { DecorZones() }
        var showAbout by remember { mutableStateOf(false) }
        val tick = uiTick
        val side by produceState(SideInfo(), tick) {
            value = withContext(Dispatchers.IO) { readSideInfo() }
        }
        Box(Modifier.fillMaxSize().background(EvoBgGradient)) {
            BoxWithConstraints(
                Modifier
                    .fillMaxSize()
                    .padding(10.dp)
                    .clip(RoundedCornerShape(28.dp))
                    .background(EvoPanelGradient)
                    .border(1.dp, EvoLine.copy(alpha = 0.65f), RoundedCornerShape(28.dp))
            ) {
                // Размеры рельсы общие с главным экраном (AppRailModel.metrics).
                val railMetrics = AppRailModel.metrics(maxWidth.value, maxHeight.value)
                val compact = railMetrics.compact
                val short = maxHeight < 620.dp
                PanelDecor(
                    zones = zones,
                    running = pendingInstall == null,
                    modifier = Modifier.matchParentSize()
                )
                Row(Modifier.fillMaxSize()) {
                    Rail(section, railMetrics, zones, onAbout = { showAbout = true }) { section = it }
                    SectionPane(section, side, compact, short, zones)
                }
            }
            if (showAbout) AboutDialog(onDismiss = { showAbout = false })
            pendingInstall?.let { InstallConfirmDialog(it) }
            val upd by UpdateSession.state.collectAsState()
            upd?.takeIf { !it.finished && !updateDialogHidden }?.let { UpdateProgressDialog(it) }
        }
    }

    private fun readSideInfo(): SideInfo {
        val rules = runCatching { ScenarioRepository(this).load() }.getOrDefault(emptyList())
        return SideInfo(
            crash = runCatching { Journal.lastCrash() != null }.getOrDefault(false),
            rulesOn = rules.count { it.enabled },
            rulesTotal = rules.size,
            profile = runCatching { ProfileStore.active(this).name }.getOrDefault("—")
        )
    }

    // ---------------------------------------------------------------- rail

    @Composable
    private fun Rail(
        selected: String,
        metrics: RailMetrics,
        zones: DecorZones,
        onAbout: () -> Unit,
        onSelect: (String) -> Unit
    ) {
        // Бейдж раздела — число включённых тумблеров (общая функция с главным экраном).
        val badges = AppRailModel.badges(toggleStates)
        AppRail(selectedSection = selected, metrics = metrics, zones = zones, badges = badges) { target ->
            when (target) {
                RailTarget.Home -> goHome()
                is RailTarget.Section -> onSelect(target.section)
                RailTarget.TripStats -> AppRailActions.openTripStats(this)
                RailTarget.About -> onAbout()
            }
        }
    }

    // ---------------------------------------------------------------- section

    @Composable
    private fun SectionPane(section: String, side: SideInfo, compact: Boolean, short: Boolean, zones: DecorZones) {
        val features = remember(section) { FeatureCatalog.bySection(section) }
        val toggles = features.filter { it.kind == Kind.TOGGLE }
        val actions = features.filter { it.kind == Kind.ACTION }
        val soon = features.filter { it.kind == Kind.SOON }
        val stats = sectionStats(section, side, toggles, soon)
        // Отдельное состояние прокрутки для каждого раздела: при переключении — снова сверху.
        val gridState = remember(section) { LazyGridState() }
        Column(
            Modifier
                .fillMaxSize()
                .padding(
                    start = if (compact) 18.dp else 26.dp,
                    end = if (compact) 18.dp else 30.dp,
                    top = if (short) 12.dp else 18.dp
                )
        ) {
            SectionHeader(section, features.size, compact, short, zones)
            Spacer(Modifier.height(if (short) 8.dp else 14.dp))
            LazyVerticalGrid(
                state = gridState,
                columns = GridCells.Adaptive(if (compact) 272.dp else 320.dp),
                contentPadding = PaddingValues(bottom = 24.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                item(key = "overview", span = { GridItemSpan(maxLineSpan) }, contentType = "overview") {
                    Overview(stats, short)
                }
                group("Переключатели", "состояние сверяется с ГУ", toggles)
                group("Действия", "открывают мастер или диалог", actions)
                group("В разработке", "появятся в следующих версиях", soon)
            }
        }
    }

    private fun LazyGridScope.group(title: String, note: String, list: List<Feature>) {
        if (list.isEmpty()) return
        item(key = "h_$title", span = { GridItemSpan(maxLineSpan) }, contentType = "header") {
            GroupHeader(title, note, list.size)
        }
        items(list, key = { it.id }, contentType = { "card" }) { FeatureCard(it) }
    }

    @Composable
    private fun SectionHeader(section: String, count: Int, compact: Boolean, short: Boolean, zones: DecorZones) {
        Row(
            modifier = Modifier.fillMaxWidth().height(if (short) 60.dp else 72.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Column(Modifier.widthIn(max = if (compact) 380.dp else 600.dp)) {
                Text(
                    "РАЗДЕЛ · ${plural(count, "функция", "функции", "функций")}",
                    fontSize = 11.sp, letterSpacing = 1.4.sp, color = EvoAccent, maxLines = 1
                )
                Text(
                    section, fontSize = if (short) 22.sp else 26.sp, fontWeight = FontWeight.SemiBold,
                    color = EvoFg, maxLines = 1, overflow = TextOverflow.Ellipsis
                )
                Text(
                    sectionDescription(section), fontSize = 12.5.sp, color = EvoMuted,
                    maxLines = 1, overflow = TextOverflow.Ellipsis
                )
            }
            // Свободная часть заголовка — здесь живёт солнечная система.
            Spacer(
                Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .onGloballyPositioned { zones.top = it.boundsInRoot() }
            )
            SmallButton(if (compact) "Обновить" else "Проверить обновление", icon = LineIcons.download) {
                checkUpdate(manual = true)
            }
            SmallButton("Бэкап") { appBackupDialog() }
        }
    }

    @Composable
    private fun GroupHeader(title: String, note: String, count: Int?) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, top = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = EvoFg)
            if (count != null) {
                Spacer(Modifier.width(8.dp))
                Badge("$count", EvoAccent)
            }
            Spacer(Modifier.width(10.dp))
            Text(note, fontSize = 12.sp, color = EvoMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.width(12.dp))
            Box(Modifier.weight(1f).height(1.dp).background(EvoLine.copy(alpha = 0.6f)))
        }
    }

    // ---------------------------------------------------------------- overview

    @Composable
    private fun Overview(stats: List<Stat>, short: Boolean) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            GroupHeader("Обзор", "состояние раздела и быстрые действия", null)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                stats.forEach { StatTile(it, short, Modifier.weight(1f)) }
            }
        }
    }

    @Composable
    private fun StatTile(s: Stat, short: Boolean, modifier: Modifier) {
        val shape = RoundedCornerShape(18.dp)
        val click = s.onClick
        Column(
            modifier = modifier
                .height(if (short) 92.dp else 104.dp)
                .clip(shape)
                .background(EvoGlass)
                .border(1.dp, if (click != null) EvoAccent.copy(alpha = 0.22f) else EvoLine, shape)
                .then(if (click != null) Modifier.clickable { click() } else Modifier)
                .padding(horizontal = 16.dp, vertical = 12.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(7.dp).clip(CircleShape).background(s.tone.color))
                Spacer(Modifier.width(7.dp))
                Text(
                    s.label, fontSize = 12.sp, color = EvoMuted, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f)
                )
                if (click != null) LineIcon(LineIcons.open, EvoAccent, 16.dp)
            }
            Spacer(Modifier.weight(1f))
            Text(
                s.value,
                fontSize = 20.sp,
                fontWeight = FontWeight.SemiBold,
                color = when (s.tone) {
                    Tone.WARN, Tone.DANGER -> s.tone.color
                    else -> EvoFg
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(s.hint, fontSize = 11.5.sp, color = EvoMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }

    /** Обзор раздела: 2–4 показателя по реальному состоянию и быстрые действия. */
    @Composable
    private fun sectionStats(section: String, side: SideInfo, toggles: List<Feature>, soon: List<Feature>): List<Stat> {
        @Suppress("UNUSED_VARIABLE") val tick = uiTick
        fun on(id: String) = toggleStates[id] == true
        val onCount = toggles.count { on(it.id) }
        val enabled = Stat(
            "Включено в разделе",
            "$onCount из ${toggles.size}",
            "переключателей EvoDeck",
            if (onCount > 0) Tone.OK else Tone.MUTED
        )
        fun state(label: String, id: String, onText: String, offText: String, hint: String) = Stat(
            label, if (on(id)) onText else offText, if (busy[id] == true) "применяю…" else hint,
            if (on(id)) Tone.OK else Tone.MUTED
        )
        return when (section) {
            FeatureCatalog.S_PROGRAMS -> listOf(
                enabled,
                Stat("Установка APK", "Флешка и память", "файловый менеджер EvoDeck", Tone.ACCENT) { pickApk() }
            )
            FeatureCatalog.S_SERVICE -> {
                val apiOn = prefs.getBoolean("api_enabled", false)
                // «Затемнение»: экран ГУ (Extra Dim) и приборка (ClusterDim) в одной карточке.
                val screenDim = com.evolute.evodeck.core.dim.ScreenDim.load(this@DashboardActivity)
                val clusterBright = com.evolute.evodeck.core.cluster.ClusterDim.load(this@DashboardActivity)
                val night = com.evolute.evodeck.core.dim.ScreenDim.loadNight(this@DashboardActivity)
                val dimSum = com.evolute.evodeck.core.dim.DimSummary
                listOf(
                    Stat(
                        "Версия EvoDeck", BuildConfig.VERSION_NAME,
                        "канал ${BuildConfig.CHANNEL} · code ${BuildConfig.VERSION_CODE}", Tone.ACCENT
                    ),
                    Stat("Обновление", updateUi.value, updateUi.hint, updateUi.tone) { checkUpdate(manual = true) },
                    Stat(
                        "Журнал",
                        if (side.crash) "есть сбой" else "без сбоев",
                        "события и последний краш",
                        if (side.crash) Tone.WARN else Tone.OK
                    ) { logsDialog() },
                    Stat(
                        dimSum.TITLE,
                        dimSum.value(screenDim, clusterBright),
                        dimSum.hint(night),
                        if (dimSum.active(screenDim, clusterBright, night.enabled)) Tone.OK else Tone.MUTED
                    ) { dimDialog() },
                    Stat(
                        "Доступ извне",
                        if (apiOn) "API включён" else "закрыт",
                        "внешний API",
                        if (apiOn) Tone.WARN else Tone.OK
                    ) { securityDialog() }
                )
            }
            FeatureCatalog.S_SOUND -> listOf(
                enabled,
                state("Звук AVAS", "avas_mute", "отключён", "штатно", "предупреждение пешеходам на тихом ходу")
            )
            FeatureCatalog.S_CLUSTER -> {
                // Яркость приборки перенесена в «Обслуживание → Затемнение» (вместе с ГУ).
                listOf(
                Stat("Редактор приборки", "Открыть", "виджеты в безопасных зонах", Tone.ACCENT) {
                    openActivity(com.evolute.evodeck.ui.cluster.ClusterEditorActivity::class.java)
                },
                state("Установка APK", com.evolute.evodeck.core.InstallAllowBridge.FEATURE_ID,
                    "разрешена", "штатно", "сторонние установщики APK"),
                Stat(
                    "В разработке", plural(soon.size, "функция", "функции", "функций"),
                    "темы, разделение экрана"
                )
                )
            }
            FeatureCatalog.S_CAR -> listOf(
                enabled,
                Stat(
                    "Кнопки руля",
                    if (on("wheel_remap")) "перехват" else "штатно",
                    "голос и медиа",
                    if (on("wheel_remap")) Tone.OK else Tone.MUTED
                ) { openActivity(com.evolute.evodeck.ui.wheel.WheelKeysActivity::class.java) }
            )
            FeatureCatalog.S_DATA -> {
                val all = FeatureCatalog.features.filter { it.kind == Kind.TOGGLE }
                val allOn = all.count { on(it.id) }
                listOf(
                    Stat("Профиль водителя", side.profile, "сценарии привязаны к профилю", Tone.ACCENT),
                    Stat(
                        "Сценарии",
                        if (side.rulesTotal == 0) "нет правил" else "${side.rulesOn} из ${side.rulesTotal}",
                        "активны · открыть редактор",
                        if (side.rulesOn > 0) Tone.OK else Tone.MUTED
                    ) { openActivity(com.evolute.evodeck.ui.scenario.ScenarioEditorActivity::class.java) },
                    Stat(
                        "Функции EvoDeck", "$allOn из ${all.size}", "включено во всех разделах",
                        if (allOn > 0) Tone.OK else Tone.MUTED
                    )
                )
            }
            else -> listOf(enabled)
        }
    }

    // ---------------------------------------------------------------- feature card

    @Composable
    private fun featureHint(f: Feature, soon: Boolean): String = when {
        soon -> "Скоро"
        f.id == com.evolute.evodeck.core.VoiceReturn.ACTION_ID -> "Выполняет сразу"
        f.id == com.evolute.evodeck.core.CoverBridge.FEATURE_ID -> {
            val m = coverModes[f.id] ?: com.evolute.evodeck.core.CoverBridge.mode(this)
            "Режим: ${com.evolute.evodeck.core.CoverBridge.label(m)} — нажмите для переключения"
        }
        f.kind == Kind.ACTION -> "Открывает диалог"
        else -> "Управляется из EvoDeck"
    }

    @Composable
    private fun FeatureCard(f: Feature) {
        val soon = f.kind == Kind.SOON
        val isCover = f.id == com.evolute.evodeck.core.CoverBridge.FEATURE_ID
        val coverMode = if (isCover) {
            coverModes[f.id] ?: com.evolute.evodeck.core.CoverBridge.mode(this)
        } else null
        val on = if (isCover) coverMode != com.evolute.evodeck.core.CoverBridge.CoverMode.STOCK
        else toggleStates[f.id] == true
        val working = busy[f.id] == true
        val active = f.kind == Kind.TOGGLE && on
        val shape = RoundedCornerShape(22.dp)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .height(196.dp)
                .clip(shape)
                .background(EvoGlassGradient)
                .drawBehind {
                    // Внутренний верхний блик 1 px, как в макете.
                    drawLine(EvoFg.copy(alpha = 0.04f), Offset(0f, 0.5f), Offset(size.width, 0.5f), 1f)
                }
                .border(1.dp, if (active) EvoAccent.copy(alpha = 0.32f) else EvoLine.copy(alpha = 0.9f), shape)
                .then(
                    when (f.kind) {
                        Kind.TOGGLE -> Modifier.clickable(enabled = !working) {
                            if (isCover) onCoverCycle() else onToggle(f, !on)
                        }
                        Kind.ACTION -> Modifier.clickable { onAction(f) }
                        Kind.SOON -> Modifier
                    }
                )
                .padding(18.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                FeatureTile(f, active, soon)
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        f.title, fontSize = 16.5.sp, fontWeight = FontWeight.SemiBold,
                        color = if (soon) EvoMuted else EvoFg, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        lineHeight = 20.sp
                    )
                    Text(
                        f.subtitle, fontSize = 12.5.sp, color = EvoMuted, maxLines = 2,
                        overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 3.dp)
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                when (f.kind) {
                    Kind.TOGGLE -> when {
                        working -> Badge("применяю…", EvoAccent)
                        isCover && coverMode == com.evolute.evodeck.core.CoverBridge.CoverMode.STOCK ->
                            Badge("выключено", EvoMuted)
                        isCover -> Badge(
                            "● " + com.evolute.evodeck.core.CoverBridge.label(
                                coverMode ?: com.evolute.evodeck.core.CoverBridge.CoverMode.EVODECK
                            ),
                            EvoOk
                        )
                        on -> Badge("● включено", EvoOk)
                        else -> Badge("выключено", EvoMuted)
                    }
                    Kind.ACTION -> Badge(if (working) "выполняю…" else "действие", EvoAccent)
                    Kind.SOON -> Badge("скоро", EvoAccent2)
                }
                if (f.id in ROOT_ACTIONS) Badge("root", EvoDanger)
                when (f.risk) {
                    Risk.CAUTION -> Badge("осторожно", EvoWarn)
                    Risk.ADVANCED -> Badge("высокий риск", EvoDanger)
                    Risk.SAFE -> Unit
                }
                if (f.id == com.evolute.evodeck.core.CarVoiceBridge.FEATURE_ID && on) {
                    val n = remember(uiTick) { com.evolute.evodeck.core.CarVoiceBridge.safetyMuted(this@DashboardActivity) }
                    val back = remember(uiTick) { com.evolute.evodeck.core.CarVoiceBridge.waiting(this@DashboardActivity).size }
                    if (n > 0) Badge("молчит предупреждений: $n", EvoDanger)
                    else if (back > 0) Badge("снова звучит предупреждений: $back", EvoOk)
                }
                if (f.id == "fog_brake") {
                    if (remember(uiTick) { fogBrakeInstalled() }) Badge("FogBrake установлен", EvoWarn)
                    val fogStatus by FogBrakeRuntime.status.collectAsState()
                    if (fogStatus.kind.working) Badge("активно", EvoOk)
                    else if (fogStatus.kind != FogStatusKind.DISABLED) Badge(if (fogStatus.kind == FogStatusKind.BLOCKED) "закрыто" else "не работает", EvoWarn)
                }
            }
            Spacer(Modifier.weight(1f))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    featureHint(f, soon), fontSize = 11.5.sp, color = EvoMuted,
                    maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(10.dp))
                when (f.kind) {
                    Kind.TOGGLE -> if (isCover) {
                        CoverModePill(
                            coverMode ?: com.evolute.evodeck.core.CoverBridge.CoverMode.EVODECK,
                            enabled = !working,
                            onClick = { onCoverCycle() }
                        )
                    } else Switch(
                        checked = on,
                        enabled = !working,
                        onCheckedChange = { onToggle(f, it) },
                        modifier = Modifier.scale(1.2f).padding(end = 4.dp),
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = EvoFg,
                            checkedTrackColor = EvoAccent.copy(alpha = 0.45f),
                            checkedBorderColor = Color.Transparent,
                            uncheckedThumbColor = EvoMuted,
                            uncheckedTrackColor = EvoLine,
                            uncheckedBorderColor = Color.Transparent,
                            disabledCheckedTrackColor = EvoAccent.copy(alpha = 0.2f),
                            disabledUncheckedTrackColor = EvoLine.copy(alpha = 0.5f)
                        )
                    )
                    Kind.ACTION ->
                        if (f.id == com.evolute.evodeck.core.VoiceReturn.ACTION_ID) SmallButton("Вернуть") { onAction(f) }
                        else SmallButton("Открыть", icon = LineIcons.open) { onAction(f) }
                    Kind.SOON -> Text("в разработке", fontSize = 13.sp, color = EvoMuted)
                }
            }
        }
    }

    @Composable
    private fun CoverModePill(mode: com.evolute.evodeck.core.CoverBridge.CoverMode, enabled: Boolean, onClick: () -> Unit) {
        val stock = mode == com.evolute.evodeck.core.CoverBridge.CoverMode.STOCK
        val bg = if (stock) EvoLine else EvoAccent.copy(alpha = 0.45f)
        val fg = if (stock) EvoMuted else EvoFg
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(50))
                .background(bg)
                .then(Modifier.clickable(enabled = enabled) { onClick() })
                .padding(horizontal = 14.dp, vertical = 8.dp)
        ) {
            Text(
                com.evolute.evodeck.core.CoverBridge.label(mode),
                fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = fg, maxLines = 1
            )
        }
    }

    @Composable
    private fun FeatureTile(f: Feature, active: Boolean, soon: Boolean) {
        val tint = when {
            soon -> EvoMuted
            else -> EvoAccent
        }
        Box(
            modifier = Modifier
                .size(46.dp)
                .clip(RoundedCornerShape(13.dp))
                .background(if (active) EvoAccent.copy(alpha = 0.18f) else EvoAccent.copy(alpha = 0.08f))
                .border(1.dp, EvoAccent.copy(alpha = if (active) 0.32f else 0.14f), RoundedCornerShape(13.dp)),
            contentAlignment = Alignment.Center
        ) {
            LineIcon(featureIcon(f.id) ?: sectionIcon(f.section), tint, 24.dp)
        }
    }

    // ---------------------------------------------------------------- dialogs + atoms

    @Composable
    private fun UpdateProgressDialog(p: UpdateState) {
        // Обычный Dialog вместо AlertDialog с пустой confirmButton: карточка,
        // не закрывается мимо/назад (прогресс не теряется), но можно свернуть в шторку.
        androidx.compose.ui.window.Dialog(
            onDismissRequest = {},
            properties = androidx.compose.ui.window.DialogProperties(
                dismissOnBackPress = false,
                dismissOnClickOutside = false
            )
        ) {
            Column(
                Modifier
                    .widthIn(min = 420.dp, max = 560.dp)
                    .clip(RoundedCornerShape(22.dp))
                    .background(EvoCard)
                    .border(1.dp, EvoLine, RoundedCornerShape(22.dp))
                    .padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    LineIcon(LineIcons.download, EvoAccent, 28.dp)
                    Spacer(Modifier.width(12.dp))
                    Text(
                        UpdateProgressFormat.title(p),
                        color = EvoFg, fontSize = 20.sp, fontWeight = FontWeight.SemiBold
                    )
                }
                // Этапы: Скачивание → Проверка sha256 → Установка (текущий — акцентом).
                Row(verticalAlignment = Alignment.CenterVertically) {
                    UpdateStage.STEPS.forEachIndexed { i, st ->
                        if (i > 0) Text("  →  ", color = EvoMuted, fontSize = 13.sp)
                        val color = when {
                            st == p.stage -> EvoAccent
                            st.step < p.stage.step -> EvoFg
                            else -> EvoMuted
                        }
                        Text(
                            st.title, color = color, fontSize = 13.sp,
                            fontWeight = if (st == p.stage) FontWeight.SemiBold else FontWeight.Normal
                        )
                    }
                }
                val percent = p.percent
                if (percent != null) {
                    LinearProgressIndicator(
                        progress = { percent / 100f },
                        modifier = Modifier.fillMaxWidth(),
                        color = EvoAccent,
                        trackColor = EvoLine
                    )
                } else {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth(),
                        color = EvoAccent,
                        trackColor = EvoLine
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        when (p.stage) {
                            UpdateStage.DOWNLOAD -> UpdateProgressFormat.sizeText(p.done, p.total)
                            UpdateStage.VERIFY -> "Сверяю контрольную сумму APK…"
                            else -> "Устанавливаю APK; EvoDeck перезапустится сам"
                        },
                        color = EvoMuted, fontSize = 13.sp, modifier = Modifier.weight(1f)
                    )
                    if (percent != null) {
                        Text("$percent%", color = EvoFg, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
                Row {
                    Spacer(Modifier.weight(1f))
                    androidx.compose.material3.TextButton(onClick = {
                        updateDialogHidden = true
                        toast("Прогресс обновления — в шторке уведомлений")
                    }) { Text("Свернуть", color = EvoAccent) }
                }
            }
        }
    }

    @Composable
    private fun InstallConfirmDialog(p: PendingInstall) {
        val dismiss = {
            if (p.temp) runCatching { p.file.delete() }
            pendingInstall = null
        }
        AlertDialog(
            onDismissRequest = dismiss,
            shape = RoundedCornerShape(22.dp),
            containerColor = EvoCard,
            icon = { LineIcon(LineIcons.download, EvoAccent, 28.dp) },
            title = { Text("Установить APK?", color = EvoFg, fontSize = 20.sp, fontWeight = FontWeight.SemiBold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(p.source, color = EvoMuted, fontSize = 13.sp)
                    val info = p.info
                    if (info == null) {
                        Text("Файл не удалось разобрать. Установка запрещена.", color = EvoDanger, fontSize = 14.sp)
                    } else {
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(16.dp))
                                .background(EvoGlass)
                                .border(1.dp, EvoLine, RoundedCornerShape(16.dp))
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            InfoRow("Пакет", info.pkg)
                            InfoRow("Версия", "${info.versionName} (${info.versionCode})")
                            InfoRow("Размер", "%.1f МБ".format(info.size / 1048576.0))
                            InfoRow("Подпись", "${info.signer?.take(16) ?: "нет"}…")
                        }
                    }
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(EvoWarn.copy(alpha = 0.10f))
                            .border(1.dp, EvoWarn.copy(alpha = 0.35f), RoundedCornerShape(14.dp))
                            .padding(horizontal = 14.dp, vertical = 10.dp)
                    ) {
                        Text(InstallNotice.TEXT, color = EvoWarn, fontSize = 13.sp, lineHeight = 18.sp)
                    }
                }
            },
            confirmButton = {
                SmallButton("Установить", primary = true, enabled = p.info != null) {
                    pendingInstall = null
                    doInstall(p)
                }
            },
            dismissButton = { SmallButton("Отмена") { dismiss() } }
        )
    }

    @Composable
    private fun InfoRow(label: String, value: String) {
        Row {
            Text(label, color = EvoMuted, fontSize = 13.sp, modifier = Modifier.width(76.dp))
            Text(value, color = EvoFg, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }

    @Composable
    private fun SmallButton(
        text: String,
        primary: Boolean = false,
        enabled: Boolean = true,
        icon: EvoIcon? = null,
        onClick: () -> Unit
    ) {
        val shape = RoundedCornerShape(13.dp)
        val fg = when {
            !enabled -> EvoMuted
            primary -> EvoOnAccent
            else -> EvoFg
        }
        Row(
            modifier = Modifier
                .height(48.dp)
                .clip(shape)
                .background(if (primary && enabled) EvoAccent else EvoGlass)
                .border(1.dp, if (primary && enabled) Color.Transparent else EvoLine, shape)
                .clickable(enabled = enabled) { onClick() }
                .padding(horizontal = 18.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (icon != null) LineIcon(icon, if (primary) fg else EvoAccent, 18.dp)
            Text(text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = fg, maxLines = 1)
        }
    }

    @Composable
    private fun Badge(text: String, color: Color) {
        Box(
            Modifier
                .clip(RoundedCornerShape(8.dp))
                .background(color.copy(alpha = 0.16f))
                .padding(horizontal = 8.dp, vertical = 3.dp)
        ) {
            Text(text, fontSize = 11.sp, color = color, fontWeight = FontWeight.Medium, maxLines = 1)
        }
    }

    private fun sectionIcon(s: String): EvoIcon = AppRailModel.sectionIcon(s).icon()

    private fun sectionDescription(s: String): String =
        legacySectionDescription(s)

    private fun legacySectionDescription(s: String): String = when (s) {
        FeatureCatalog.S_PROGRAMS -> "Установка приложений, магазин, разрешения и проекция телефона"
        FeatureCatalog.S_SERVICE -> "Исправления прошивки, диагностика, затемнение, бэкап, журнал и безопасность"
        FeatureCatalog.S_SOUND -> "Голосовой ассистент, звонки по Bluetooth и радио"
        FeatureCatalog.S_CLUSTER -> "Редактор виджетов, музыка, темы"
        FeatureCatalog.S_CAR -> "Кнопки руля и режимы движения"
        FeatureCatalog.S_DATA -> "Сценарии «если — то», профили водителей и сверка функций"
        else -> ""
    }

    private fun plural(n: Int, one: String, few: String, many: String): String {
        val m10 = n % 10
        val m100 = n % 100
        val w = when {
            m10 == 1 && m100 != 11 -> one
            m10 in 2..4 && m100 !in 12..14 -> few
            else -> many
        }
        return "$n $w"
    }

    /** «Главная»: из HomeActivity — назад; если раздел открыт ярлыком (корень задачи) — открыть её. */
    private fun goHome() {
        if (isTaskRoot) startActivity(Intent(this, HomeActivity::class.java))
        else finish()
    }

    private fun openActivity(cls: Class<*>) {
        runCatching { startActivity(Intent(this, cls)) }
            .onFailure { toast("Не удалось открыть: ${it.message}") }
    }

    // ---------------------------------------------------------------- actions

    /** Подтянуть реальное состояние тумблеров из status-файлов (а не из prefs). */
    private fun syncStates() {
        val map = FeatureCatalog.statusMap
        if (map.isEmpty()) return
        val cmd = map.entries.joinToString("; ") { (id, fv) ->
            "printf '$id='; cat /data/local/tmp/evodeck/apply/${fv.first} 2>/dev/null; echo"
        }
        lifecycleScope.launch {
            val out = withContext(Dispatchers.IO) {
                runCatching { Applier.shell(this@DashboardActivity, cmd) }.getOrDefault("")
            }
            out.lines().forEach { line ->
                val i = line.indexOf('=')
                if (i > 0) {
                    val id = line.substring(0, i)
                    val v = line.substring(i + 1).trim()
                    val fv = map[id]
                    if (fv != null && FeatureCatalog.byId(id)?.kind == Kind.TOGGLE) {
                        toggleStates[id] = (v == fv.second)
                    }
                }
            }
        }
        lifecycleScope.launch(Dispatchers.IO) {
            MapsController.recover(this@DashboardActivity)
        }
    }

    private fun onCoverCycle() {
        val f = FeatureCatalog.byId(com.evolute.evodeck.core.CoverBridge.FEATURE_ID) ?: return
        if (busy[f.id] == true) return
        val cur = com.evolute.evodeck.core.CoverBridge.mode(this)
        coverModes[f.id] = cur
        val next = com.evolute.evodeck.core.CoverBridge.nextMode(cur)
        coverModes[f.id] = next
        toggleStates[f.id] = next != com.evolute.evodeck.core.CoverBridge.CoverMode.STOCK
        busy[f.id] = true
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching { com.evolute.evodeck.core.CoverBridge.applyMode(this@DashboardActivity, next) }
            }
            busy.remove(f.id)
            res.onSuccess { toast("${f.title}: ${com.evolute.evodeck.core.CoverBridge.label(next)} — ${it.take(120)}") }
                .onFailure {
                    coverModes[f.id] = cur
                    toggleStates[f.id] = cur != com.evolute.evodeck.core.CoverBridge.CoverMode.STOCK
                    Journal.err(f.title, it)
                    toast("${f.title}: ${it.message}")
                }
        }
    }

    private fun onToggle(feature: Feature, on: Boolean) {
        // Включение тумблера одним касанием не должно заглушить предупреждения, подтверждённые когда-то раньше.
        val risky = if (on && feature.id == com.evolute.evodeck.core.CarVoiceBridge.FEATURE_ID)
            com.evolute.evodeck.core.CarVoicePlan.safety(com.evolute.evodeck.core.CarVoiceBridge.selected(this)) else emptySet()
        if (risky.isEmpty()) return toggle(feature, on)
        confirm(
            "Замолчат предупреждения безопасности: ${risky.size}",
            com.evolute.evodeck.core.CarVoicePlan.ITEMS.filter { it.id in risky }.joinToString("\n") { "• ${it.title}" } +
                "\n\nВернуть их: «Громкость системных звуков» → «Подсказки машины: что глушить…» → «Только комфорт».\n\nВсё равно включить?"
        ) { toggle(feature, true) }
    }

    private fun toggle(feature: Feature, on: Boolean) {
        toggleStates[feature.id] = on
        prefs.edit().putBoolean("f_${feature.id}", on).apply()
        toast("${feature.title}: ${if (on) "включаю" else "выключаю"}…")
        busy[feature.id] = true
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    if (feature.id == "wheel_remap") applyWheelRemap(on)
                    else CapabilityExecutor.apply(this@DashboardActivity, feature, on)
                }
            }
            busy.remove(feature.id)
            res.onSuccess { toast("${feature.title}: ${it.take(120)}") }
                .onFailure {
                    // Неудачное применение не должно оставлять тумблер ON: иначе UI врёт, а boot
                    // снова и снова пытается применить фичу. Возвращаем состояние и prefs.
                    val old = failedToggleState(on)
                    toggleStates[feature.id] = old
                    prefs.edit().putBoolean("f_${feature.id}", old).apply()
                    Journal.err(feature.title, it)
                    toast("${feature.title}: ${it.message}")
                }
        }
    }

    /**
     * Перехват кнопок руля: помощник EvoKeys (evo-keys-apply.sh on) и клиент WheelKeyService.
     */
    private fun applyWheelRemap(on: Boolean): String {
        val feature = FeatureCatalog.byId("wheel_remap")
            ?: return "функция не найдена"
        if (!on) {
            val out = CapabilityExecutor.apply(this, feature, false)
            WheelKeyService.stop(this)
            return out
        }
        // Приёмник поднимаем ДО агента: с включённым агентом нажатие без слушателя
        // уходит в пустоту (агент тогда отдаёт его штатно, но действие EvoDeck не выполнится).
        WheelKeyService.start(this)
        return try {
            CapabilityExecutor.apply(this, feature, true)
        } catch (t: Throwable) {
            WheelKeyService.stop(this)
            throw t
        }
    }

    private fun onAction(feature: Feature) {
        if (feature.risk == Risk.ADVANCED && feature.id !in CONFIRMED_ADVANCED) {
            confirm("Высокий риск: ${feature.title}", riskMessage(feature)) {
                onActionConfirmed(feature)
            }
            return
        }
        onActionConfirmed(feature)
    }

    private fun riskMessage(feature: Feature): String = buildString {
        append(feature.subtitle)
        if (feature.requires.isNotEmpty()) {
            append("\n\nТребуется: ").append(feature.requires.joinToString(", "))
        }
        if (feature.rollback.isNotBlank()) {
            append("\n\nОткат: ").append(feature.rollback)
        }
    }

    private fun onActionConfirmed(feature: Feature) {
        when (feature.id) {
            "apk_install" -> pickApk()
            "app_restart" -> appRestartDialog()
            "scenes" -> startActivity(
                Intent(this, com.evolute.evodeck.ui.scenario.ScenarioEditorActivity::class.java)
            )
            "navi_camera" -> {
                startActivity(
                    Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
                toast("Включите «EvoDeck: камеры Навигатора»")
            }
            "catalog" -> catalogDialog()
            "app_autostart" -> autostartDialog()
            "weather_location" -> weatherLocationDialog()
            "cluster_skin" -> clusterSkinDialog()
            "app_permissions" -> pickApp { permissionDialog(feature, it) }
            "diagnostics" -> collectLogs(feature)
            "trip_upload" -> tripUploadDialog()
            "fog_brake" -> fogBrakeDialog()
            "voice_router" -> ownVoiceDialog()
            "voice_bridge" -> voiceBridgeDialog()
            "volume_settings" -> volumeDialog()
            "voice_return" -> voiceReturn()
            "climate_cal" -> climateCalDialog()
            "seat_cards" -> toast(
                "Добавьте карточку «Сиденья»: долгое нажатие на главном → «+»"
            )
            "wheel_voice_target" -> wheelVoiceTargetDialog()
            "wheel_keys" -> startActivity(
                com.evolute.evodeck.ui.wheel.WheelKeysActivity.intent(this)
            )
            com.evolute.evodeck.core.modem.ModemStore.SETTINGS_ID -> startActivity(
                com.evolute.evodeck.ui.modem.ModemSettingsActivity.intent(this)
            )
            com.evolute.evodeck.core.modem.ModemStore.MESSAGES_ID -> startActivity(
                com.evolute.evodeck.ui.modem.ModemMessagingActivity.intent(this)
            )
            "security" -> securityDialog()
            "logs" -> logsDialog()
            "thanks" -> openThanks()
            "backup" -> appBackupDialog()
            "adb_console" -> askText("ADB команда", "getprop ro.product.version") { cmd ->
                if (cmd.isBlank()) return@askText
                confirm("Выполнить команду?", "Будет выполнено с правами root:\n\n$cmd") {
                    runShell(feature, cmd)
                }
            }
            else -> toast("${feature.title}: обработчик не подключён")
        }
    }

    /** Список сторонних приложений с кнопкой «Перезапустить» (core/apps/AppRestart.kt). */
    private fun appRestartDialog() {
        lifecycleScope.launch {
            val apps = withContext(Dispatchers.IO) {
                runCatching { com.evolute.evodeck.core.apps.AppRestart.entries(this@DashboardActivity) }
                    .getOrDefault(emptyList())
            }
            if (apps.isEmpty()) {
                toast("Нет сторонних приложений для перезапуска")
                return@launch
            }
            val labels = apps.map { "${it.label}\n${it.packageName}" }.toTypedArray()
            AlertDialog.Builder(this@DashboardActivity)
                .setTitle("Перезапуск приложений")
                .setItems(labels) { _, i ->
                    val e = apps[i]
                    confirm("Перезапустить ${e.label}?", "Приложение будет закрыто и открыто заново.") {
                        toast("Перезапуск ${e.label}…")
                        lifecycleScope.launch {
                            val res = withContext(Dispatchers.IO) {
                                runCatching {
                                    val adbShell = com.evolute.evodeck.core.AdbShell(this@DashboardActivity)
                                    try {
                                        val adb = adbShell.ensureAdb()
                                        com.evolute.evodeck.core.apps.AppRestart.restart(adb, e)
                                    } finally {
                                        runCatching { adbShell.close() }
                                    }
                                }
                            }
                            res.onSuccess {
                                com.evolute.evodeck.core.Journal.line("Перезапуск ${e.label}: $it")
                                toast("${e.label}: $it")
                            }.onFailure {
                                com.evolute.evodeck.core.Journal.err("Перезапуск ${e.label}", it)
                                toast("Не удалось: ${it.message}")
                            }
                        }
                    }
                }
                .setNegativeButton("Отмена", null)
                .show()
        }
    }

    /** Каталог приложений: индекс каталогов, список приложений и установка через общий InstallVerifier. */
    private fun catalogDialog() {
        toast("Читаю каталоги…")
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) { runCatching { CatalogClient.sources(this@DashboardActivity) } }
            res.onFailure { toast("Каталог: ${it.message}") }
            val sources = res.getOrNull().orEmpty()
            val labels = sources.map { it.name } + "Добавить каталог по ссылке…" + "Журнал установок"
            AlertDialog.Builder(this@DashboardActivity)
                .setTitle("Каталоги")
                .setItems(labels.toTypedArray()) { _, i ->
                    when {
                        i < sources.size -> showCatalog(sources[i])
                        i == sources.size -> addCatalogDialog()
                        else -> installJournalDialog()
                    }
                }
                .setNegativeButton("Отмена", null)
                .show()
        }
    }

    private fun addCatalogDialog() {
        askText("Ссылка на каталог", "https://example.com/catalog.json") { url ->
            toast("Проверяю каталог…")
            lifecycleScope.launch {
                val res = withContext(Dispatchers.IO) {
                    runCatching { CatalogClient.addSource(this@DashboardActivity, url) }
                }
                res.onSuccess { toast("Добавлен: ${it.name}"); catalogDialog() }
                    .onFailure { toast("Каталог: ${it.message}") }
            }
        }
    }

    private fun showCatalog(source: CatalogSource) {
        toast("Загружаю ${source.name}…")
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching { CatalogClient.catalog(this@DashboardActivity, source.url) }
            }
            res.onFailure { toast("Каталог: ${it.message}") }
            val catalog = res.getOrNull() ?: return@launch
            if (catalog.apps.isEmpty()) { toast("Каталог пуст"); return@launch }
            // Версии на ГУ читаем один раз: до 500 запросов к PackageManager — в IO-потоке.
            val installed = withContext(Dispatchers.IO) {
                catalog.apps.map { it.pkg }.filter { it.isNotBlank() }.distinct()
                    .associateWith { CatalogClient.installedVersion(this@DashboardActivity, it) }
            }
            openCatalogList(catalog, installed)
        }
    }

    /**
     * Список каталога с фильтрами «Все / Установленные / Обновления».
     * В подписи — счётчики по всему каталогу, список пересобирается по нажатию.
     */
    private fun openCatalogList(catalog: CatalogInfo, installed: Map<String, String?>) {
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val chips = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            setPadding(dp(14), dp(8), dp(14), 0)
        }
        val caption = android.widget.TextView(this).apply {
            textSize = 12f
            setTextColor(0xFF8FA0B8.toInt())
            setPadding(dp(22), dp(4), dp(22), dp(6))
        }
        val listView = android.widget.ListView(this).apply {
            divider = null
            // Высота ограничена и экраном: AlertDialog с ListView иначе схлопывается
            // до одной строки или не влезает на 1280×720.
            val screen = (resources.displayMetrics.heightPixels * 0.45f).toInt()
            layoutParams = android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, minOf(dp(300), screen)
            )
        }
        val column = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            addView(chips)
            addView(caption)
            addView(listView)
        }

        var shown: List<CatalogApp> = catalog.apps
        var mode = CatalogFilter.ALL

        fun refresh() {
            shown = catalogFilter(catalog.apps, installed, mode)
            val have = catalogFilter(catalog.apps, installed, CatalogFilter.INSTALLED).size
            val updates = catalogFilter(catalog.apps, installed, CatalogFilter.UPDATES).size
            caption.text = buildString {
                append("Все ${catalog.apps.size} · Установлено $have · Обновления $updates")
                if (shown.isEmpty()) append(" · в этом фильтре пусто")
            }
            listView.adapter = android.widget.ArrayAdapter(
                this, android.R.layout.simple_list_item_1,
                shown.map { app -> catalogLabel(app, installed[app.pkg]) }
            )
        }

        listOf(CatalogFilter.ALL, CatalogFilter.INSTALLED, CatalogFilter.UPDATES).forEach { f ->
            val chip = android.widget.Button(this).apply {
                text = f.label
                isAllCaps = false
                textSize = 13f
                minimumHeight = dp(40)
                setOnClickListener { mode = f; refresh() }
            }
            chips.addView(
                chip,
                android.widget.LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )
        }
        listView.setOnItemClickListener { _, _, position, _ ->
            shown.getOrNull(position)?.let { catalogAppDialog(it) }
        }

        refresh()
        AlertDialog.Builder(this)
            .setTitle(catalog.name)
            .setView(column)
            .setNeutralButton("Журнал установок") { _, _ -> installJournalDialog() }
            .setNegativeButton("Закрыть", null)
            .show()
    }

    private fun catalogLabel(app: CatalogApp, installed: String?): String {
        val state = when {
            installed.isNullOrBlank() -> "не установлено"
            installed == app.version -> "установлено"
            else -> "на ГУ $installed"
        }
        return app.name + "\n" + listOfNotNull(
            app.version.takeIf { it.isNotBlank() }?.let { "v$it" },
            state,
            app.desc.takeIf { it.isNotBlank() }
        ).joinToString(" · ")
    }

    /** Последние 20 строк журнала установок: пакет, версия, источник, результат. */
    private fun installJournalDialog() {
        val lines = InstallJournal.recent(this, 20)
        val body = if (lines.isEmpty()) "Журнал пуст" else lines.joinToString("\n")
        val tv = android.widget.TextView(this).apply {
            text = body
            textSize = 11f
            setTextIsSelectable(true)
            typeface = android.graphics.Typeface.MONOSPACE
            val pad = (12 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
        }
        AlertDialog.Builder(this)
            .setTitle("Журнал установок")
            .setView(android.widget.ScrollView(this).apply { addView(tv) })
            .setPositiveButton("Закрыть", null)
            .setNeutralButton("Очистить") { _, _ ->
                InstallJournal.clear(this)
                toast("Журнал установок очищен")
            }
            .show()
    }

    /**
     * Автозапуск: multi-choice по приложениям с экраном запуска (кроме самого EvoDeck).
     * «Запустить сейчас» сохраняет выбор и сразу дёргает `Autostart.apply` через ADB.
     */
    private fun autostartDialog() {
        val pm = packageManager
        val own = packageName
        val apps = pm.getInstalledApplications(0)
            .asSequence()
            .filter { it.packageName != own && pm.getLaunchIntentForPackage(it.packageName) != null }
            .map { AppEntry(it.packageName, pm.getApplicationLabel(it).toString(), it) }
            .sortedBy { it.label.lowercase(Locale.getDefault()) }
            .toList()
        if (apps.isEmpty()) { toast("Нет приложений с экраном запуска"); return }
        val saved = Autostart.list(this).toSet()
        Journal.line("autostart: открыт список, сохранено ${Autostart.describe(saved.toList())}")
        val checked = BooleanArray(apps.size) { apps[it].pkg in saved }
        fun picked() = apps.filterIndexed { i, _ -> checked[i] }.map { it.pkg }

        AlertDialog.Builder(this)
            .setTitle("Автозапуск приложений" + if (saved.isEmpty()) "" else " · выбрано ${saved.size}")
            .setMultiChoiceItems(apps.map { it.label }.toTypedArray(), checked) { _, i, v -> checked[i] = v }
            .setPositiveButton("Сохранить") { _, _ ->
                val raw = picked()
                val list = Autostart.normalize(raw)
                if (!Autostart.set(this, list)) {
                    toast("Автозапуск: список не сохранился")
                    return@setPositiveButton
                }
                val note = if (raw.size > list.size) " (лимит ${Autostart.MAX})" else ""
                toast("Автозапуск: ${list.size} ${plural(list.size, "приложение", "приложения", "приложений")}$note")
            }
            .setNeutralButton("Запустить сейчас") { _, _ ->
                val list = Autostart.normalize(picked())
                Autostart.set(this, list)
                if (list.isEmpty()) toast("Список автозапуска пуст") else runAutostartNow()
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun runAutostartNow() {
        toast("Запускаю автозапуск…")
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching { Autostart.apply(adbShell.ensureAdb(), this@DashboardActivity) }
            }
            res.onFailure { Journal.err("Автозапуск", it); toast("Автозапуск: ${it.message}") }
                .onSuccess { toast("Автозапуск: ${Autostart.summary(it)}") }
        }
    }

    private fun catalogAppDialog(app: CatalogApp) {
        val installed = CatalogClient.installedVersion(this, app.pkg)
        val meta = listOfNotNull(
            app.version.takeIf { it.isNotBlank() }?.let { "Версия $it" },
            app.company.takeIf { it.isNotBlank() },
            app.updated.takeIf { it.isNotBlank() }?.let { "обновлено $it" },
            when {
                app.pkg.isBlank() -> null
                installed.isNullOrBlank() -> "не установлено"
                installed == app.version -> "установлено"
                else -> "на ГУ $installed"
            }
        ).joinToString(" · ")
        val body = buildString {
            append(meta)
            val about = app.about.ifBlank { app.desc }
            if (about.isNotBlank()) append("\n\n").append(about)
            if (app.whatsNew.isNotBlank()) append("\n\nЧто нового:\n").append(app.whatsNew)
        }.trim()
        val shown = if (body.length > 1800) body.take(1800).trimEnd() + "…" else body
        val builder = AlertDialog.Builder(this)
            .setTitle(app.name.ifBlank { app.pkg })
            .setMessage(shown)
            .setNegativeButton("Закрыть", null)
        if (!installed.isNullOrBlank() && app.pkg.isNotBlank()) {
            builder.setNeutralButton("Открыть") { _, _ -> launchPkg(app.pkg) }
        }
        builder.setPositiveButton(if (installed.isNullOrBlank()) "Скачать и установить" else "Обновить") { _, _ ->
            val safe = "${app.pkg}-${app.version}".replace(Regex("[^A-Za-z0-9._-]"), "_")
                .ifBlank { "catalog" }
            downloadAndInstall(app.url, safe, pkg = app.pkg, version = app.version)
        }
        builder.show()
    }

    private fun pickApp(
        includeSystem: Boolean = false,
        includeOwn: Boolean = false,
        onPick: (String) -> Unit
    ) {
        val pm = packageManager
        val apps = pm.getInstalledApplications(0)
            .asSequence()
            .filter { ai ->
                val sys = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                val own = ai.packageName.startsWith("com.evolute.")
                val launch = pm.getLaunchIntentForPackage(ai.packageName) != null
                (includeSystem || (!sys && launch)) && (includeOwn || !own)
            }
            .map { AppEntry(it.packageName, pm.getApplicationLabel(it).toString(), it) }
            .sortedBy { it.label.lowercase(Locale.getDefault()) }
            .toList()
        if (apps.isEmpty()) { toast("Нет приложений для выбора"); return }
        val adapter = AppPickerAdapter(this, pm, apps)
        AlertDialog.Builder(this)
            .setTitle("Выберите приложение")
            .setAdapter(adapter) { _, i -> onPick(apps[i].pkg) }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private data class AppEntry(val pkg: String, val label: String, val info: ApplicationInfo)

    /** Список приложений с иконками: используется бэкапом и выдачей разрешений. */
    private class AppPickerAdapter(
        private val activity: DashboardActivity,
        private val pm: PackageManager,
        private val apps: List<AppEntry>
    ) : BaseAdapter() {

        private val icons = HashMap<String, Drawable?>()
        private val density = activity.resources.displayMetrics.density

        private fun dp(value: Int) = (value * density).toInt()

        override fun getCount(): Int = apps.size
        override fun getItem(position: Int): AppEntry = apps[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val row: LinearLayout
            val icon: ImageView
            val title: TextView
            val sub: TextView
            if (convertView == null) {
                row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(20), dp(10), dp(20), dp(10))
                    minimumHeight = dp(64)
                }
                icon = ImageView(activity).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(42), dp(42))
                    scaleType = ImageView.ScaleType.FIT_CENTER
                }
                val column = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    setPadding(dp(14), 0, 0, 0)
                }
                title = TextView(activity).apply {
                    setTextAppearance(android.R.style.TextAppearance_Medium)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                sub = TextView(activity).apply {
                    setTextAppearance(android.R.style.TextAppearance_Small)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                column.addView(title)
                column.addView(sub)
                row.addView(icon)
                row.addView(column)
                row.tag = Triple(icon, title, sub)
            } else {
                row = convertView as LinearLayout
                @Suppress("UNCHECKED_CAST")
                val views = row.tag as Triple<ImageView, TextView, TextView>
                icon = views.first
                title = views.second
                sub = views.third
            }
            val app = apps[position]
            val drawable = icons.getOrPut(app.pkg) {
                runCatching { pm.getApplicationIcon(app.info) }.getOrNull()
            } ?: activity.getDrawable(android.R.drawable.sym_def_app_icon)
            icon.setImageDrawable(drawable)
            title.text = app.label
            sub.text = app.pkg
            return row
        }
    }

    private fun runApplyAction(feature: Feature, script: String, vararg args: String) {
        toast("${feature.title}: …")
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    CapabilityExecutor.runAction(this@DashboardActivity, feature) {
                        Applier.applyScript(this@DashboardActivity, script, *args)
                    }
                }
            }
            res.onSuccess { out -> toast("${feature.title}: ${out.lines().lastOrNull { it.isNotBlank() }?.take(140) ?: "нет ответа"}") }
                .onFailure { Journal.err(feature.title, it); toast("${feature.title}: ${it.message}") }
        }
    }

    private fun runShell(feature: Feature, cmd: String) {
        toast("${feature.title}: выполняю…")
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    CapabilityExecutor.runAction(this@DashboardActivity, feature) {
                        Applier.shell(this@DashboardActivity, cmd)
                    }
                }
            }
            res.onSuccess { toast("${feature.title}: ${it.trim().take(140).ifBlank { "нет ответа" }}") }
                .onFailure { Journal.err(feature.title, it); toast("${feature.title}: ${it.message}") }
        }
    }

    private fun pickApk() {
        // Конфиг установщика нужен сторонним установщикам; путь установки (evod)
        // работает и без него, но обновим заодно.
        com.evolute.evodeck.core.InstallAllowBridge.ensureAsync(applicationContext, "pick_apk")
        // Встроенный файловый менеджер: системный OPEN_DOCUMENT на этом ГУ открывает
        // альбом/галерею, а не файлы. Пикер работает через root-shell (RootFs).
        startActivityForResult(
            FilesActivity.intent(this, FilesActivity.MODE_PICK_APK),
            REQ_APK_FILES
        )
    }

    private fun pickBackupDir() {
        startActivityForResult(
            FilesActivity.intent(this, FilesActivity.MODE_PICK_DIR, backupDir().ifBlank { null }),
            REQ_BACKUP_DIR
        )
    }

    /** Папка для поиска `manifest.txt`: стартуем из той же папки бэкапа. */
    private fun pickRestoreDir() {
        startActivityForResult(
            FilesActivity.intent(this, FilesActivity.MODE_PICK_DIR, backupDir().ifBlank { null }),
            REQ_RESTORE_DIR
        )
    }

    private fun backupDir(): String = prefs.getString("backup_dir", "").orEmpty()

    private fun saveBackupDir(path: String) {
        prefs.edit().putString("backup_dir", path).apply()
        Journal.line("backup dir: $path")
        toast("Папка бэкапа: $path")
    }

    private fun installByPath(path: String, expectedSha: String? = null, expectedPkg: String? = null) {
        toast("Читаю ${path.substringAfterLast('/')}…")
        lifecycleScope.launch {
            val prepared = withContext(Dispatchers.IO) {
                runCatching {
                    val f = adbShell.copyForInspection(path)
                        ?: throw IOException("не удалось прочитать APK")
                    val info = com.evolute.evodeck.core.InstallVerifier.inspectLocal(this@DashboardActivity, f)
                        ?: throw IOException("APK не разбирается")
                    // sha256 из манифеста — целостность, но проверяем именно ту копию,
                    // которую будем ставить (иначе TOCTOU между verify и установкой).
                    if (!expectedSha.isNullOrBlank() &&
                        !info.sha256.equals(expectedSha, ignoreCase = true)
                    ) {
                        f.delete()
                        throw IOException("sha256 копии не совпал с манифестом")
                    }
                    if (!expectedPkg.isNullOrBlank() && info.pkg != expectedPkg) {
                        f.delete()
                        throw IOException("пакет ${info.pkg} не совпадает с ${expectedPkg}")
                    }
                    PendingInstall(
                        f,
                        info,
                        "Флешка: ${path.substringAfterLast('/')}",
                        true,
                        "file:$path"
                    )
                }
            }
            prepared.onSuccess { pendingInstall = it }
                .onFailure { toast("APK: ${it.message}") }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        when (requestCode) {
            REQ_APK_FILES -> data?.getStringExtra(FilesActivity.EXTRA_PATH)?.let { installByPath(it) }
            REQ_BACKUP_DIR -> data?.getStringExtra(FilesActivity.EXTRA_PATH)?.let { saveBackupDir(it) }
            REQ_RESTORE_DIR -> data?.getStringExtra(FilesActivity.EXTRA_PATH)?.let { restoreBackupFromDir(it) }
            REQ_APK -> {
                val uri = data?.data ?: return
                lifecycleScope.launch {
                    val file = withContext(Dispatchers.IO) { runCatching { copyUriToFile(uri) }.getOrNull() }
                    if (file == null) toast("Не удалось прочитать APK") else confirmInstall(file, file.name, true)
                }
            }
        }
    }

    private fun copyUriToFile(uri: Uri): File {
        val raw = queryName(uri)?.takeIf { it.endsWith(".apk", ignoreCase = true) } ?: "install.apk"
        val safe = raw.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80)
        val file = File(cacheDir, safe)
        if (!file.canonicalPath.startsWith(cacheDir.canonicalPath)) throw IOException("недопустимое имя файла")
        contentResolver.openInputStream(uri)?.use { input ->
            file.outputStream().use { output -> input.copyTo(output) }
        } ?: throw IOException("openInputStream failed")
        return file
    }

    private fun queryName(uri: Uri): String? {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) return c.getString(idx)
            }
        }
        return null
    }

    private fun confirmInstall(file: File, source: String, temp: Boolean, origin: String = "") {
        lifecycleScope.launch {
            val info = withContext(Dispatchers.IO) {
                com.evolute.evodeck.core.InstallVerifier.inspectLocal(this@DashboardActivity, file)
            }
            pendingInstall = PendingInstall(file, info, source, temp, origin)
        }
    }

    private fun doInstall(p: PendingInstall) {
        val file = p.file
        toast("Устанавливаю ${file.name}…")
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) { runCatching { adbShell.installApk(file) } }
            if (p.temp) runCatching { file.delete() }
            val message = res.fold(
                { it.trim().take(140) },
                { it.message ?: "установка не удалась" }
            )
            // Журнал установок: пакет и версия — из разобранного APK, источник — машиночитаемый.
            val info = p.info
            withContext(Dispatchers.IO) {
                InstallJournal.record(
                    this@DashboardActivity,
                    info?.pkg.orEmpty(),
                    info?.versionName.orEmpty(),
                    p.origin.ifBlank { p.source },
                    res.isSuccess,
                    message
                )
            }
            res.onSuccess { toast("Установка: ${it.trim().take(140)}") }
                .onFailure { toast("Установка: ${it.message}") }
        }
    }

    private fun launchPkg(pkg: String) {
        val i = packageManager.getLaunchIntentForPackage(pkg)
        if (i == null) { toast("Не установлено: $pkg"); return }
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { startActivity(i) }.onFailure { toast("Не удалось открыть: ${it.message}") }
    }

    private fun installFromExtras(name: String) {
        toast("Скачиваю $name с сервера EvoDeck…")
        lifecycleScope.launch {
            val file = withContext(Dispatchers.IO) {
                runCatching {
                    val item = com.evolute.evodeck.core.ExtrasClient.find(name)
                        ?: throw IOException("нет в каталоге сервера")
                    val dst = File(cacheDir, "${name}-${item.versionName}.apk")
                    com.evolute.evodeck.core.ExtrasClient.download(item, dst)
                    dst
                }
            }
            file.onSuccess { confirmInstall(it, "Сервер: $name", true) }
                .onFailure { toast("$name: ${it.message}") }
        }
    }

    private fun downloadAndInstall(
        url: String,
        label: String,
        expectedMd5: String? = null,
        pkg: String = "",
        version: String = ""
    ) {
        toast("Скачиваю $label…")
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    val dst = File(cacheDir, "$label.apk")
                    download(url, dst)
                    if (expectedMd5 != null) {
                        val actual = com.evolute.evodeck.core.InstallVerifier.md5(dst)
                        if (!actual.equals(expectedMd5, ignoreCase = true)) {
                            dst.delete()
                            throw IOException("md5 не совпал: $actual")
                        }
                    }
                    dst
                }
            }
            res.onSuccess {
                confirmInstall(it, "Загрузка: $label", true, origin = "catalog:$url")
            }
            val error = res.exceptionOrNull()
            if (error != null) {
                // Неудачное скачивание тоже важно: иначе в журнале «дыра» между
                // нажатием «Обновить» и результатом.
                withContext(Dispatchers.IO) {
                    InstallJournal.record(
                        this@DashboardActivity, pkg, version, "catalog:$url", false,
                        error.message ?: "не удалось скачать"
                    )
                }
                toast("Не удалось скачать $label")
            }
        }
    }

    private fun download(url: String, dst: File) {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000; conn.readTimeout = 60_000
        try {
            if (conn.responseCode !in 200..299) throw IOException("HTTP ${conn.responseCode}")
            conn.inputStream.use { input -> dst.outputStream().use { output -> input.copyTo(output) } }
        } finally { conn.disconnect() }
    }

    /**
     * Выдача/отзыв разрешений: план строится по манифесту пакета, результат
     * проверяется повторным снимком PackageManager/appops, а не текстом команд.
     * `force-stop`/`monkey`/`deviceidle` — только по явным флажкам.
     */
    private fun permissionDialog(feature: Feature, pkg: String) {
        toast("${feature.title}: читаю план…")
        lifecycleScope.launch {
            val plan = withContext(Dispatchers.IO) {
                runCatching { PermissionManager.plan(this@DashboardActivity, pkg) }.getOrNull()
            }
            if (plan == null) {
                toast("Не удалось прочитать разрешения $pkg")
                return@launch
            }
            val runtime = plan.count { it.kind == PermissionManager.Kind.RUNTIME }
            val ops = plan.count { it.kind == PermissionManager.Kind.APPOP }
            val skipped = plan.count { it.state == PermissionManager.State.SKIPPED }
            val pad = (24 * resources.displayMetrics.density).toInt()
            val keep = CheckBox(this@DashboardActivity).apply {
                text = "Не усыплять (deviceidle whitelist)"
                isChecked = false
            }
            val restart = CheckBox(this@DashboardActivity).apply {
                text = "Перезапустить приложение после выдачи"
                isChecked = false
            }
            val info = TextView(this@DashboardActivity).apply {
                text = buildString {
                    append("Пакет: ").append(pkg).append('\n')
                    append("Разрешений: ").append(runtime)
                    append(", спец-доступов: ").append(ops).append('\n')
                    if (skipped > 0) append("Не запрашивает / нет на Android: ").append(skipped).append('\n')
                    append("\n«Отозвать» вернёт состояние до выдачи (по снимку).")
                }
            }
            val box = LinearLayout(this@DashboardActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(pad, pad / 2, pad, 0)
                addView(info)
                addView(keep)
                addView(restart)
            }
            AlertDialog.Builder(this@DashboardActivity)
                .setTitle("Разрешения: $pkg")
                .setView(ScrollView(this@DashboardActivity).apply { addView(box) })
                .setPositiveButton("Выдать") { _, _ ->
                    runPermissionGrant(pkg, keep.isChecked, restart.isChecked)
                }
                .setNeutralButton("Отозвать") { _, _ ->
                    confirm(
                        "Отозвать разрешения?",
                        "Вернуть состояние, которое было до выдачи EvoDeck (по сохранённому снимку)."
                    ) { runPermissionRevoke(pkg) }
                }
                .setNegativeButton("Отмена", null)
                .show()
        }
    }

    /** Выдача/отзыв уже идёт: повторное нажатие не запускает вторую волну команд. */
    @Volatile private var permBusy = false

    private fun runPermissionGrant(pkg: String, keepAwake: Boolean, restart: Boolean) {
        if (permBusy) { toast("Разрешения: выдача уже идёт…"); return }
        permBusy = true
        toast("Выдаю разрешения: $pkg…")
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    val adb = adbShell.ensureAdb()
                    PermissionManager.grant(this@DashboardActivity, adb, pkg, keepAwake, restart) { step ->
                        runOnUiThread { toast("Разрешения $pkg: $step") }
                    }
                }
            }
            permBusy = false
            res.onSuccess { showPermissionReport(it, "Выдача") }
                .onFailure { Journal.err("Разрешения", it); toast("Разрешения $pkg: ${it.message}") }
        }
    }

    private fun runPermissionRevoke(pkg: String) {
        if (permBusy) { toast("Разрешения: операция уже идёт…"); return }
        permBusy = true
        toast("Отзываю разрешения: $pkg…")
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    val adb = adbShell.ensureAdb()
                    PermissionManager.revoke(this@DashboardActivity, adb, pkg)
                }
            }
            permBusy = false
            res.onSuccess { showPermissionReport(it, "Отзыв") }
                .onFailure { Journal.err("Разрешения", it); toast("Разрешения $pkg: ${it.message}") }
        }
    }

    private fun showPermissionReport(report: PermissionManager.Report, action: String) {
        val lines = buildString {
            append(report.summary()).append("\n\n")
            report.items.forEach { item ->
                val mark = when (item.state) {
                    PermissionManager.State.GRANTED -> "✓"
                    PermissionManager.State.DENIED -> "✗"
                    PermissionManager.State.SKIPPED -> "–"
                    PermissionManager.State.UNKNOWN -> "?"
                }
                append(mark).append(' ').append(item.title)
                if (item.detail.isNotBlank()) append(" — ").append(item.detail.take(120))
                append('\n')
            }
            if (action == "Выдача") {
                com.evolute.evodeck.core.perm.PermExec.overlayHint(report)?.let { append('\n').append(it) }
            }
        }
        AlertDialog.Builder(this)
            .setTitle("$action: ${report.summary()}")
            .setMessage(lines.take(4000))
            .setPositiveButton("OK", null)
            .show()
        // Итог одной строкой + только проблемные пункты (без спама по каждому разрешению).
        val head = PermissionManager.journalLine(action.lowercase(), report)
        Journal.line(head)
        report.items.filter {
            it.state == PermissionManager.State.UNKNOWN ||
                (action == "Выдача" && it.state == PermissionManager.State.DENIED)
        }.take(10).forEach { Journal.line("  ✗ ${it.key}: ${it.detail.take(120)}") }
        Toast.makeText(this, head, Toast.LENGTH_LONG).show()
    }

    /** Пакет диагностики уходит на сервер: сначала явно предупреждаем, что в нём. */
    private fun collectLogs(feature: Feature) {
        AlertDialog.Builder(this)
            .setTitle(feature.title)
            .setMessage(
                "На сервер логов EvoDeck будут отправлены: системный журнал (logcat, dmesg), " +
                    "список окон, журнал загрузок и снимок экрана. В них могут быть названия " +
                    "приложений, адреса и уведомления. VIN и серийный номер в тексте заменяются случайным кодом.\n\nОтправить?"
            )
            .setPositiveButton("Отправить") { _, _ -> collectLogsConfirmed(feature) }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun collectLogsConfirmed(feature: Feature) {
        if (!com.evolute.evodeck.core.LogConfig.ENABLED) { toast("Сервер логов в этой сборке не задан"); return }
        if (logsSending) { toast("Логи уже отправляются…"); return }
        logsSending = true
        toast("${feature.title}: собираю bundle…")
        lifecycleScope.launch {
            try {
                val res = withContext(Dispatchers.IO) {
                    val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                    com.evolute.evodeck.core.DiagJob.run(diagWorkDir(stamp)) { dir ->
                        val files = collectDiagFiles(dir, stamp)
                        LogUploader.uploadFiles(
                            com.evolute.evodeck.core.InstallId.get(filesDir), "diag", files, "black-screen bundle"
                        )
                        files.size
                    }
                }
                res.onSuccess { toast("Диагностика: $it файл(а) → сервер ok") }
                    .onFailure {
                        Journal.err("Диагностика", it)
                        toast("Диагностика не отправлена: ${(it.message ?: it.javaClass.simpleName).take(160)}")
                    }
            } finally {
                logsSending = false
            }
        }
    }

    /** Текст «чёрного экрана» (обезличенный) и снимок экрана в [dir]. */
    private fun collectDiagFiles(dir: File, stamp: String): List<File> {
        val masked = com.evolute.evodeck.core.InstallId.get(filesDir)
        val diag = com.evolute.evodeck.core.DiagAdb(this)
        val ids = vehicleIds(diag)
            ?: throw java.io.IOException("VIN/серийник не прочитаны, маскировать нечем: ${diag.lost ?: "ADB ответил не полностью"}")
        val out = ArrayList<File>()
        // Снимок — первым: экран ещё тот, на который жалуются, а его яркость нужна сводке.
        val (png, shot) = screenShot(diag)
        val txt = buildString {
            fun sec(title: String, cmd: String) {
                append("\n===== ").append(title).append(" =====\n")
                append(diag.sure(cmd, 30_000L).plain())
                append("\n")
            }
            sec("power", "dumpsys power | grep -iE 'mWakefulness|mScreenOn|brightness'")
            sec("display", "dumpsys display | grep -iE 'mScreenState|mState=|Brightness'")
            append("\n===== screenshot =====\n").append(shot).append("\n")
            sec("backlight", com.evolute.evodeck.core.DeviceDiag.backlightCmd())
            sec("windows", "dumpsys window windows | grep -E 'Window #|mAttrs=|isOnScreen|mHasSurface|isReadyForDisplay'")
            sec("a11y", com.evolute.evodeck.core.BinderCmd.line("settings get secure enabled_accessibility_services"))
            sec("dimmer", com.evolute.evodeck.core.BinderCmd.line("pm list packages") + " | grep -i dimmer")
            sec("logcat", "logcat -d -t 2000")
            sec("boots", "cat /data/data/com.evolute.evodeck/files/boots.log 2>/dev/null")
            sec("boot_reason", "getprop ro.boot.bootreason; getprop ro.boot.boot_reason")
            sec("dmesg", "dmesg | tail -300")
            sec("pstore", "ls -l /sys/fs/pstore 2>/dev/null; cat /sys/fs/pstore/console-ramoops* 2>/dev/null | tail -200")
            sec("tombstones", "ls -lt /data/tombstones 2>/dev/null | head -10")
            sec("boot_events", "logcat -b events -d | grep -iE 'boot|reboot|watchdog' | tail -100")
        }
        out += com.evolute.evodeck.core.DiagBundle.writeText(dir, "evodeck-diag-$stamp.txt", txt, ids, masked)
        if (png != null) out += File(dir, "evodeck-screen-$stamp.png").apply { writeBytes(png) }
        return out
    }

    /** Снимок экрана и строка о его яркости. Без снимка пакет всё равно полезен: причина — в той же строке. */
    private fun screenShot(diag: com.evolute.evodeck.core.DiagAdb): Pair<ByteArray?, String> = try {
        val (b64, how) = com.evolute.evodeck.core.DeviceDiag.shotAnswer(diag.sure(com.evolute.evodeck.core.DeviceDiag.shotCmd(), 40_000L))
        val png = b64?.let { android.util.Base64.decode(it, android.util.Base64.DEFAULT) }
        val bmp = png?.let {
            android.graphics.BitmapFactory.decodeByteArray(it, 0, it.size, android.graphics.BitmapFactory.Options().apply { inSampleSize = 8 })
        }
        val line = if (bmp == null) com.evolute.evodeck.core.ScreenDiag.shotLine(null, if (png == null) how else "PNG не читается: $how")
        else {
            val px = IntArray(bmp.width * bmp.height)
            bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
            // Снят, а на сервере файла нет — потерян при отправке: размер остаётся в тексте.
            "$how\n" + com.evolute.evodeck.core.ScreenDiag.shotLine(com.evolute.evodeck.core.ScreenDiag.shot(px, bmp.width, bmp.height))
        }
        if (bmp == null) Journal.line("Диагностика: снимка экрана нет — $how")
        png to line
    } catch (e: Exception) {
        Journal.err("Диагностика: снимок экрана", e)
        null to com.evolute.evodeck.core.ScreenDiag.shotLine(null, e.message ?: e.javaClass.simpleName)
    } finally {
        // Снимок удаляется с машины при любом исходе: /data/local/tmp читают все с ADB.
        diag.sure("rm -f ${com.evolute.evodeck.core.DeviceDiag.SHOT_FILE} 2>/dev/null", 8_000L)
    }

    /** Координаты карточки погоды (Open-Meteo, без ключа). */
    private fun tripUploadDialog() {
        val s = com.evolute.evodeck.core.TripUploadStore.load(this)
        val pad = (20 * resources.displayMetrics.density).toInt()
        val url = EditText(this).apply {
            hint = com.evolute.evodeck.core.TripUploadSettings.URL_HINT
            setText(s.url)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        val header = EditText(this).apply {
            hint = "X-Api-Key"
            setText(s.authHeader)
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val value = EditText(this).apply {
            hint = "токен / ключ (можно пусто)"
            setText(s.authValue)
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val enabled = android.widget.CheckBox(this).apply {
            text = "Загружать статистику на сервер"
            isChecked = s.enabled
        }
        val pending = com.evolute.evodeck.core.TripUploader.pending(this, s).size
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(android.widget.TextView(this@DashboardActivity).apply {
                text = "CSV и .stats поездок всегда пишутся локально (до 100 файлов). " +
                    "Когда сервер доступен, файлы отправляются POST multipart/form-data. " +
                    "Ожидают отправки: $pending."
            })
            addView(enabled)
            addView(android.widget.TextView(this@DashboardActivity).apply { text = "Адрес сервера (http/https)" })
            addView(url)
            addView(android.widget.TextView(this@DashboardActivity).apply { text = "Заголовок авторизации" })
            addView(header)
            addView(android.widget.TextView(this@DashboardActivity).apply { text = "Значение заголовка" })
            addView(value)
        }
        AlertDialog.Builder(this)
            .setTitle("Загрузка статистики на сервер")
            .setView(box)
            .setPositiveButton("Сохранить") { _, _ ->
                val u = url.text.toString().trim()
                if (!com.evolute.evodeck.core.TripUploadStore.validUrl(u)) {
                    toast("Сервер: нужен https:// адрес")
                    return@setPositiveButton
                }
                com.evolute.evodeck.core.TripUploadStore.save(
                    this,
                    com.evolute.evodeck.core.TripUploadSettings(
                        enabled = enabled.isChecked,
                        url = u,
                        authHeader = header.text.toString().trim(),
                        authValue = value.text.toString().trim()
                    )
                )
                toast("Статистика: сервер сохранён")
            }
            .setNeutralButton("Отправить сейчас") { _, _ ->
                val u = url.text.toString().trim()
                if (!com.evolute.evodeck.core.TripUploadStore.validUrl(u)) {
                    toast("Сервер: нужен https:// адрес")
                    return@setNeutralButton
                }
                com.evolute.evodeck.core.TripUploadStore.save(
                    this,
                    com.evolute.evodeck.core.TripUploadSettings(
                        enabled = enabled.isChecked,
                        url = u,
                        authHeader = header.text.toString().trim(),
                        authValue = value.text.toString().trim()
                    )
                )
                thread {
                    val n = com.evolute.evodeck.core.TripUploader.flushPending(applicationContext, 10)
                    runOnUiThread { toast("Статистика: отправлено $n") }
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun weatherLocationDialog() {
        val pad = (20 * resources.displayMetrics.density).toInt()
        val lat = EditText(this).apply {
            hint = "55.75"
            setText(WeatherClient.lat(this@DashboardActivity).toString())
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or
                InputType.TYPE_NUMBER_FLAG_SIGNED
        }
        val lon = EditText(this).apply {
            hint = "37.62"
            setText(WeatherClient.lon(this@DashboardActivity).toString())
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or
                InputType.TYPE_NUMBER_FLAG_SIGNED
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(android.widget.TextView(this@DashboardActivity).apply {
                text = "Широта и долгота для Open-Meteo. По умолчанию Москва."
            })
            addView(lat)
            addView(lon)
        }
        AlertDialog.Builder(this)
            .setTitle("Погода: координаты")
            .setView(box)
            .setPositiveButton("Сохранить") { _, _ ->
                val la = lat.text.toString().trim().replace(',', '.').toDoubleOrNull()
                val lo = lon.text.toString().trim().replace(',', '.').toDoubleOrNull()
                if (la == null || lo == null) {
                    toast("Погода: нужны числа")
                } else {
                    WeatherClient.setLocation(this, la, lo)
                    toast("Погода: ${"%.2f".format(la)}, ${"%.2f".format(lo)}")
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    /** Выбор любого установленного приложения (включая системные) для сохранения его APK. */
    private fun appBackupDialog() {
        val dir = backupDir()
        val items = arrayOf(
            "Бэкап приложения…",
            "Восстановить из бэкапа…",
            if (dir.isBlank()) "Выбрать папку на флешке…" else "Папка: $dir (изменить)",
            if (dir.isBlank()) "Папка: авто (USB или Download)" else "Сбросить папку (авто)"
        )
        AlertDialog.Builder(this)
            .setTitle("Бэкап приложений")
            .setItems(items) { _, i ->
                when (i) {
                    0 -> pickApp(includeSystem = true, includeOwn = true) { pkg -> backupApp(pkg) }
                    1 -> pickRestoreDir()
                    2 -> pickBackupDir()
                    else -> {
                        prefs.edit().remove("backup_dir").apply()
                        toast("Папка бэкапа: авто (USB или Download)")
                    }
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    /**
     * Сохраняет APK приложения (base + split) на USB-накопитель, а если его нет —
     * во внутреннюю память. Каждый файл проверяется по sha256, рядом кладётся manifest.
     */
    private fun backupApp(pkg: String) {
        val label = runCatching {
            packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
        }.getOrDefault(pkg)
        toast("Бэкап $label…")
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    val adb = adbShell.adb()
                    val paths = adb.binderShell("pm path ${sh(pkg)}").output.lineSequence()
                        .map { it.trim().removePrefix("package:") }
                        .filter { it.endsWith(".apk", ignoreCase = true) }
                        .toList()
                    if (paths.isEmpty()) throw IOException("Android не вернул путь к APK")

                    val version = runCatching {
                        packageManager.getPackageInfo(pkg, 0).versionName
                    }.getOrNull() ?: "?"
                    val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                    val safe = pkg.replace(Regex("[^A-Za-z0-9._-]"), "_")

                    // Папка из настроек, иначе прежний автовыбор: USB, затем Download.
                    val preferred = backupDir()
                    val root = if (preferred.isNotBlank()) {
                        preferred.trimEnd('/')
                    } else {
                        val usb = adb.shell(
                            "for d in /storage/* /mnt/media_rw/*; do " +
                                "case \"\$d\" in */emulated|*/self) continue;; esac; " +
                                "[ -d \"\$d\" ] && [ -w \"\$d\" ] && { echo \"\$d\"; break; }; done"
                        ).output.trim().lineSequence().firstOrNull { it.startsWith("/") }.orEmpty()
                        if (usb.isNotBlank()) "$usb/evodeck-backup" else "/sdcard/Download/EvoDeck/backup"
                    }
                    val dir = "$root/$safe-$stamp"
                    adb.shell("mkdir -p ${sh(dir)}")
                    if (adb.shell("test -d ${sh(dir)} && echo ok").output.trim() != "ok") {
                        throw IOException(
                            if (preferred.isNotBlank()) "папка бэкапа недоступна: $root (выберите другую)"
                            else "не удалось создать $dir"
                        )
                    }

                    val manifest = StringBuilder()
                    manifest.appendLine("package=$pkg")
                    manifest.appendLine("label=$label")
                    manifest.appendLine("version=$version")
                    manifest.appendLine("created=$stamp")
                    for (src in paths) {
                        val name = src.substringAfterLast('/')
                        adb.shell("cp -f ${sh(src)} ${sh("$dir/$name")}")
                        val expected = remoteSha256(adb, src)
                        val actual = remoteSha256(adb, "$dir/$name")
                        if (expected.isNotBlank() && actual != expected) {
                            throw IOException("копия $name повреждена (sha256)")
                        }
                        manifest.appendLine("apk=$name sha256=$actual")
                    }
                    adb.shell("printf '%s' ${sh(manifest.toString())} > ${sh("$dir/manifest.txt")}")
                    dir
                }
            }
            res.onSuccess { path ->
                Journal.line("backup: $pkg -> $path")
                toast("Бэкап готов: $path")
            }.onFailure {
                Journal.err("Бэкап приложения", it)
                toast("Бэкап: ${it.message}")
            }
        }
    }

    private fun remoteSha256(adb: com.evolute.evodeck.core.Adb, path: String): String =
        adb.shell("sha256sum ${sh(path)} 2>/dev/null").output.substringBefore(' ').trim()

    /** Ищет `manifest.txt` в выбранной папке и на уровень выше, затем читает манифесты. */
    private fun restoreBackupFromDir(dir: String) {
        toast("Ищу бэкапы…")
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    val adb = adbShell.adb()
                    val clean = dir.trimEnd('/')
                    val dirs = buildList {
                        add(clean)
                        val up = clean.substringBeforeLast('/', "")
                        if (up.isNotBlank()) add(up)
                    }
                    dirs.flatMap { base ->
                        runCatching { BackupManifest.manifests(adb, base) }.getOrDefault(emptyList())
                    }.distinct()
                        .mapNotNull { BackupManifest.load(adb, it) }
                }
            }
            res.onFailure { Journal.err("Поиск бэкапов", it); toast("Бэкап: ${it.message}") }
            val backups = res.getOrNull().orEmpty()
            if (backups.isEmpty()) { toast("В папке и рядом нет manifest.txt"); return@launch }
            val labels = backups.map { b ->
                "${b.label.ifBlank { b.pkg }} · v${b.version.ifBlank { "?" }} · ${b.created.ifBlank { "?" }}" +
                    "\n${b.pkg} · APK: ${b.apks.size}"
            }.toTypedArray()
            AlertDialog.Builder(this@DashboardActivity)
                .setTitle("Восстановить из бэкапа")
                .setItems(labels) { _, i -> restoreBackup(backups[i]) }
                .setNegativeButton("Отмена", null)
                .show()
        }
    }

    /**
     * Восстановление: сверяет sha256 всех APK с манифестом (только чтение) и при
     * совпадении ставит base APK через общий путь `installByPath`. Split-APK в v1
     * не устанавливаются, но показываются как проверенные.
     */
    private fun restoreBackup(backup: Backup) {
        toast("Проверяю ${backup.label.ifBlank { backup.pkg }}…")
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    val adb = adbShell.adb()
                    val checks = BackupManifest.verify(adb, backup.dir, backup)
                    val base = backup.baseApk() ?: throw IOException("в манифесте нет APK")
                    checks to base
                }
            }
            res.onFailure { Journal.err("Проверка бэкапа", it); toast("Бэкап: ${it.message}") }
            val (checks, base) = res.getOrNull() ?: return@launch
            val bad = checks.filter { !it.ok }
            if (bad.isNotEmpty()) {
                AlertDialog.Builder(this@DashboardActivity)
                    .setTitle("Проверка не пройдена")
                    .setMessage(
                        "sha256 не совпал, установка отменена:\n\n" + bad.joinToString("\n") {
                            "${it.name}\n  ждали ${it.expected.take(16).ifBlank { "—" }}…\n" +
                                "  получили ${it.actual.take(16).ifBlank { "файл не читается" }}…"
                        }
                    )
                    .setNegativeButton("Закрыть", null)
                    .show()
                return@launch
            }
            val splits = backup.apks.size - 1
            val body = buildString {
                append("${backup.label.ifBlank { backup.pkg }} v${backup.version.ifBlank { "?" }}\n\n")
                append("sha256 совпал: ${checks.size} из ${checks.size} APK.\n")
                if (splits > 0) append("Split-APK ($splits) проверены, но в v1 не устанавливаются.\n")
                append("Установим base: ${base.name}")
            }
            confirm("Восстановить приложение?", body) {
                installByPath(
                    "${backup.dir.trimEnd('/')}/${base.name}",
                    expectedSha = base.sha256,
                    expectedPkg = backup.pkg
                )
            }
        }
    }

    /** «Вернуть звук ассистента»: пока идёт, оба тумблера глушения заняты — иначе щелчок спорил бы с возвратом. */
    private fun voiceReturn() {
        val action = com.evolute.evodeck.core.VoiceReturn.ACTION_ID
        val toggles = listOf(com.evolute.evodeck.core.MuteVoiceBridge.FEATURE_ID, com.evolute.evodeck.core.CarVoiceBridge.FEATURE_ID)
        if ((toggles + action).any { busy[it] == true }) { toast("Подождите: глушение ещё переключается"); return }
        (toggles + action).forEach { busy[it] = true }
        toast("Возвращаю звук…")
        lifecycleScope.launch {
            val res = try {
                withContext(Dispatchers.IO) { runCatching { com.evolute.evodeck.core.VoiceReturn.run(this@DashboardActivity) } }
            } finally {
                (toggles + action).forEach { busy.remove(it) }
                toggles.forEach { toggleStates[it] = prefs.getBoolean("f_$it", false) }
                uiTick++
            }
            res.onFailure { Journal.err(com.evolute.evodeck.core.VoiceReturn.TITLE, it) }
            if (isFinishing || isDestroyed) return@launch
            AlertDialog.Builder(this@DashboardActivity)
                .setTitle(res.map { it.title() }.getOrDefault("Звук вернуть не удалось"))
                .setMessage(res.map { it.text() }.getOrElse { it.message ?: it.javaClass.simpleName })
                .setPositiveButton("OK", null)
                .show()
        }
    }

    /** Громкость системных звуков: строки и пределы — по ответу машины (docs/VOLUME.md). */
    private fun volumeDialog() = com.evolute.evodeck.ui.sound.SystemSoundsDialog(this) { voiceReturn() }.show()

    private fun wheelVoiceTargetDialog() {
        val values = listOf(
            WheelKeyService.TARGET_SYSTEM,
            WheelKeyService.TARGET_NAVI,
            WheelKeyService.TARGET_ALICE,
            WheelKeyService.TARGET_BRIDGE,
            WheelKeyService.TARGET_CUSTOM
        )
        val labels = arrayOf(
            "Системный ассистент",
            "Яндекс Навигатор (Алиса внутри)",
            "Алиса (приложение Яндекса)",
            "Голос EvoDeck (без Sera): Навигатор, музыка, окна, климат",
            "Другой помощник…"
        )
        val current = values.indexOf(WheelKeyService.voiceTarget(this)).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle("Куда голос с руля")
            .setSingleChoiceItems(labels, current) { d, i ->
                d.dismiss()
                if (values[i] == WheelKeyService.TARGET_CUSTOM) {
                    pickApp(includeSystem = true, includeOwn = false) { pkg ->
                        WheelKeyService.setVoiceCustomPackage(this, pkg)
                        WheelKeyService.setVoiceTarget(this, WheelKeyService.TARGET_CUSTOM)
                        voiceTargetToast(com.evolute.evodeck.core.wheel.WheelLabels.appLabel(this, pkg))
                    }
                } else {
                    WheelKeyService.setVoiceTarget(this, values[i])
                    voiceTargetToast(labels[i])
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    /** Модель, микрофон, музыка, адреса и разрешение открывать (docs/VOICE-OWN.md). */
    private fun ownVoiceDialog() = com.evolute.evodeck.ui.sound.OwnVoiceDialog(this) { onPick -> pickApp(includeSystem = false) { onPick(it) } }.show()

    /** Выбрали того, кого вызвать нельзя, — говорим сразу, а не после нажатия на руле. */
    private fun voiceTargetToast(name: String) {
        val problem = com.evolute.evodeck.core.wheel.WheelVoice.problem(this, "")
        toast("Голос с руля: $name" + if (problem == null) "" else " — $problem")
    }

    /**
     * Темы слоя приборки EvoDeck (ClusterSkin): фон, панель под сеткой, акценты карточек.
     * Только Android-слой EvoDeck; QNX/.kzb не трогаются. Живой слой перерисовывается сразу.
     */
    private fun clusterSkinDialog() {
        val skins = com.evolute.evodeck.ui.cluster.ClusterSkin.ALL
        val currentId = com.evolute.evodeck.ui.cluster.ClusterOverlayService.skinId(this)
        val labels = skins.map { if (it.id == currentId) "${it.title}  ✓" else it.title }.toTypedArray()
        val current = skins.indexOfFirst { it.id == currentId }.coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle("Тема приборки")
            .setSingleChoiceItems(labels, current) { d, i ->
                d.dismiss()
                val skin = skins[i]
                val live = com.evolute.evodeck.ui.cluster.ClusterOverlayService.setSkin(this, skin.id)
                toast(
                    if (live) "Тема приборки: ${skin.title}"
                    else "Тема приборки: ${skin.title} (применится при запуске слоя)"
                )
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    /**
     * «Обслуживание → Затемнение»: одна карточка для экрана ГУ (Extra Dim,
     * core/dim/ScreenDim.kt, docs/EXTRA-DIM.md) и приборки (ClusterDim,
     * docs/CLUSTER-DIM.md). Здесь только выбор секции; сами пресеты — в
     * [screenDimDialog] и [clusterDimDialog]. Prefs и скрипты — прежние.
     */
    private fun dimDialog() {
        val sum = com.evolute.evodeck.core.dim.DimSummary
        val screen = com.evolute.evodeck.core.dim.ScreenDim.load(this)
        val cluster = com.evolute.evodeck.core.cluster.ClusterDim.load(this)
        val items = arrayOf(
            "Экран ГУ — ${sum.screen(screen)}",
            "Приборка — ${sum.cluster(cluster)}"
        )
        AlertDialog.Builder(this)
            .setTitle(sum.TITLE)
            .setItems(items) { _, i ->
                if (i == 0) screenDimDialog() else clusterDimDialog()
            }
            .setNegativeButton("Закрыть", null)
            .show()
    }

    /**
     * Затемнение экрана ГУ (чёрное окно поверх всего экрана + полосы SystemUI через
     * BarDim). Пресеты [ScreenDim.PRESETS]; «Выключить» — 0. Тонкая настройка
     * 0…90 % — плашка «Затемнение» в «Быстрых тумблерах» (те же prefs `evodeck_dim`);
     * ночное расписание в интерфейсе пока не настраивается.
     */
    private fun screenDimDialog() {
        val dim = com.evolute.evodeck.core.dim.ScreenDim
        val current = dim.load(this)
        val presets = listOf(0) + dim.PRESETS
        val labels = presets.map { p ->
            val s = if (p == 0) "Выключить" else "${p}%"
            if (p == current) "$s  ✓" else s
        }.toTypedArray()
        val checked = presets.indexOf(current)
        AlertDialog.Builder(this)
            .setTitle("Затемнение экрана ГУ")
            .setSingleChoiceItems(labels, checked) { d, i ->
                d.dismiss()
                val target = presets[i]
                if (dim.isActive(target) && !dim.canOverlay(this)) {
                    toast(
                        dim.errorText(com.evolute.evodeck.core.dim.ScreenDim.Result.NO_PERMISSION)
                            ?: "Нет доступа «поверх других окон»"
                    )
                    dim.openPermissionScreen(this)
                    return@setSingleChoiceItems
                }
                val r = runCatching { dim.apply(this, target, persist = true) }
                    .getOrDefault(com.evolute.evodeck.core.dim.ScreenDim.Result.FAILED)
                toast(dim.errorText(r) ?: "Экран ГУ: ${dim.label(target)}")
                uiTick++
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    /**
     * Яркость штатной (QNX) приборной панели: ID_IC_BRIGHTNESS 0…100 через
     * evo-carmode-apply.sh run cluster <N> (см. core/cluster/ClusterDim.kt).
     * Нажатие — пресеты; «100%» возвращает штатную яркость.
     */
    private fun clusterDimDialog() {
        val dim = com.evolute.evodeck.core.cluster.ClusterDim
        val current = dim.load(this)
        val presets = dim.PRESETS
        val labels = presets.map { p ->
            val s = dim.label(p) + if (p == dim.MAX_PERCENT) " — штатная" else ""
            if (p == current) "$s  ✓" else s
        }.toTypedArray()
        val checked = presets.indexOf(current).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle("Яркость приборки")
            .setSingleChoiceItems(labels, checked) { d, i ->
                d.dismiss()
                val target = presets[i]
                toast("Яркость приборки: ${dim.label(target)}…")
                lifecycleScope.launch {
                    val r = withContext(Dispatchers.IO) { dim.apply(this@DashboardActivity, target) }
                    when (r) {
                        is com.evolute.evodeck.core.cluster.ClusterDim.Result.Ok ->
                            toast("Яркость приборки: ${dim.label(r.percent)}")
                        is com.evolute.evodeck.core.cluster.ClusterDim.Result.Failed ->
                            toast("Яркость приборки: ошибка — ${r.message}")
                    }
                    uiTick++
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    // ---------------------------------------------------------------- maps

    private fun mapsTargetDialog() {
        val options = listOf(MapsRuntime.NAVI to "Яндекс Навигатор", MapsRuntime.MAPS to "Яндекс Карты")
            .filter { MapsRuntime.installed(this, it.first) }
        if (options.isEmpty()) { toast("Яндекс Навигатор и Яндекс Карты не установлены"); return }
        val current = options.indexOfFirst { it.first == MapsRuntime.target(this) }.coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle("Приложение карт")
            .setSingleChoiceItems(options.map { it.second }.toTypedArray(), current) { d, i ->
                MapsRuntime.setTarget(this, options[i].first)
                d.dismiss()
                toast("Выбрано: ${options[i].second}")
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun mapsRestartDialog() {
        val pkg = MapsRuntime.target(this)
        confirm(
            "Перезапустить ${MapsRuntime.label(this, pkg)}?",
            "Ведение по маршруту прервётся. Миникарта и ускоритель подключатся заново."
        ) { doMapsRestart() }
    }

    private fun doMapsRestart() {
        val pkg = MapsRuntime.target(this)
        toast("Перезапускаю ${MapsRuntime.label(this, pkg)}…")
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching { MapsController.restart(this@DashboardActivity, pkg) }
            }
            res.onSuccess { toast(it) }
                .onFailure { Journal.err("Перезапуск карт", it); toast("Не удалось: ${it.message}") }
        }
    }

    /**
     * Итог установки через detached `evod`: self-update убивает процесс до того,
     * как `install()` прочитает JSON. Проверяем один раз при старте (в IO),
     * показываем коротко и больше не повторяем — файл уходит в evod-archive.
     */
    private fun reconcileEvod() {
        lifecycleScope.launch {
            val outcomes = withContext(Dispatchers.IO) {
                val pending = EvodInstaller.pendingReport(applicationContext)
                if (pending.isNotEmpty()) {
                    // Результат уже забрал BootReceiver — только показываем.
                    EvodInstaller.clearPending(applicationContext)
                    return@withContext pending
                }
                // Отдельное подключение, чтобы не гонять общий AdbShell.Adb с
                // параллельным ensureAdb() из onCreate.
                runCatching {
                    val adb = Adb(applicationContext)
                    try {
                        adb.connect()
                        EvodInstaller.reconcile(applicationContext, adb)
                    } finally {
                        adb.close()
                    }
                }.getOrDefault(emptyList())
            }
            if (outcomes.isEmpty()) return@launch
            outcomes.forEach { o ->
                Journal.line(
                    "evod ${o.jobId}: " +
                        if (o.ok) "OK ${o.pkg} ${o.versionCode}"
                        else "${o.code}: ${o.message}"
                )
            }
            val last = outcomes.last()
            if (last.ok) {
                val what = if (last.pkg == packageName) "EvoDeck обновлён" else "Установлено ${last.pkg}"
                val ver = last.versionName.ifBlank { "версия ${last.versionCode}" }
                toast("$what: $ver")
            } else {
                toast("Установка: ${last.code} — ${last.message.take(120)}")
            }
        }
    }

    private fun checkUpdate(manual: Boolean) {
        lifecycleScope.launch {
            val info = withContext(Dispatchers.IO) { runCatching { Updater.latest() }.getOrNull() }
            if (info == null) {
                updateUi = UpdateUi("нет связи", "сервер обновлений недоступен", Tone.WARN)
                if (manual) toast("Обновление: сервер недоступен"); return@launch
            }
            if (info.versionCode <= BuildConfig.VERSION_CODE) {
                updateUi = UpdateUi("актуальная", "последняя версия · проверить снова", Tone.OK)
                if (manual) toast("Уже последняя версия (${BuildConfig.VERSION_NAME}, ${BuildConfig.CHANNEL})")
                return@launch
            }
            updateUi = UpdateUi("есть ${info.versionName}", "code ${info.versionCode} · нажмите, чтобы установить", Tone.ACCENT)
            if (!manual) {
                // Старт: НЕ ставим сами — только уведомляем, установку подтверждает пользователь.
                toast("Доступно обновление ${info.versionName} (code ${info.versionCode}) — нажмите «Обновить»")
                return@launch
            }
            confirm("Установить обновление?",
                "Текущая: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})\n" +
                "Новая: ${info.versionName} (${info.versionCode})\n\n" +
                "APK скачается с сервера логов, проверится по размеру и sha256. " +
                "Подпись сверит Android при переустановке (чужой ключ не встанет поверх).\n\n" +
                InstallNotice.TEXT) {
                doUpdate(info)
            }
        }
    }

    private fun doUpdate(info: Updater.Latest) {
        updateDialogHidden = false
        // Процессный UpdateSession: прогресс в StateFlow (диалог), в уведомлении и в журнале;
        // поворот/уход с экрана не рвёт загрузку (раньше крутилось в lifecycleScope).
        if (!UpdateSession.start(applicationContext, adbShell, "dashboard", info.versionName)) {
            toast("Обновление уже идёт")
            return
        }
        toast("Обновление ${info.versionName}: качаю…")
    }

    /** Итог обновления (из любого источника): закрыть диалог, показать результат/ошибку. */
    private fun observeUpdate() {
        lifecycleScope.launch {
            UpdateSession.state.collect { s ->
                if (s == null || !s.finished) return@collect
                updateDialogHidden = false
                if (s.stage == UpdateStage.ERROR) {
                    updateUi = UpdateUi("ошибка", (s.message ?: "").take(80), Tone.WARN)
                    toast("Обновление не удалось: ${s.message}")
                } else {
                    toast("Обновление: ${(s.message ?: "готово").take(120)}")
                }
                UpdateSession.acknowledge()
            }
        }
    }

    private fun sha256(file: File): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().use { ins ->
            val buf = ByteArray(1 shl 16)
            var n = ins.read(buf)
            while (n > 0) { md.update(buf, 0, n); n = ins.read(buf) }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /** Идентификаторы машины для маскировки (сами не отправляются); null — прочитать не удалось. */
    private fun vehicleIds(diag: com.evolute.evodeck.core.DiagAdb): List<String>? =
        com.evolute.evodeck.core.DiagBundle.parseIds(diag.sure(com.evolute.evodeck.core.DiagBundle.IDS_CMD, 8_000L).text)

    /** Каталог одной отправки; всё прошлое удаляется. */
    private fun diagWorkDir(stamp: String): File {
        val root = File(cacheDir, "diag-send")
        com.evolute.evodeck.core.DiagJob.cleanLeftovers(root, getExternalFilesDir("logs"))
        return File(root, stamp)
    }

    private fun logsDialog() {
        val crash = Journal.lastCrash()
        val body = buildString {
            append(com.evolute.evodeck.core.TripLogger.summary(this@DashboardActivity)).append("\n\n———\n\n")
            if (crash != null) { append("⚠ ПОСЛЕДНИЙ КРАШ:\n").append(crash.take(4000)).append("\n\n———\n\n") }
            append(Journal.dump())
        }
        val tv = android.widget.TextView(this).apply {
            text = body
            textSize = 12f
            setTextIsSelectable(true)
            typeface = android.graphics.Typeface.MONOSPACE
            val pad = (12 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
        }
        val scroll = android.widget.ScrollView(this).apply { addView(tv) }
        val root = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            addView(android.widget.LinearLayout(this@DashboardActivity).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                val lp = { android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f) }
                addView(android.widget.Button(this@DashboardActivity).apply {
                    text = "Поездки"
                    setOnClickListener { logsDialogRef?.dismiss(); tripsDialog() }
                }, lp())
                // У AlertDialog только 3 кнопки (Копировать/Очистить/Закрыть) — отправка здесь.
                addView(android.widget.Button(this@DashboardActivity).apply {
                    text = "Отправить разработчику"
                    setOnClickListener { sendLogsBundle() }
                }, lp())
            })
            addView(scroll)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Логи")
            .setView(root)
            .setPositiveButton("Копировать") { _, _ ->
                val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("EvoDeck logs", body))
                toast("Логи скопированы")
            }
            .setNeutralButton("Очистить") { _, _ ->
                Journal.clear(); Journal.clearCrash(); toast("Журнал очищен")
            }
            .setNegativeButton("Закрыть", null)
            .create()
        logsDialogRef = dialog
        dialog.show()
    }

    private var logsDialogRef: AlertDialog? = null

    @Volatile
    private var logsSending = false

    /**
     * Кнопка «Отправить разработчику» в диалоге «Логи»: журналы EvoDeck из `files/`
     * ([com.evolute.evodeck.core.DiagBundle]) + короткий хвост logcat/dmesg → logsrv
     * (`kind=diag`). Сбор и отправка — в IO; VIN и серийник заменяются кодом [com.evolute.evodeck.core.InstallId].
     * Полный пакет «чёрного экрана» (снимок, окна, pstore) — отдельная фича диагностики.
     */
    private fun sendLogsBundle() {
        if (!com.evolute.evodeck.core.LogConfig.ENABLED) {
            AlertDialog.Builder(this)
                .setTitle("Отправка логов")
                .setMessage(
                    "В этой сборке не задан сервер логов (logBaseUrl/logApiKey), отправка выключена.\n\n" +
                        "Скопируйте журнал кнопкой «Копировать» и перешлите вручную."
                )
                .setPositiveButton("OK", null)
                .show()
            return
        }
        if (logsSending) { toast("Логи уже отправляются…"); return }
        AlertDialog.Builder(this)
            .setTitle("Отправить логи разработчику?")
            .setMessage(
                "На сервер логов EvoDeck уйдут журналы EvoDeck (journal, boots, keeper, мосты, " +
                    "последний краш, снимок vehicle.json), хвосты логов хуков обложки/полос и демона " +
                    "климата и агента кнопок руля, crash-buffer logcat, свежий tombstone, сведения о сборке/прошивке, " +
                    "APK media.listen/SystemUI (если каждый ≤32 МБ), модемная диагностика (USB/AT/PPP-логи и " +
                    "настройки без логина/пароля) и короткий хвост logcat/dmesg. " +
                    "В них могут быть названия приложений, уведомления, стек-трейсы и обрывки системных журналов. " +
                    "VIN и серийный номер заменяются случайным кодом."
            )
            .setPositiveButton("Отправить") { _, _ -> sendLogsBundleConfirmed() }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun sendLogsBundleConfirmed() {
        if (logsSending) { toast("Логи уже отправляются…"); return }
        logsSending = true
        toast("Логи: собираю пакет…")
        lifecycleScope.launch {
            try {
                val masked = withContext(Dispatchers.IO) { com.evolute.evodeck.core.InstallId.get(filesDir) }
                val res = withContext(Dispatchers.IO) {
                    val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                    com.evolute.evodeck.core.DiagJob.run(diagWorkDir(stamp)) { dir ->
                        val files = collectLogFiles(dir, stamp, masked)
                        LogUploader.uploadFiles(masked, "diag", files, "logs dialog ${BuildConfig.VERSION_NAME}")
                        com.evolute.evodeck.core.DiagBundle.describe(files)
                    }
                }
                res.onSuccess { desc ->
                    Journal.line("logs: отправлено ($masked) — $desc")
                    AlertDialog.Builder(this@DashboardActivity)
                        .setTitle("Логи отправлены")
                        .setMessage("Код машины для разработчика: $masked\n\n$desc")
                        .setPositiveButton("OK", null)
                        .show()
                }.onFailure {
                    val why = it.message ?: it.javaClass.simpleName
                    Journal.line("logs: отправка не удалась — ${why.take(200)}")
                    AlertDialog.Builder(this@DashboardActivity)
                        .setTitle("Логи не отправлены")
                        .setMessage("${why.take(300)}\n\nПроверьте интернет и повторите, либо «Копировать».")
                        .setPositiveButton("OK", null)
                        .show()
                }
            } finally {
                logsSending = false
            }
        }
    }

    /** Журналы EvoDeck, диагностика хуков/климата/падений и хвост logcat/dmesg в [dir], обезличенные. */
    private fun collectLogFiles(dir: File, stamp: String, masked: String): List<File> {
        // Короткие сроки: при лежащем ADB кнопка не должна висеть минутами.
        val diag = com.evolute.evodeck.core.DiagAdb(this)
        val ids = vehicleIds(diag)
        val sys = com.evolute.evodeck.core.DiagBundle.writeText(dir, "system-tail-$stamp.txt", buildString {
            append("EvoDeck ").append(BuildConfig.VERSION_NAME)
                .append(" (").append(BuildConfig.VERSION_CODE).append(")\n")
            if (ids == null) {
                append("\nVIN/серийник не прочитаны (ADB) — системный журнал не включён: маскировать нечем\n")
                diag.lost?.let { append("причина: ").append(it).append("\n") }
            } else {
                append("\n===== logcat =====\n").append(diag.sure("logcat -d -t 1500", 15_000L).plain())
                append("\n===== dmesg =====\n").append(diag.sure("dmesg | tail -200", 8_000L).plain())
                append("\n===== dmesg: avc/signals =====\n").append(
                    diag.sure(
                        "dmesg | grep -iE 'avc:|media\\.listen|evo-cover|evo-bardim|barhide|bardim|hvac|" +
                            "fatal signal|SIGABRT|SIGSEGV|Thread-|init:.*(exited|died)' | tail -400",
                        10_000L
                    ).plain()
                )
            }
        }, ids.orEmpty(), masked)
        val extras = ArrayList<File>()
        extras += sys
        com.evolute.evodeck.core.VehicleBus.latestJson()?.let { json ->
            val f = File(dir, "vehicle.json")
            if (runCatching { f.writeText(json) }.isSuccess) extras += f
        }
        runCatching {
            val live = com.evolute.evodeck.core.TripLogger.stats()
                ?: com.evolute.evodeck.core.trip.TripStore.readLive(this, 300L)
            if (live != null && com.evolute.evodeck.core.trip.TripStore.liveFresh(this, live, System.currentTimeMillis())) {
                val f = File(dir, "live.stats")
                if (runCatching { f.writeText(com.evolute.evodeck.core.trip.TripStatsCodec.fileText(live)) }.isSuccess) {
                    extras += f
                }
            }
        }
        // Сбор зовёт наши же скрипты: свежие после обновления раскладываем один раз, а не на каждую команду.
        if (ids != null) runCatching { adbShell.shell(com.evolute.evodeck.core.Deadline.after(8_000L), "true") }
        extras += com.evolute.evodeck.core.DeviceDiag.collect(dir, stamp, ids, masked) { cmd, ms -> diag.ask(cmd, ms) }
        val packed = com.evolute.evodeck.core.DiagBundle.prepare(filesDir, dir, ids.orEmpty(), masked, extras)
        return packed + com.evolute.evodeck.core.DeviceDiag.collectHostApks(dir, stamp, ids, masked) { cmd, ms -> diag.sure(cmd, ms).plain() }
    }

    private fun tripsDialog() {
        val files = com.evolute.evodeck.core.TripLogger.trips(this)
        if (files.isEmpty()) {
            toast("Файлов поездок пока нет")
            return
        }
        val fmt = java.text.SimpleDateFormat("dd.MM HH:mm", java.util.Locale.US)
        val names = files.map { f ->
            "${fmt.format(java.util.Date(f.lastModified()))} · ${f.length() / 1024} КБ"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Поездки")
            .setItems(names) { _, i -> tripDetail(files[i]) }
            .setNegativeButton("Закрыть", null)
            .show()
    }

    private fun tripDetail(f: java.io.File) {
        val text = com.evolute.evodeck.core.TripLogger.summarize(f)
        AlertDialog.Builder(this)
            .setTitle(f.name)
            .setMessage(text)
            .setPositiveButton("Поделиться") { _, _ ->
                val i = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(android.content.Intent.EXTRA_SUBJECT, "EvoDeck: ${f.name}")
                    putExtra(android.content.Intent.EXTRA_TEXT, text)
                }
                startActivity(android.content.Intent.createChooser(i, "Поделиться поездкой"))
            }
            .setNeutralButton("Удалить") { _, _ ->
                Thread {
                    val ok = com.evolute.evodeck.core.TripLogger.delete(f)
                    runOnUiThread { if (ok) toast("Удалено") else toast("Не удалось удалить") }
                }.start()
            }
            .setNegativeButton("Закрыть", null)
            .show()
    }

    private fun confirm(title: String, message: String, onYes: () -> Unit) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton("Да") { _, _ -> onYes() }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun genToken(): String {
        val b = ByteArray(24)
        java.security.SecureRandom().nextBytes(b)
        return android.util.Base64.encodeToString(b, android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING)
    }

    private fun fogBrakeInstalled(): Boolean =
        runCatching { packageManager.getPackageInfo("com.evolute.fogbrake", 0) }.isSuccess

    private fun fogBrakeStatusText(): String {
        val snap = FogBrakeRuntime.snapshot.value
        val st = FogBrakeRuntime.status.value
        return buildString {
            append(st.line).append('\n').append(st.detail)
            if (snap != null) {
                append("\n\nСкорость: ").append(snap.speedKmh?.let { String.format(Locale.US, "%.0f", it) } ?: "—").append(" км/ч")
                append("\nМощность: ").append(snap.powerKw?.let { String.format(Locale.US, "%.1f", it) } ?: "—").append(" кВт")
                append("\nРекуперация (мотор): ").append(snap.motorPowerKw?.let { String.format(Locale.US, "%.1f", it) } ?: "—").append(" кВт")
                if (snap.engineRunning) {
                    append("\nДВС: работает, ").append(snap.engineRpm?.let { String.format(Locale.US, "%.0f", it) } ?: "—").append(" об/мин")
                    append("\nГенератор (оценка): ").append(snap.generatorPowerKw?.let { String.format(Locale.US, "%.1f", it) } ?: "—").append(" кВт")
                } else {
                    append("\nДВС: выключен")
                }
                append("\nЗаряд ВВБ: ").append(snap.soc?.let { String.format(Locale.US, "%.0f", it) } ?: "—").append(" %")
                append("\nПедаль: ").append(
                    when (snap.brake) {
                        true -> "нажата"
                        false -> "свободна"
                        null -> "—"
                    }
                )
                append("\nЗадние ПТФ: ").append(
                    when (snap.fogLamp) {
                        true -> "горят"
                        false -> "выключены"
                        null -> "—"
                    }
                )
                append("\nРежим: ").append(if (snap.mode == FogMode.BLINK) "моргание" else "постоянно")
                append("\nСиловая: ").append(VehicleGateway.state.value.driveMode)
            }
            val log = FogBrakeRuntime.recentDecisions()
                .filterNot {
                    it.contains("ADB", true) || it.contains("serve", true) ||
                        it.contains("Мост", true) || it.contains("Запись", true) ||
                        it.contains("Чтение", true)
                }
                .takeLast(3)
            if (log.isNotEmpty()) {
                append("\n\nПоследние решения:\n").append(log.joinToString("\n"))
            }
        }
    }

    private fun fogBrakeEulaDialog(store: FogBrakeStore, onAccept: () -> Unit) {
        val text = """
            Это не штатные стоп-сигналы. Задний противотуманный фонарь ярче, расположен иначе и в ясную погоду может слепить водителей сзади.

            Автоматика включает задние ПТФ при рекуперации и выключает их при нажатии педали, остановке, потере данных или заряде ВВБ выше 95%. Если ПТФ включены вручную, EvoDeck их не трогает.

            Использование может нарушать ПДД и правила освещения. Возможны конфликты с штатной электроникой, разряд АКБ и ошибки BCM. Проверяйте только на закрытой площадке с наблюдателем сзади.

            При включении и выключении будет слышен щелчок реле/BCM — это нормально. В режиме «Моргать» щелчки повторяются. Если щелчки идут без команды, постоянно или с ошибкой — выключите автоматику.

            Вы принимаете все риски и подтверждаете, что используете функцию добровольно. Автор EvoDeck не несёт ответственности за ДТП, штрафы, повреждения автомобиля и последствия использования.

            Нажимая «Принимаю риски», вы соглашаетесь с этими условиями.
        """.trimIndent()
        AlertDialog.Builder(this)
            .setTitle("Риски и соглашение")
            .setMessage(text)
            .setPositiveButton("Принимаю риски") { _, _ ->
                store.eulaAccepted = true
                onAccept()
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun fogBrakeDialog() {
        val store = FogBrakeStore(this)
        if (!store.eulaAccepted) {
            fogBrakeEulaDialog(store) { fogBrakeDialog() }
            return
        }
        val feedOwner = holdDialogFeed()
        val s = store.get()
        val installed = fogBrakeInstalled()
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val ll = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }

        val warning = android.widget.TextView(this).apply {
            text = "Задние ПТФ — не штатные стоп-сигналы. Это временная мера. " +
                "В ясную погоду использовать нельзя: можно ослепить водителей сзади. " +
                "Штатные стопы и педаль всегда главнее."
            textSize = 13f
            setTextColor(0xFFE0E6F0.toInt())
            setPadding(0, 0, 0, dp(10))
        }
        ll.addView(warning)

        var currentDialog: AlertDialog? = null
        if (installed) {
            val banner = android.widget.TextView(this).apply {
                text = "Обнаружено отдельное приложение FogBrake. Этот функционал уже встроен в EvoDeck. " +
                    "Чтобы два приложения не спорили за лампу, удалите FogBrake и включите автоматику здесь."
                textSize = 13f
                setTextColor(0xFFFFC66D.toInt())
                setPadding(0, 0, 0, dp(6))
            }
            ll.addView(banner)
            val uninstall = android.widget.Button(this).apply {
                text = "Удалить FogBrake и забрать функцию"
            }
            uninstall.setOnClickListener {
                confirm(
                    "Удалить FogBrake?",
                    "Отдельное приложение будет удалено. Настройки EvoDeck не изменятся."
                ) {
                    uninstallFogBrake { ok ->
                        toast(if (ok) "FogBrake удалён" else "Не удалось удалить FogBrake")
                        if (ok) {
                            currentDialog?.dismiss()
                            fogBrakeDialog()
                        }
                    }
                }
            }
            ll.addView(uninstall)
        }

        val master = android.widget.Switch(this).apply {
            text = "Автоматика включена"
            isChecked = s.master
            isEnabled = !installed
        }
        ll.addView(master)

        val modeLabel = android.widget.TextView(this).apply {
            text = "Режим"
            textSize = 13f
            setTextColor(0xFF9AA6BD.toInt())
            setPadding(0, dp(10), 0, dp(2))
        }
        ll.addView(modeLabel)

        val group = android.widget.RadioGroup(this)
        val steady = android.widget.RadioButton(this).apply {
            id = 1
            text = "Постоянно (рекомендуется)"
            isChecked = s.mode == FogMode.STEADY
        }
        val blink = android.widget.RadioButton(this).apply {
            id = 2
            text = "Моргать (заметнее, но может раздражать)"
            isChecked = s.mode == FogMode.BLINK
        }
        group.addView(steady)
        group.addView(blink)
        ll.addView(group)

        val socLabel = android.widget.TextView(this).apply {
            text = "Не включать при заряде ВВБ ≥ ${s.maxSocPct.toInt()}%"
            textSize = 13f
            setTextColor(0xFF9AA6BD.toInt())
            setPadding(0, dp(12), 0, dp(2))
        }
        ll.addView(socLabel)
        val socSeek = android.widget.SeekBar(this).apply {
            max = 50
            progress = (s.maxSocPct.toInt() - 50).coerceIn(0, 50)
            setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: android.widget.SeekBar?, p: Int, fromUser: Boolean) {
                    socLabel.text = "Не включать при заряде ВВБ ≥ ${p + 50}%"
                }

                override fun onStartTrackingTouch(sb: android.widget.SeekBar?) {}

                override fun onStopTrackingTouch(sb: android.widget.SeekBar?) {}
            })
        }
        ll.addView(socSeek)
        val socHint = android.widget.TextView(this).apply {
            text = "По умолчанию 95%. Выше этого заряда автоматика не включает задние ПТФ."
            textSize = 11.5f
            setTextColor(0xFF9AA6BD.toInt())
        }
        ll.addView(socHint)

        val kw0 = s.regenOnA * 0.36
        val kwLabel = android.widget.TextView(this).apply {
            text = "Порог рекуперации: %.1f кВт (%.0f А)".format(
                java.util.Locale.US, kw0, s.regenOnA
            )
            textSize = 13f
            setTextColor(0xFF9AA6BD.toInt())
            setPadding(0, dp(12), 0, dp(2))
        }
        ll.addView(kwLabel)
        val kwSeek = android.widget.SeekBar(this).apply {
            max = 990
            progress = ((kw0 - 1.0) * 10).roundToInt().coerceIn(0, 990)
            setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: android.widget.SeekBar?, p: Int, fromUser: Boolean) {
                    val kw = 1.0 + p / 10.0
                    val a = (kw / 0.36).coerceIn(2.0, 300.0)
                    kwLabel.text = "Порог рекуперации: %.1f кВт (%.0f А)".format(
                        java.util.Locale.US, kw, a
                    )
                }

                override fun onStartTrackingTouch(sb: android.widget.SeekBar?) {}

                override fun onStopTrackingTouch(sb: android.widget.SeekBar?) {}
            })
        }
        ll.addView(kwSeek)
        ll.addView(android.widget.TextView(this).apply {
            text = "1–100 кВт. Чем меньше, тем чувствительнее. По умолчанию 1,8 кВт (5 А)."
            textSize = 11.5f
            setTextColor(0xFF9AA6BD.toInt())
        })

        val spLabel = android.widget.TextView(this).apply {
            text = if (s.minSpeedKmh <= 1.5)
                "Включать рекуперацию от: ∞ (без ограничения)"
            else "Включать рекуперацию от: ${s.minSpeedKmh.toInt()} км/ч"
            textSize = 13f
            setTextColor(0xFF9AA6BD.toInt())
            setPadding(0, dp(12), 0, dp(2))
        }
        ll.addView(spLabel)
        val spSeek = android.widget.SeekBar(this).apply {
            max = 178
            progress = if (s.minSpeedKmh <= 1.5) 178
            else (s.minSpeedKmh.toInt() - 3).coerceIn(0, 178)
            setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: android.widget.SeekBar?, p: Int, fromUser: Boolean) {
                    spLabel.text = if (p >= 178)
                        "Включать рекуперацию от: ∞ (без ограничения)"
                    else "Включать рекуперацию от: ${p + 3} км/ч"
                }

                override fun onStartTrackingTouch(sb: android.widget.SeekBar?) {}

                override fun onStopTrackingTouch(sb: android.widget.SeekBar?) {}
            })
        }
        ll.addView(spSeek)
        ll.addView(android.widget.TextView(this).apply {
            text = "3–180 км/ч или ∞ — без ограничения. По умолчанию 10 км/ч."
            textSize = 11.5f
            setTextColor(0xFF9AA6BD.toInt())
        })

        val status = android.widget.TextView(this).apply {
            text = fogBrakeStatusText()
            textSize = 12.5f
            setTextColor(0xFF9AA6BD.toInt())
            setPadding(0, dp(10), 0, dp(8))
        }
        ll.addView(status)

        val reset = android.widget.Button(this).apply {
            text = "Сбросить ошибку"
        }
        reset.setOnClickListener {
            FogBrakeRuntime.resetFault()
            toast("Ошибка сброшена")
        }
        ll.addView(reset)

        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        val updater = object : Runnable {
            override fun run() {
                status.text = fogBrakeStatusText()
                handler.postDelayed(this, 500)
            }
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle("Стоп-сигнал из задних ПТФ")
            .setView(android.widget.ScrollView(this).apply { addView(ll) })
            .setPositiveButton("Сохранить", null)
            .setNeutralButton("Тест лампы", null)
            .setNegativeButton("Отмена", null)
            .create()
        currentDialog = dialog

        val defaults = android.widget.Button(this).apply {
            text = "Вернуть по умолчанию"
        }
        defaults.setOnClickListener {
            val d = FogBrakeSettings()
            store.set(d)
            FogBrakeRuntime.holdFeed(this, false)
            FogBrakeRuntime.apply(d)
            toast("Настройки сброшены")
            dialog.dismiss()
        }
        ll.addView(defaults)

        dialog.setOnShowListener {
            trackTicker(handler, updater)
            handler.post(updater)
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (installed && master.isChecked) {
                    toast("Сначала удалите FogBrake — иначе два приложения будут спорить за лампу")
                    return@setOnClickListener
                }
                val kw = 1.0 + kwSeek.progress / 10.0
                val amps = (kw / 0.36).coerceIn(2.0, 300.0)
                val ns = s.copy(
                    master = master.isChecked,
                    mode = if (blink.isChecked) FogMode.BLINK else FogMode.STEADY,
                    maxSocPct = (socSeek.progress + 50).toDouble(),
                    minSpeedKmh = if (spSeek.progress >= 178) 1.0
                    else (spSeek.progress + 3).toDouble(),
                    regenOnA = amps,
                    regenOffA = (amps * 0.6).coerceAtLeast(0.5),
                    regenOnKw = kw,
                    regenOffKw = (kw * 0.6).coerceAtLeast(0.2)
                )
                store.set(ns)
                FogBrakeRuntime.holdFeed(this@DashboardActivity, ns.master)
                FogBrakeRuntime.apply(ns)
                toast(if (ns.master) "Автоматика ПТФ включена" else "Автоматика ПТФ выключена")
                dialog.dismiss()
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                FogBrakeRuntime.testPulse { msg -> runOnUiThread { toast(msg) } }
            }
        }
        dialog.setOnDismissListener {
            untrackTicker(handler, updater)
            releaseDialogFeed(feedOwner)
            if (currentDialog === dialog) currentDialog = null
        }
        dialog.show()
    }

    private fun uninstallFogBrake(onDone: (Boolean) -> Unit) {
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching { adbShell.shell("pm uninstall com.evolute.fogbrake") }
                delay(600)
                !fogBrakeInstalled()
            }
            if (!ok) {
                runCatching {
                    startActivity(
                        Intent(Intent.ACTION_DELETE, Uri.parse("package:com.evolute.fogbrake"))
                    )
                }
            }
            uiTick++
            onDone(ok)
        }
    }

    private fun climateCalDialog() {
        val feedOwner = holdDialogFeed()
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val ll = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        ll.addView(android.widget.TextView(this).apply {
            text = "Датчик температуры стоит рядом с воздуховодом и может нагреваться быстрее салона. " +
                "Сдвиньте показываемое значение, чтобы оно совпадало с реальной температурой. " +
                "Уставку это не меняет. Замер термометром и компенсация уставки — в меню «⋯» карточки климата."
            textSize = 13f
            setTextColor(0xFF9AA6BD.toInt())
            setPadding(0, 0, 0, dp(10))
        })

        val value = android.widget.TextView(this).apply {
            textSize = 22f
            setTextColor(0xFFE0E6F0.toInt())
            gravity = android.view.Gravity.CENTER
        }
        ll.addView(value)

        val preview = android.widget.TextView(this).apply {
            textSize = 13f
            setTextColor(0xFF9AA6BD.toInt())
            gravity = android.view.Gravity.CENTER
            setPadding(0, dp(4), 0, dp(8))
        }
        ll.addView(preview)

        val row = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER
        }
        val minus = android.widget.Button(this).apply { text = "−" }
        val plus = android.widget.Button(this).apply { text = "+" }
        row.addView(minus)
        row.addView(plus)
        ll.addView(row)

        fun refresh() {
            val cal = ClimateCalibrationRuntime.calibration.value
            value.text = "%+.1f °C".format(cal.displayOffsetC)
            val raw = VehicleGateway.state.value.cabinTemp
            preview.text = "Датчик: ${raw?.let { "%.1f".format(it) } ?: "—"}° → показываем: " +
                "${cal.apply(raw)?.let { "%.1f".format(it) } ?: "—"}°" +
                if (cal.loopEnabled) "\nКомпенсация уставки включена — меняйте на карточке климата" else ""
        }

        fun step(delta: Double) {
            val cur = ClimateCalibrationRuntime.calibration.value
            if (!cur.loopEnabled) ClimateCalibrationRuntime.set(cur.withOffset(cur.displayOffsetC + delta))
            refresh()
        }

        minus.setOnClickListener { step(-ClimateCalibration.STEP) }
        plus.setOnClickListener { step(ClimateCalibration.STEP) }
        refresh()

        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        val updater = object : Runnable {
            override fun run() {
                refresh()
                handler.postDelayed(this, 500)
            }
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle("Калибровка датчика климата")
            .setView(android.widget.ScrollView(this).apply { addView(ll) })
            .setPositiveButton("Готово", null)
            .setNeutralButton("Сброс", null)
            .create()

        dialog.setOnShowListener {
            trackTicker(handler, updater)
            handler.post(updater)
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                if (!ClimateCalibrationRuntime.calibration.value.loopEnabled) {
                    ClimateCalibrationRuntime.set(ClimateCalibration())
                }
                refresh()
            }
        }
        dialog.setOnDismissListener {
            untrackTicker(handler, updater)
            releaseDialogFeed(feedOwner)
        }
        dialog.show()
    }

    /** «Поддержать проект»: браузер, а если его на ГУ нет — показать ссылку текстом. */
    private fun openThanks() = AppRailActions.openThanks(this)

    private fun securityDialog() {
        val apiOn = prefs.getBoolean("api_enabled", false)
        var token = prefs.getString("api_token", "") ?: ""
        if (token.isBlank()) { token = genToken(); prefs.edit().putString("api_token", token).apply() }
        val info = buildString {
            append("Внешний API (CONTROL): ").append(if (apiOn) "ВКЛ" else "выкл").append('\n')
            append("Канал: ").append(BuildConfig.CHANNEL).append('\n').append('\n')
            append("API-токен:\n").append(token)
        }
        AlertDialog.Builder(this)
            .setTitle("Безопасность")
            .setMessage(info)
            .setPositiveButton(if (apiOn) "API: выключить" else "API: включить") { _, _ ->
                if (!apiOn) confirm("Включить внешний API?",
                    "Другие приложения с токеном смогут применять функции EvoDeck. Токен держите в секрете.") {
                    prefs.edit().putBoolean("api_enabled", true).apply(); toast("Внешний API включён")
                } else {
                    prefs.edit().putBoolean("api_enabled", false).apply(); toast("Внешний API выключен")
                }
            }
            .setNegativeButton("Токен: копировать") { _, _ ->
                val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("EvoDeck token", token))
                toast("Токен скопирован")
            }
            .show()
    }

    private fun voiceBridgeDialog() {
        val s = VoiceConfig.load(this)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val ll = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        fun label(text: String) {
            ll.addView(android.widget.TextView(this).apply {
                this.text = text
                setTextColor(0xFFB8C4D8.toInt())
                textSize = 12f
                setPadding(0, pad / 2, 0, 0)
            })
        }
        fun field(hint: String, value: String, secret: Boolean = false): EditText =
            EditText(this).apply {
                this.hint = hint
                setText(value)
                inputType = if (secret)
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                else
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                ll.addView(this)
            }

        label("Сервер (личный или публичный)")
        val base = field("https://<ваш-сервер>", s.baseUrl)
        label("Site ID (создаётся на сервере)")
        val site = field("site_ab12cd34", s.siteId)
        label("Device token (только для этой машины)")
        val token = field("device token", s.deviceToken, secret = true)
        val enabled = android.widget.Switch(this).apply {
            text = "Включить голосовой мост"
            isChecked = s.enabled
            setPadding(0, pad, 0, 0)
        }
        ll.addView(enabled)
        val allowOpen = android.widget.Switch(this).apply {
            text = "Разрешить удалённое открытие окон/люка"
            isChecked = s.allowOpen
            setPadding(0, pad / 2, 0, 0)
        }
        ll.addView(allowOpen)
        ll.addView(android.widget.TextView(this).apply {
            text = "Сайт создаётся на сервере:\npython voiceadmin.py create --name \"Мой HA\" --device \"VIN\"\n\nHA-токен — в secret Home Assistant, device-токен — сюда. Открытие окон/люка требует confirm и паркинг."
            setTextColor(0xFF8FA0B8.toInt())
            textSize = 11f
            setPadding(0, pad, 0, 0)
        })

        AlertDialog.Builder(this)
            .setTitle("Голосовой мост (Home Assistant)")
            .setView(ScrollView(this).apply { addView(ll) })
            .setPositiveButton("Сохранить") { _, _ ->
                val v = VoiceSettings(
                    enabled = enabled.isChecked,
                    baseUrl = base.text.toString(),
                    siteId = site.text.toString(),
                    deviceToken = token.text.toString(),
                    allowOpen = allowOpen.isChecked
                )
                VoiceConfig.save(this, v)
                VoiceBridgeService.refresh(this)
                toast(
                    if (v.enabled) "Мост включён: ${v.siteId.ifBlank { "нет site" }}"
                    else "Мост выключен"
                )
            }
            .setNeutralButton("Скопировать device token") { _, _ ->
                val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("EvoDeck device token", token.text.toString()))
                toast("Device token скопирован")
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun askText(title: String, hint: String, onOk: (String) -> Unit) {
        val input = EditText(this).apply { this.hint = hint; inputType = InputType.TYPE_CLASS_TEXT }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(input)
            .setPositiveButton("OK") { _, _ ->
                val value = input.text.toString().trim()
                if (value.isNotEmpty()) onOk(value)
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun sh(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    private fun toast(text: String) {
        Journal.line(text)
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
        uiTick++
    }

    companion object {
        const val EXTRA_SECTION = "section"
        const val EXTRA_PICK_APK = "pick_apk"
        const val EXTRA_PICK_APK_ROOT = "pick_apk_root"
        const val EXTRA_FOG_BRAKE = "fog_brake"
        private const val REQ_APK = 1001
        private const val REQ_APK_FILES = 1002
        private const val REQ_BACKUP_DIR = 1003
        private const val REQ_RESTORE_DIR = 1004
        /** Действия, выполняющие произвольную root-команду/запись — помечаются бейджем «root». */
        private val ROOT_ACTIONS = setOf("adb_console")
        /** ADVANCED-действия, которые уже имеют подтверждение. */
        private val CONFIRMED_ADVANCED = setOf("adb_console", "fog_brake")
    }
}
