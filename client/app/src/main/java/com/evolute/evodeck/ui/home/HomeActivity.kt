package com.evolute.evodeck.ui.home

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.zIndex
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.graphics.drawscope.Stroke
import com.evolute.evodeck.DashboardActivity
import com.evolute.evodeck.core.VehicleGateway
import com.evolute.evodeck.core.charge.ChargeState
import com.evolute.evodeck.core.climate.ClimateCalibrationRuntime
import com.evolute.evodeck.core.fogbrake.FogBrakeRuntime
import com.evolute.evodeck.core.fogbrake.FogBrakeStore
import com.evolute.evodeck.core.fogbrake.FogStatusKind
import com.evolute.evodeck.feature.FeatureCatalog
import com.evolute.evodeck.profile.DriverProfile
import com.evolute.evodeck.profile.ProfileStore
import com.evolute.evodeck.ui.theme.EvoAccent
import com.evolute.evodeck.ui.theme.EvoAccent2
import com.evolute.evodeck.ui.theme.EvoAccentSoft
import com.evolute.evodeck.ui.theme.EvoAurora
import com.evolute.evodeck.ui.theme.EvoBg
import com.evolute.evodeck.ui.theme.EvoBgGradient
import com.evolute.evodeck.ui.theme.EvoCard
import com.evolute.evodeck.ui.theme.EvoCard2
import com.evolute.evodeck.ui.theme.EvoDanger
import com.evolute.evodeck.ui.theme.EvoFg
import com.evolute.evodeck.ui.theme.EvoIcon
import com.evolute.evodeck.ui.theme.EvoLine
import com.evolute.evodeck.ui.theme.EvoMuted
import com.evolute.evodeck.ui.theme.EvoOk
import com.evolute.evodeck.ui.theme.EvoOnAccent
import com.evolute.evodeck.ui.theme.EvoPanelGradient
import com.evolute.evodeck.ui.theme.EvoRail
import com.evolute.evodeck.ui.theme.EvoTheme
import com.evolute.evodeck.ui.theme.EvoWarn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Immutable
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import com.evolute.evodeck.core.GearMapper
import com.evolute.evodeck.core.MediaMonitor
import com.evolute.evodeck.core.units.Units
import com.evolute.evodeck.core.units.UnitsMode
import com.evolute.evodeck.ui.theme.EvoAccentEdge
import com.evolute.evodeck.ui.theme.EvoAccentFill
import com.evolute.evodeck.ui.theme.EvoGlass
import com.evolute.evodeck.ui.theme.EvoGlassGradient
import com.evolute.evodeck.ui.theme.EvoMotion
import com.evolute.evodeck.ui.theme.EvoRailGradient
import com.evolute.evodeck.ui.theme.rememberPressScale
import com.evolute.evodeck.core.Journal
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import com.evolute.evodeck.core.AdbShell
import com.evolute.evodeck.ui.collectAsStateWhenStarted
import com.evolute.evodeck.core.maps.MapsRuntime
import androidx.lifecycle.lifecycleScope
import org.json.JSONArray
import org.json.JSONObject

/** Главный экран EvoDeck 2.0: рельса, статус и настраиваемая сетка 12x6. */
class HomeActivity : ComponentActivity() {

    /**
     * Бейджи левого меню (число включённых тумблеров по разделу), как в разделах
     * Dashboard. Пересчёт в onResume: после переключения тумблеров в Dashboard
     * возврат на главный экран обновляет счётчики, без работы на каждый кадр.
     */
    private var railBadges by mutableStateOf<Map<String, String>>(emptyMap())
    private val coverPrefsListener =
        android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == com.evolute.evodeck.core.CoverBridge.PREF_MODE || key == "f_cluster_cover") {
                lifecycleScope.launch(Dispatchers.IO) {
                    val badges = AppRailState.badges(applicationContext)
                    kotlinx.coroutines.withContext(Dispatchers.Main) { if (badges != railBadges) railBadges = badges }
                }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Journal.attach(applicationContext)
        // Полный экран: до onStart, иначе первый показ останется с полосами до onResume.
        com.evolute.evodeck.core.fullscreen.EvoFullscreen.attach(applicationContext)
        // Приёмник кнопок руля: после force-stop START_STICKY его не поднимает.
        // Панели SeresSystemUI могли остаться скрытыми после сбоя/выключения полного
        // экрана: при старте EvoDeck возвращаем их (recover не трогает включённый тумблер).
        lifecycleScope.launch(Dispatchers.IO) {
            // На загрузке не толкаемся за ADB и процессор с первым кадром.
            if (android.os.SystemClock.uptimeMillis() < BOOT_CALM_UPTIME_MS) kotlinx.coroutines.delay(HVAC_WARMUP_DELAY_MS)
            runCatching {
                val adb = AdbShell(this@HomeActivity).ensureAdb()
                MapsRuntime.recover(adb, this@HomeActivity)
            }
        }
        // После ребута демон климата не запущен до первой команды — поднимаем его
        // в фоне (один раз за процесс, без SELinux-ретрая; без ADB — молча false).
        // Отложено: первый запуск после апдейта делает stage ассетов и refresh
        // климата/QuickToggles — прогрев не должен с ними конкурировать за ADB.
        lifecycleScope.launch(Dispatchers.IO) {
            kotlinx.coroutines.delay(HVAC_WARMUP_DELAY_MS)
            runCatching {
                com.evolute.evodeck.core.climate.HvacDaemon.warmup(applicationContext)
            }
        }
        // Если прошлый процесс погиб посреди окна setenforce 0 (например, self-update),
        // SELinux мог остаться Permissive — возвращаем Enforcing после прогрева.
        lifecycleScope.launch(Dispatchers.IO) {
            kotlinx.coroutines.delay(HVAC_WARMUP_DELAY_MS + 6_000L)
            runCatching { com.evolute.evodeck.core.SelinuxWindow.restoreIfLeft(applicationContext) }
        }
        // После ребута EvoDeck может стартовать сам раньше порога restoreFromUi —
        // тогда onResume не поднимет слой приборки. Дожидаемся порога и пробуем снова.
        lifecycleScope.launch(Dispatchers.IO) {
            val minUptime = com.evolute.evodeck.ui.cluster.ClusterOverlayService.RESTORE_MIN_UPTIME_MS
            val wait = minUptime - android.os.SystemClock.uptimeMillis()
            if (wait > 0L) kotlinx.coroutines.delay(wait)
            runCatching {
                com.evolute.evodeck.ui.cluster.ClusterOverlayService.restoreFromUi(applicationContext)
            }
        }
        // Профили и раскладка — с диска, поэтому не в композиции: на загрузке ГУ первое чтение держало главный поток.
        lifecycleScope.launch {
            homeStart = kotlinx.coroutines.withContext(Dispatchers.IO) { HomeStart.load(applicationContext) }
        }
        setContent {
            EvoTheme {
                val start = homeStart
                // До готовности — тот же фон без содержимого, обычно один-два кадра.
                if (start == null) Box(Modifier.fillMaxSize().background(EvoBgGradient))
                else HomeScreen(
                    start = start,
                    // Рельса общая с DashboardActivity: разделы (включая «Приборку» и
                    // «Автоматизацию») открываются там же, редакторы — из панели раздела.
                    onRail = { target ->
                        when (target) {
                            RailTarget.Home -> Unit // уже на главном экране
                            is RailTarget.Section -> AppRailActions.openSection(this, target.section)
                            RailTarget.TripStats -> AppRailActions.openTripStats(this)
                            RailTarget.About -> Unit
                        }
                    },
                    onWidget = { w -> handleWidget(w) },
                    railBadges = railBadges
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        runCatching {
            getSharedPreferences("features", MODE_PRIVATE)
                .registerOnSharedPreferenceChangeListener(coverPrefsListener)
        }
        com.evolute.evodeck.core.autostart.SelfLaunch.homeResumed = true
        val app = applicationContext
        val first = !resumedOnce
        resumedOnce = true
        // Всё ниже — не для первого кадра: настройки с диска, запуск службы и агентов. Раньше шло на главном потоке.
        lifecycleScope.launch(Dispatchers.IO) {
            // Бейджи рельсы: только чтение SharedPreferences (в памяти после первого чтения).
            val badges = AppRailState.badges(this@HomeActivity)
            kotlinx.coroutines.withContext(Dispatchers.Main) { if (badges != railBadges) railBadges = badges }
            if (first) kotlinx.coroutines.delay(FIRST_FRAME_MS)
            // «Отладку по USB» могли включить, пока EvoDeck был свёрнут: право на следующую загрузку берём сразу.
            runCatching { com.evolute.evodeck.core.AdbPersist.catchUp(app, "home") }
            // Слой приборки (обложка трека, виджеты) после ребута/апдейта не поднимается сам:
            // возвращаем его при открытии EvoDeck, если пользователь его включал.
            runCatching { com.evolute.evodeck.ui.cluster.ClusterOverlayService.restoreFromUi(app) }
            // Затемнение экрана (Extra Dim) после переустановки/перезапуска процесса не
            // поднимается само до ребута — восстанавливаем сохранённый процент при открытии.
            runCatching { com.evolute.evodeck.core.dim.ScreenDim.restore(app, "start") }
            // Установка APK из неизвестных источников (сторонние установщики): конфиг установщика.
            runCatching { com.evolute.evodeck.core.InstallAllowBridge.ensureAsync(app, "home") }
            runCatching { com.evolute.evodeck.core.InstallAutoGrant.ensureAsync(app, "home") }
            // Приёмник кнопок руля: после force-stop START_STICKY его не поднимает.
            runCatching { com.evolute.evodeck.core.wheel.WheelKeyService.ensure(app) }
            // Хранитель тумблеров (идемпотентно): после обновления APK boot не было.
            runCatching { com.evolute.evodeck.core.keep.FeatureKeeper.start(app) }
        }
    }

    private var resumedOnce = false
    private var homeStart by mutableStateOf<HomeStart?>(null)

    override fun onPause() {
        com.evolute.evodeck.core.autostart.SelfLaunch.homeResumed = false
        runCatching {
            getSharedPreferences("features", MODE_PRIVATE)
                .unregisterOnSharedPreferenceChangeListener(coverPrefsListener)
        }
        super.onPause()
    }

    override fun dispatchTouchEvent(ev: android.view.MotionEvent?): Boolean {
        com.evolute.evodeck.core.autostart.SelfLaunch.homeTouched = true
        return super.dispatchTouchEvent(ev)
    }

    /**
     * [resolveMusic]: плитка со старым `ru.yandex.music` открывает Яндекс Музыку Lite,
     * если она установлена (см. MusicPackages). false — открыть ровно [pkg]
     * (например, пакет активной медиасессии).
     */
    private fun launchPackage(pkg: String, resolveMusic: Boolean = true) {
        val target = if (resolveMusic && pkg == com.evolute.evodeck.core.MusicPackages.YANDEX_MUSIC) {
            com.evolute.evodeck.core.MediaStarter.musicPackage(this)
        } else pkg
        val intent = packageManager.getLaunchIntentForPackage(target) ?: run {
            Toast.makeText(this, "Приложение не найдено: $target", Toast.LENGTH_SHORT).show()
            return
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(intent)
    }

    /** id дубликата — `<базовый>_<timestamp>` (может быть несколько); для dispatch нужен базовый. */
    private fun baseWidgetId(id: String): String {
        var cur = id
        while (true) {
            val i = cur.lastIndexOf('_')
            if (i <= 0) return cur
            val tail = cur.substring(i + 1)
            if (tail.isEmpty() || !tail.all { it.isDigit() }) return cur
            cur = cur.substring(0, i)
        }
    }

    /** Действия карточек: часть из них не приложение, а системный экран. */
    private fun handleWidget(w: HomeWidget) {
        // Сначала вид: дубликаты карточек имеют id вида camera_<ts>, climate_<ts>.
        when (w.kind) {
            WidgetKind.CAMERA -> {
                startActivity(
                    Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
                return
            }
            WidgetKind.CLIMATE -> {
                openClimate()
                return
            }
            WidgetKind.FOG -> {
                startActivity(
                    Intent(this, DashboardActivity::class.java)
                        .putExtra(DashboardActivity.EXTRA_SECTION, FeatureCatalog.S_CAR)
                        .putExtra(DashboardActivity.EXTRA_FOG_BRAKE, true)
                )
                return
            }
            else -> Unit
        }
        when (baseWidgetId(w.id)) {
            "phone" -> launchPackage("com.seres.dialer")
            "climate" -> openClimate()
            "fog" -> startActivity(
                Intent(this, DashboardActivity::class.java)
                    .putExtra(DashboardActivity.EXTRA_SECTION, FeatureCatalog.S_CAR)
                    .putExtra(DashboardActivity.EXTRA_FOG_BRAKE, true)
            )
            "apk" -> startActivity(
                Intent(this, DashboardActivity::class.java)
                    .putExtra(DashboardActivity.EXTRA_PICK_APK_ROOT, true)
            )
            "perms" -> startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:$packageName")
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            "camera" -> startActivity(
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            "media" -> if (!MediaMonitor.hasAccess(this)) {
                startActivity(
                    Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } else {
                val active = MediaMonitor.state.value.packageName
                if (active != null) launchPackage(active, resolveMusic = false)
                else launchPackage(com.evolute.evodeck.core.MediaStarter.musicPackage(this))
            }
            else -> w.packageName?.let(::launchPackage)
        }
    }

    private fun openClimate() {
        // Штатная нижняя панель открывает климат этим broadcast (toggle).
        sendBroadcast(
            Intent("com.seres.intent.action.TOGGLE_PAGE_HVAC_CONTROLS")
                .setPackage("com.seres.hvac")
        )
    }
}

enum class WidgetKind { APP, STATUS, MEDIA, CLIMATE, TOGGLE, FOG, BATTERY, DOORS, WEATHER, QUICK, TRIP, RANGE, CAMERA, FAVORITES, FOLDER, SEAT, SEATS, BRAKE, VOLUME, TIRES, CHARGE }
// WHEEL_HEAT («Обогрев руля», 1.103–1.105) влился в SEATS «Сиденья и руль»:
// старое имя типа разбирает HomeLayoutParse.kindOf, раскладку чинит migrateComfort.

data class HomeWidget(
    val id: String,
    val kind: WidgetKind,
    val title: String,
    val subtitle: String,
    val glyph: String,
    val packageName: String? = null,
    val col: Int,
    val row: Int,
    val spanX: Int,
    val spanY: Int,
    val on: Boolean? = null,
    val ours: Boolean = false,
    /** Для FAVORITES и FOLDER: пакеты в порядке плиток. */
    val packages: List<String> = emptyList()
)

/** Задержка прогрева демона климата после старта HomeActivity (stage/refresh успевают первыми). */
private const val HVAC_WARMUP_DELAY_MS = 12_000L
/** До этого времени после включения ГУ некритичные фоновые шаги главного экрана откладываются. */
private const val BOOT_CALM_UPTIME_MS = 120_000L
/** Первое открытие: столько ждём, чтобы успел нарисоваться первый кадр. */
private const val FIRST_FRAME_MS = 700L
/** Поток машины на главном экране — не чаще 2 Гц (docs/CPU-LOAD.md). */
internal const val HOME_VEHICLE_UI_MS = 500L

private const val COLS = HomeGrid.COLS
private const val ROWS = HomeGrid.ROWS

private val defaultLayout = listOf(
    HomeWidget("nav", WidgetKind.APP, "Навигатор", "Яндекс Карты", "➤", "ru.yandex.yandexnavi", 0, 0, 3, 2),
    HomeWidget("music", WidgetKind.APP, "Музыка", "Яндекс Музыка", "♫", "ru.yandex.music", 3, 0, 3, 2),
    HomeWidget("phone", WidgetKind.APP, "Телефон", "Bluetooth", "☎", null, 6, 0, 3, 2),
    HomeWidget("cams", WidgetKind.APP, "Камеры", "360 / DVR", "◉", "com.seres.dvr", 9, 0, 3, 2),
    HomeWidget("car", WidgetKind.STATUS, "Автомобиль", "SOC · мощность · скорость", "◈", null, 0, 2, 4, 2),
    HomeWidget("media", WidgetKind.MEDIA, "Медиа", "Ничего не играет", "♪", null, 4, 2, 4, 2),
    HomeWidget("climate", WidgetKind.CLIMATE, "Климат", "нет данных", "❄", null, 8, 2, 4, 2),
    HomeWidget("apk", WidgetKind.APP, "Установка APK", "С флешки, с проверкой", "⇩", null, 0, 4, 3, 2, ours = true),
    HomeWidget("fog", WidgetKind.FOG, "Стоп-сигнал из ПТФ", "Рекуперация → задние ПТФ", "☀", null, 3, 4, 3, 2, ours = true),
    HomeWidget("perms", WidgetKind.APP, "Разрешения", "Пакету целиком", "⛨", null, 6, 4, 3, 2, ours = true),
    HomeWidget("volume", WidgetKind.VOLUME, "Громкость", "Уведомления и поворотники", "♪", null, 9, 4, 3, 2, ours = true)
)

// ---------------------------------------------------------------- storage

/** Всё, что главный экран читает с диска до первого показа. */
private class HomeStart(val profile: DriverProfile, val profiles: List<DriverProfile>, val widgets: List<HomeWidget>) {
    companion object {
        fun load(ctx: Context): HomeStart {
            // Сначала список: на свежей установке он создаётся здесь же, и active() берёт уже готовый.
            val profiles = ProfileStore.list(ctx)
            val profile = ProfileStore.active(ctx)
            return HomeStart(profile, profiles, LayoutStore.ensureFog(ctx, profile.id, LayoutStore.load(ctx, profile.id)))
        }
    }
}

private object LayoutStore {
    private const val PREFS = "evodeck_layout"
    private const val KEY = "home_v2"

    /** Карточки удалённых функций («Музыка из памяти», 1.54). */
    private val REMOVED_IDS = setOf("local_music", "music_from_storage")

    private fun key(profileId: String) = "${KEY}_$profileId"

    fun load(ctx: Context, profileId: String): List<HomeWidget> {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = p.getString(key(profileId), null)
            ?: (if (profileId == "p1") p.getString("home_v1", null) else null)
            ?: return defaultLayout
        // Битый JSON целиком — дефолт; битый/неизвестный элемент — пропускается
        // (HomeLayoutParse), остальная раскладка сохраняется.
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return defaultLayout
        val defs = defaultLayout.associateBy { it.id }
        val parsed = HomeLayoutParse.items(arr.length(), defaultLayout) { i ->
            val o = arr.getJSONObject(i)
            val kind = HomeLayoutParse.kindOf(o.optString("kind")) ?: return@items null
            HomeWidget(
                id = o.getString("id"),
                kind = kind,
                title = o.getString("title"),
                subtitle = o.optString("subtitle", ""),
                glyph = o.optString("glyph", "▦"),
                packageName = o.optString("pkg").takeIf { it.isNotBlank() },
                col = o.getInt("col"),
                row = o.getInt("row"),
                spanX = o.getInt("sx"),
                spanY = o.getInt("sy"),
                on = if (o.has("on")) o.getBoolean("on") else null,
                ours = o.optBoolean("ours", false),
                packages = o.optJSONArray("packages")?.let { a ->
                    (0 until a.length()).mapNotNull { j -> a.optString(j).takeIf { it.isNotBlank() } }
                } ?: emptyList()
            ).let { w ->
                val d = defs[w.id]
                if (d != null) w.copy(ours = w.ours || d.ours) else w
            }
        }
        // Удалённая в 1.54 карточка локального плеера могла остаться в сохранённой
        // раскладке (id в старых версиях — см. REMOVED_IDS); убираем и пересохраняем.
        val cleaned = parsed.filterNot { it.id in REMOVED_IDS }
        // «Обогрев руля» (WHEEL_HEAT) влился в «Сиденья и руль» (HomeLayoutParse.migrateComfort).
        val items = HomeLayoutParse.migrateComfort(cleaned)
        if (items.size != parsed.size || items !== cleaned) runCatching { save(ctx, profileId, items) }
        return items
    }

    fun remove(ctx: Context, profileId: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(key(profileId)).apply()
    }

    fun save(ctx: Context, profileId: String, list: List<HomeWidget>) {
        val arr = JSONArray()
        list.forEach { w ->
            arr.put(
                JSONObject().apply {
                    put("id", w.id); put("kind", w.kind.name); put("title", w.title)
                    put("subtitle", w.subtitle); put("glyph", w.glyph)
                    put("pkg", w.packageName ?: ""); put("col", w.col); put("row", w.row)
                    put("sx", w.spanX); put("sy", w.spanY)
                    if (w.on != null) put("on", w.on)
                    put("ours", w.ours)
                    if (w.packages.isNotEmpty()) put("packages", JSONArray(w.packages))
                }
            )
        }
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(key(profileId), arr.toString()).apply()
    }

    /**
     * Разовая миграция: у профилей, сохранённых до появления виджета ПТФ,
     * заменяем «Автозапуск» на «Стоп-сигнал из ПТФ». В «Добавить виджет»
     * автозапуска больше нет (обработчика не было). Если пользователь уже сам добавил ПТФ
     * или удалил автозапуск — ничего не меняем.
     */
    fun ensureFog(ctx: Context, profileId: String, list: List<HomeWidget>): List<HomeWidget> {
        if (list.any { it.id == "fog" }) return list
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val key = "migration_fog_v1_$profileId"
        if (p.getBoolean(key, false)) return list
        val autostart = list.firstOrNull { it.id == "autostart" } ?: return list
        val migrated = list.map {
            if (it.id == "autostart") {
                autostart.copy(
                    id = "fog",
                    kind = WidgetKind.FOG,
                    title = "Стоп-сигнал из ПТФ",
                    subtitle = "Рекуперация → задние ПТФ",
                    glyph = "☀",
                    packageName = null,
                    on = null,
                    ours = true
                )
            } else it
        }
        save(ctx, profileId, migrated)
        p.edit().putBoolean(key, true).apply()
        return migrated
    }
}

/** Activity под Compose-контекстом (тема может обернуть его в ContextWrapper). */
private fun Context.findActivity(): android.app.Activity? {
    var c: Context? = this
    while (c != null) {
        if (c is android.app.Activity) return c
        c = (c as? android.content.ContextWrapper)?.baseContext
    }
    return null
}

private fun overlaps(a: HomeWidget, b: HomeWidget): Boolean = HomeGrid.overlaps(a, b)

private fun fits(w: HomeWidget, others: List<HomeWidget>): Boolean =
    others.none { it.id != w.id && overlaps(w, it) }

/** Ищет место под виджет, при нехватке — уменьшает его, но не ниже minSpan. */
private fun placeWidget(list: List<HomeWidget>, w: HomeWidget): HomeWidget? = HomeGrid.place(list, w)

@Composable
private fun SpaceBackdrop() {
    val stars = remember {
        val rnd = java.util.Random(20261205L)
        List(120) {
            Triple(
                rnd.nextFloat(),
                rnd.nextFloat(),
                0.04f + rnd.nextFloat() * 0.22f
            )
        }
    }
    Canvas(Modifier.fillMaxSize()) {
        drawCircle(
            brush = EvoAurora,
            radius = size.minDimension,
            center = Offset(size.width * 0.22f, size.height * 0.10f)
        )
        drawCircle(
            brush = Brush.radialGradient(
                listOf(Color(0x1F7A4FC8), Color(0x0FA0C8FF), Color.Transparent),
                center = Offset(size.width * 0.86f, size.height * 0.92f),
                radius = size.minDimension * 0.8f
            ),
            radius = size.minDimension * 0.8f,
            center = Offset(size.width * 0.86f, size.height * 0.92f)
        )
        stars.forEach { (x, y, a) ->
            drawCircle(
                color = Color.White.copy(alpha = a),
                radius = 0.6f + a * 4f,
                center = Offset(x * size.width, y * size.height)
            )
        }
    }
}

// ---------------------------------------------------------------- UI

@Composable
private fun HomeScreen(
    start: HomeStart,
    onRail: (RailTarget) -> Unit,
    onWidget: (HomeWidget) -> Unit,
    railBadges: Map<String, String> = emptyMap()
) {
    val ctx = LocalContext.current
    // Только пока экран виден и не чаще 2 Гц: иначе поток машины рекомпозирует весь
    // главный экран (+ обход семантики для системного AccessibilityService) и в фоне.
    val vehicle by VehicleGateway.state.collectAsStateWhenStarted(HOME_VEHICLE_UI_MS)
    val media by MediaMonitor.state.collectAsStateWhenStarted()
    var profile by remember { mutableStateOf(start.profile) }
    var profiles by remember { mutableStateOf(start.profiles) }
    var showProfiles by remember { mutableStateOf(false) }
    var showSupport by remember { mutableStateOf(false) }
    var showAbout by remember { mutableStateOf(false) }
    // Система могла выключить анимации целиком. Не меняем настройку, но один раз
    // фиксируем причину в журнале: «пустой» интерфейс иначе выглядит как баг.
    LaunchedEffect(Unit) {
        val scale = runCatching {
            Settings.Global.getFloat(
                ctx.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f
            )
        }.getOrDefault(1f)
        EvoMotion.warnIfAnimationsOff(scale)
    }
    DisposableEffect(Unit) {
        // Свой держатель у каждого экземпляра: главных экранов бывает несколько, и уход одного не должен гасить поток
        // остальным, голосу, дашборду и сценариям.
        val me = com.evolute.evodeck.core.FeedOwners.unique(MediaMonitor.OWNER_HOME)
        VehicleGateway.start(ctx, owner = me)
        MediaMonitor.start(ctx, me)
        com.evolute.evodeck.scenario.ScenarioRuntime.start(ctx, screen = me)
        onDispose {
            com.evolute.evodeck.scenario.ScenarioRuntime.stop(me)
            MediaMonitor.stop(me)
            VehicleGateway.stop(me)
        }
    }
    // Раскладка стартового профиля уже прочитана. Дальше — только при смене профиля: настройки к этому времени в памяти.
    var startUsed by remember { mutableStateOf(false) }
    var widgets by remember(profile.id) {
        mutableStateOf(
            if (!startUsed && profile.id == start.profile.id) start.widgets
            else LayoutStore.ensureFog(ctx, profile.id, LayoutStore.load(ctx, profile.id))
        )
    }
    LaunchedEffect(Unit) { startUsed = true }
    var edit by remember { mutableStateOf(false) }
    var showAdd by remember { mutableStateOf(false) }
    var sizing by remember { mutableStateOf<HomeWidget?>(null) }

    // Back на лаунчере не должен завершать Activity: onDispose выше остановил бы
    // поток данных, сценарии и голосовой мост. Уводим задачу в фон, как Home.
    // Порядок важен: обработчик, зарегистрированный позже, срабатывает первым,
    // поэтому выход из режима правки — после внешнего.
    BackHandler {
        val act = ctx.findActivity()
        if (act == null || !act.moveTaskToBack(true)) {
            Journal.line("home: Back — moveTaskToBack не сработал, остаюсь на экране")
        }
    }
    BackHandler(enabled = edit) { edit = false }

    fun commit(list: List<HomeWidget>) {
        widgets = list
        LayoutStore.save(ctx, profile.id, list)
    }

    val favScope = rememberCoroutineScope()

    // Список приложений: queryIntentActivities/loadLabel — binder и чтение ресурсов
    // десятков пакетов, в главном потоке это заметный фриз. Диалог — после загрузки.
    fun configureFavorites(w: HomeWidget) = favScope.launch {
        val pm = ctx.packageManager
        val apps = kotlinx.coroutines.withContext(Dispatchers.IO) {
            runCatching {
                pm.queryIntentActivities(
                    android.content.Intent(android.content.Intent.ACTION_MAIN)
                        .addCategory(android.content.Intent.CATEGORY_LAUNCHER), 0
                ).asSequence()
                    .map { it.loadLabel(pm).toString() to it.activityInfo.packageName }
                    .filter { it.second != ctx.packageName }
                    .distinctBy { it.second }
                    .sortedBy { it.first.lowercase() }
                    .toList()
            }.getOrDefault(emptyList())
        }
        if (apps.isEmpty()) return@launch
        val labels = apps.map { it.first }.toTypedArray()
        val checked = BooleanArray(apps.size) { apps[it].second in w.packages }
        val folder = w.kind == WidgetKind.FOLDER
        android.app.AlertDialog.Builder(ctx)
            .setTitle(if (folder) "Папка: выберите приложения" else "Быстрый запуск: выберите приложения")
            .setMultiChoiceItems(labels, checked) { _, i, v -> checked[i] = v }
            .setPositiveButton("Сохранить") { _, _ ->
                val picked = apps.filterIndexed { i, _ -> checked[i] }.map { it.second }
                commit(widgets.map {
                    when {
                        it.id != w.id -> it
                        folder -> HomeGrid.setFolderApps(it, picked)
                        else -> it.copy(packages = picked.take(12))
                    }
                })
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    val zones = remember { DecorZones() }

    Box(modifier = Modifier.fillMaxSize().background(EvoBgGradient)) {
        SpaceBackdrop()
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .padding(10.dp)
                .clip(RoundedCornerShape(28.dp))
                .background(EvoPanelGradient)
                .border(1.dp, EvoLine.copy(alpha = 0.65f), RoundedCornerShape(28.dp))
        ) {
            // Размеры рельсы — те же, что в разделах (DashboardActivity).
            val railMetrics = AppRailModel.metrics(maxWidth.value, maxHeight.value)
            // Декор под контентом панели; в правке и под диалогами — замирает.
            PanelDecor(
                zones = zones,
                running = !edit && !showAdd && !showProfiles && !showSupport && !showAbout,
                modifier = Modifier.matchParentSize()
            )
            Row(modifier = Modifier.fillMaxSize()) {
                AppRail(
                    selectedSection = null,
                    metrics = railMetrics,
                    zones = zones,
                    badges = railBadges,
                    onClick = { target ->
                        if (target == RailTarget.About) showAbout = true else onRail(target)
                    }
                )
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(
                            start = railMetrics.contentStartDp.dp, end = railMetrics.contentEndDp.dp,
                            top = 20.dp, bottom = 24.dp
                        )
                ) {
                    // Шапка: статус вне правки, хром правки — поверх той же высоты.
                    Box(Modifier.fillMaxWidth().height(64.dp)) {
                        HomeHeader(
                            edit = edit,
                            vehicle = vehicle,
                            profile = profile,
                            zones = zones,
                            onDone = { edit = false },
                            onReset = { commit(defaultLayout) },
                            onAdd = { showAdd = true },
                            onProfileClick = { showProfiles = true },
                            onSupportClick = { showSupport = true }
                        )
                    }
                    Spacer(Modifier.height(18.dp))
            WidgetGrid(
                widgets = widgets,
                vehicle = vehicle,
                media = media,
                edit = edit,
                modifier = Modifier.fillMaxSize(),
                onLaunch = onWidget,
                onEnterEdit = { edit = true },
                onMove = { w, dCol, dRow ->
                    HomeGrid.move(widgets, w, dCol, dRow)?.let { commit(it) }
                },
                onResize = { w, spanX, spanY ->
                    val (minX, minY) = HomeGrid.minSpan(w.kind)
                    val sx = spanX.coerceIn(minX.coerceAtMost(COLS - w.col), COLS - w.col)
                    val sy = spanY.coerceIn(minY.coerceAtMost(ROWS - w.row), ROWS - w.row)
                    val resized = w.copy(spanX = sx, spanY = sy)
                    val others = widgets.filter { it.id != w.id }
                    if (fits(resized, others)) commit(widgets.map { if (it.id == w.id) resized else it })
                },
                onRemove = { w -> commit(widgets.filter { it.id != w.id }) },
                onConfigure = { w -> configureFavorites(w) },
                onSize = { w -> sizing = w },
                onMakeFolder = { w ->
                    HomeGrid.toFolder(w, "folder_${System.currentTimeMillis()}")?.let { f ->
                        commit(widgets.map { if (it.id == w.id) f else it })
                        Toast.makeText(ctx, "Папка создана — перетащите на неё другие приложения", Toast.LENGTH_LONG).show()
                    }
                },
                onDuplicate = { w ->
                    val copy = w.copy(
                        id = "${w.id}_${System.currentTimeMillis()}",
                        col = 0,
                        row = 0
                    )
                    val placed = placeWidget(widgets, copy)
                    if (placed != null) {
                        commit(widgets + placed)
                    } else {
                        Toast.makeText(ctx, "Нет свободного места для копии", Toast.LENGTH_SHORT).show()
                    }
                }
            )
                }
            }
        }
    }

    if (showAdd) {
        AddSheet(
            existing = widgets,
            onDismiss = { showAdd = false },
            onAdd = { w ->
                val placed = placeWidget(widgets, w)
                if (placed != null) {
                    commit(widgets + placed)
                } else {
                    Toast.makeText(ctx, "Нет свободного места — уменьшите или удалите виджет", Toast.LENGTH_LONG).show()
                }
                showAdd = false
            }
        )
    }

    sizing?.let { target ->
        // Берём актуальную версию карточки: после изменения она могла сдвинуться.
        val cur = widgets.firstOrNull { it.id == target.id }
        if (cur == null) {
            sizing = null
        } else {
            SizeDialog(
                w = cur,
                widgets = widgets,
                onDismiss = { sizing = null },
                onApply = { sx, sy ->
                    val next = HomeGrid.applyResize(widgets, cur, sx, sy)
                    if (next != null) commit(next)
                    else Toast.makeText(ctx, "Нет места для такого размера", Toast.LENGTH_SHORT).show()
                }
            )
        }
    }

    if (showProfiles) {
        ProfileDialog(
            profiles = profiles,
            active = profile,
            onDismiss = { showProfiles = false },
            onSelect = { p ->
                if (p.id == profile.id) {
                    showProfiles = false
                } else {
                    ProfileStore.activate(ctx, p.id)
                    profile = p
                    showProfiles = false
                    com.evolute.evodeck.scenario.ScenarioRuntime.restart(ctx)
                    com.evolute.evodeck.ui.cluster.ClusterOverlayService.restartIfRunning(ctx)
                }
            },
            onAdd = {
                val p = ProfileStore.add(ctx, "Водитель ${profiles.size + 1}")
                profiles = ProfileStore.list(ctx)
                ProfileStore.activate(ctx, p.id)
                profile = p
                showProfiles = false
                com.evolute.evodeck.scenario.ScenarioRuntime.restart(ctx)
                com.evolute.evodeck.ui.cluster.ClusterOverlayService.restartIfRunning(ctx)
            },
            onRename = { p, name ->
                ProfileStore.rename(ctx, p.id, name)
                profiles = ProfileStore.list(ctx)
                if (profile.id == p.id) profile = ProfileStore.active(ctx)
            },
            onDelete = { p ->
                val before = ProfileStore.active(ctx).id
                if (!ProfileStore.delete(ctx, p.id)) {
                    Toast.makeText(ctx, "Нельзя удалить единственный профиль", Toast.LENGTH_SHORT).show()
                } else {
                    LayoutStore.remove(ctx, p.id)
                    com.evolute.evodeck.scenario.ScenarioRepository(ctx, p.id).delete()
                    com.evolute.evodeck.ui.cluster.ClusterLayoutStore(ctx, p.id).clear()
                    profiles = ProfileStore.list(ctx)
                    profile = ProfileStore.active(ctx)
                    if (before != profile.id) {
                        com.evolute.evodeck.scenario.ScenarioRuntime.restart(ctx)
                        com.evolute.evodeck.ui.cluster.ClusterOverlayService.restartIfRunning(ctx)
                    }
                }
            }
        )
    }

    if (showSupport) SupportDialog(onDismiss = { showSupport = false })
    if (showAbout) AboutDialog(onDismiss = { showAbout = false })
}

@Composable
private fun ProfileDialog(
    profiles: List<DriverProfile>,
    active: DriverProfile,
    onDismiss: () -> Unit,
    onSelect: (DriverProfile) -> Unit,
    onAdd: () -> Unit,
    onRename: (DriverProfile, String) -> Unit,
    onDelete: (DriverProfile) -> Unit
) {
    var renaming by remember { mutableStateOf<DriverProfile?>(null) }
    var text by remember { mutableStateOf("") }
    val ctx = LocalContext.current
    var units by remember { mutableStateOf(Units.mode(ctx)) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = EvoCard,
        title = { Text("Профиль водителя", fontSize = 22.sp, fontWeight = FontWeight.SemiBold, color = EvoFg) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "У каждого профиля набор виджетов и раскладка.",
                    fontSize = 13.sp, color = EvoMuted
                )
                Row(
                    modifier = Modifier.fillMaxWidth().height(48.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(EvoCard2)
                        .border(1.dp, EvoLine, RoundedCornerShape(14.dp))
                        .clickable {
                            val next = if (units == UnitsMode.METRIC) UnitsMode.IMPERIAL else UnitsMode.METRIC
                            Units.set(ctx, next)
                            units = next
                        }
                        .padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Единицы", fontSize = 14.sp, color = EvoMuted, modifier = Modifier.weight(1f))
                    Text(
                        if (units == UnitsMode.METRIC) "км · °C" else "мили · °F",
                        fontSize = 14.sp, fontWeight = FontWeight.Medium, color = EvoAccent
                    )
                }
                profiles.forEach { p ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(56.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(if (p.id == active.id) EvoAccentSoft else EvoCard2)
                            .border(1.dp, if (p.id == active.id) EvoAccent else EvoLine, RoundedCornerShape(14.dp))
                            .clickable { onSelect(p) }
                            .padding(horizontal = 16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            p.name, fontSize = 16.sp, fontWeight = FontWeight.Medium,
                            color = EvoFg, modifier = Modifier.weight(1f)
                        )
                        if (p.id == active.id) {
                            Text("активен", fontSize = 12.sp, color = EvoAccent)
                        } else {
                            TextButton(onClick = { text = p.name; renaming = p }) {
                                Text("Имя", fontSize = 13.sp, color = EvoMuted)
                            }
                            if (profiles.size > 1) {
                                TextButton(onClick = { onDelete(p) }) {
                                    Text("Удалить", fontSize = 13.sp, color = EvoDanger)
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onAdd) { Text("Добавить профиль", color = EvoAccent) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Закрыть", color = EvoMuted) }
        }
    )

    renaming?.let { p ->
        AlertDialog(
            onDismissRequest = { renaming = null },
            containerColor = EvoCard,
            title = { Text("Имя профиля", fontSize = 20.sp, color = EvoFg) },
            text = {
                androidx.compose.foundation.text.BasicTextField(
                    value = text,
                    onValueChange = { text = it.take(24) },
                    singleLine = true,
                    textStyle = androidx.compose.ui.text.TextStyle(
                        color = EvoFg,
                        fontSize = 18.sp
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(EvoCard2)
                        .border(1.dp, EvoLine, RoundedCornerShape(12.dp))
                        .padding(14.dp)
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    if (text.isNotBlank()) onRename(p, text.trim())
                    renaming = null
                }) { Text("Сохранить", color = EvoAccent) }
            },
            dismissButton = {
                TextButton(onClick = { renaming = null }) { Text("Отмена", color = EvoMuted) }
            }
        )
    }
}

/**
 * Верхняя строка главного: вне правки — статус, в правке — хром настройки.
 * Обе живут в одной высоте и сменяются анимацией (появление 150/120 мс).
 */
@Composable
private fun HomeHeader(
    edit: Boolean,
    vehicle: VehicleGateway.State,
    profile: DriverProfile,
    zones: DecorZones,
    onDone: () -> Unit,
    onReset: () -> Unit,
    onAdd: () -> Unit,
    onProfileClick: () -> Unit,
    onSupportClick: () -> Unit
) {
    AnimatedVisibility(
        visible = edit,
        enter = scaleIn(initialScale = 0.7f, animationSpec = tween(EvoMotion.MEDIUM)) +
            fadeIn(tween(EvoMotion.REMOVE_MS)),
        exit = scaleOut(targetScale = 0.85f, animationSpec = tween(EvoMotion.FAST)) +
            fadeOut(tween(EvoMotion.REMOVE_MS))
    ) {
        EditHeader(zones = zones, onDone = onDone, onReset = onReset, onAdd = onAdd)
    }
    AnimatedVisibility(
        visible = !edit,
        enter = fadeIn(tween(EvoMotion.MEDIUM)),
        exit = fadeOut(tween(EvoMotion.FAST))
    ) {
        StatusRow(vehicle, profile, zones, onProfileClick, onSupportClick)
    }
}

@Composable
private fun EditHeader(zones: DecorZones, onDone: () -> Unit, onReset: () -> Unit, onAdd: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().height(64.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Column {
            Text("Настройка экрана", fontSize = 24.sp, fontWeight = FontWeight.SemiBold, color = EvoFg)
            Text("перетащите виджет · стрелки или угол — размер · папка — сложить вместе, приложение на папку — внутрь",
                fontSize = 12.sp, color = EvoMuted)
        }
        Spacer(
            Modifier
                .weight(1f)
                .fillMaxHeight()
                .onGloballyPositioned { zones.top = it.boundsInRoot() }
        )
        SmallButton("Добавить") { onAdd() }
        SmallButton("Сброс") { onReset() }
        SmallButton("Готово", primary = true) { onDone() }
    }
}

@Composable
private fun SmallButton(text: String, primary: Boolean = false, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .height(48.dp)
            .clip(RoundedCornerShape(13.dp))
            .background(if (primary) EvoAccent else EvoGlass)
            .border(1.dp, if (primary) Color.Transparent else EvoLine, RoundedCornerShape(13.dp))
            .clickable { onClick() }
            .padding(horizontal = 20.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text,
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
            color = if (primary) EvoOnAccent else EvoFg
        )
    }
}

private val tnum = TextStyle(fontFeatureSettings = "tnum")
private val ruLocale: Locale = Locale.forLanguageTag("ru")
private val clockFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
private val dateFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("EEEE, d MMMM", ruLocale)

private fun clockNow(): Pair<String, String> {
    val now = LocalDateTime.now()
    return now.format(clockFmt) to now.format(dateFmt)
}

/** «Водитель 1» → «В1», «Анна» → «АН». */
private fun initials(name: String): String {
    val words = name.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    return when {
        words.isEmpty() -> "?"
        words.size == 1 -> words[0].take(2).uppercase(ruLocale)
        else -> (words[0].take(1) + words[1].take(1)).uppercase(ruLocale)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun StatusRow(
    vehicle: VehicleGateway.State,
    profile: DriverProfile,
    zones: DecorZones,
    onProfileClick: () -> Unit,
    onSupportClick: () -> Unit
) {
    val now by produceState(clockNow()) {
        while (true) {
            value = clockNow()
            delay(10_000)
        }
    }
    val soc = vehicle.soc
    val socText = soc?.let { "%.0f".format(it) } ?: "—"
    val speed = vehicle.speedKmh?.toString() ?: "—"
    val power = vehicle.battKw?.let { "%.0f".format(it) } ?: "—"
    val voltage = vehicle.voltage?.let { "%.0f".format(it) } ?: "—"
    val voltageUnit = "В" + (
        ClimateCalibrationRuntime.calibration.value.apply(vehicle.cabinTemp)
            ?.let { " · %.0f°".format(it) } ?: ""
        )

    BoxWithConstraints(Modifier.fillMaxWidth().height(64.dp)) {
        // Узкий экран: сначала прячем второстепенное, чтобы осталось место под декор и чипы.
        val showVoltage = maxWidth >= 900.dp
        val showProfileHint = maxWidth >= 720.dp
        val showPower = maxWidth >= 620.dp
        Row(
            modifier = Modifier.fillMaxSize(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(18.dp)
        ) {
            Column(
                modifier = Modifier
                    .clip(RoundedCornerShape(14.dp))
                    .combinedClickable(onClick = onProfileClick, onLongClick = null)
                    .padding(horizontal = 4.dp, vertical = 2.dp)
            ) {
                Text(
                    now.first, fontSize = 34.sp, fontWeight = FontWeight.SemiBold, color = EvoFg,
                    style = tnum, lineHeight = 36.sp
                )
                Text(now.second, fontSize = 12.sp, color = EvoMuted, maxLines = 1)
            }
            ProfilePill(profile, showProfileHint, onProfileClick)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StatusChip(
                    "Заряд", socText, unit = if (soc != null) "%" else null,
                    dot = if (soc == null) EvoLine else EvoOk,
                    level = soc?.let { (it / 100.0).toFloat().coerceIn(0f, 1f) },
                    levelColor = if (soc != null && soc < 15.0) EvoWarn else EvoOk
                )
                StatusChip("Скорость", speed, unit = if (vehicle.speedKmh != null) "км/ч" else null)
                if (showPower) {
                    StatusChip("Мощность", power, unit = if (vehicle.battKw != null) "кВт" else null)
                }
                if (showVoltage) {
                    StatusChip("ВВБ", voltage, unit = if (vehicle.voltage != null) voltageUnit else null)
                }
            }
            // Свободная часть строки — здесь живёт солнечная система.
            Spacer(
                Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .onGloballyPositioned { zones.top = it.boundsInRoot() }
            )
            SupportButton(onSupportClick)
        }
    }
}

@Composable
private fun SupportButton(onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(48.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(EvoGlass)
            .border(1.dp, EvoLine, RoundedCornerShape(16.dp))
            .clickable(onClickLabel = "Поддержать проект", onClick = onClick)
            .semantics { contentDescription = "Поддержать проект" },
        contentAlignment = Alignment.Center
    ) {
        LineIcon(LineIcons.heart, EvoAccent, 24.dp)
    }
}

@Composable
private fun ProfilePill(profile: DriverProfile, showHint: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .height(52.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(EvoGlass)
            .border(1.dp, EvoLine, RoundedCornerShape(16.dp))
            .clickable { onClick() }
            .padding(start = 8.dp, end = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Box(
            Modifier.size(36.dp).clip(CircleShape).background(EvoAccent),
            contentAlignment = Alignment.Center
        ) {
            Text(initials(profile.name), fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = EvoOnAccent)
        }
        Column(Modifier.widthIn(max = 150.dp)) {
            Text(
                profile.name, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = EvoFg,
                maxLines = 1, overflow = TextOverflow.Ellipsis
            )
            if (showHint) {
                Text("профиль · сменить", fontSize = 11.sp, color = EvoMuted, maxLines = 1)
            }
        }
        LineIcon(LineIcons.chevron, EvoMuted, 15.dp)
    }
}

@Composable
private fun StatusChip(
    label: String,
    value: String,
    unit: String? = null,
    dot: Color? = null,
    level: Float? = null,
    levelColor: Color = EvoOk
) {
    Column(
        modifier = Modifier
            .height(52.dp)
            .widthIn(min = 98.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(EvoGlass)
            .border(1.dp, EvoLine, RoundedCornerShape(16.dp))
            .padding(horizontal = 14.dp),
        verticalArrangement = Arrangement.Center
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (dot != null) {
                Box(Modifier.size(6.dp).clip(CircleShape).background(dot))
                Spacer(Modifier.width(6.dp))
            }
            Text(label, fontSize = 11.sp, color = EvoMuted, maxLines = 1, lineHeight = 14.sp)
        }
        Text(
            buildAnnotatedString {
                append(value)
                if (unit != null) {
                    withStyle(SpanStyle(fontSize = 11.sp, fontWeight = FontWeight.Normal, color = EvoMuted)) {
                        append(" $unit")
                    }
                }
            },
            fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = EvoFg,
            maxLines = 1, style = tnum, lineHeight = 20.sp
        )
        if (level != null) {
            Meter(level, levelColor, Modifier.padding(top = 3.dp).width(70.dp).height(3.dp))
        }
    }
}

/** Тонкая шкала: дорожка EvoLine, заполнение цветом статуса. Значение — плавно (400 мс). */
@Composable
private fun Meter(fraction: Float, color: Color, modifier: Modifier) {
    val shown = animateFloatAsState(
        targetValue = fraction.coerceIn(0f, 1f),
        animationSpec = tween(EvoMotion.METER_MS),
        label = "meter"
    )
    Spacer(modifier.drawBehind {
        val r = CornerRadius(size.height / 2)
        drawRoundRect(EvoLine, cornerRadius = r)
        val w = size.width * shown.value
        if (w > 0f) drawRoundRect(color, size = Size(w, size.height), cornerRadius = r)
    })
}

private data class DragState(val id: String, val startCol: Int, val startRow: Int)
private data class ResizeState(val id: String, val startSpanX: Int, val startSpanY: Int, val dx: Float, val dy: Float)

@Composable
private fun WidgetGrid(
    widgets: List<HomeWidget>,
    vehicle: VehicleGateway.State,
    media: MediaMonitor.State,
    edit: Boolean,
    modifier: Modifier = Modifier,
    onLaunch: (HomeWidget) -> Unit,
    onEnterEdit: () -> Unit,
    onMove: (HomeWidget, Int, Int) -> Unit,
    onResize: (HomeWidget, Int, Int) -> Unit,
    onRemove: (HomeWidget) -> Unit,
    onDuplicate: (HomeWidget) -> Unit,
    onConfigure: (HomeWidget) -> Unit,
    onSize: (HomeWidget) -> Unit,
    onMakeFolder: (HomeWidget) -> Unit
) {
    val density = LocalDensity.current
    val ctx = LocalContext.current
    val fogStore = remember { FogBrakeStore(ctx) }
    val scope = rememberCoroutineScope()
    var drag by remember { mutableStateOf<DragState?>(null) }
    // Смещение пальца: читается только в graphicsLayer, сетка и карточки не пересобираются.
    var dragOffset by remember { mutableStateOf(Offset.Zero) }
    var resize by remember { mutableStateOf<ResizeState?>(null) }
    var removing by remember { mutableStateOf<Set<String>>(emptySet()) }
    // Карточка, только что переставленная перетаскиванием: её «доезд» — от места броска.
    var dragPlaced by remember { mutableStateOf<String?>(null) }
    val cardShape = remember { RoundedCornerShape(CardScale.RADIUS_DP.dp) }

    // Вход в правку: удержание дольше системного и без сдвига пальца (EditHold.kt).
    val hold = remember { EditHold() }
    fun enterEdit() {
        if (!hold.canceled) onEnterEdit()
    }

    /** Удаление: 120 мс на уход карточки, потом коммит — без «прыжка» сетки. */
    fun requestRemove(w: HomeWidget) {
        if (w.id in removing) return
        removing = removing + w.id
        scope.launch {
            delay(EvoMotion.REMOVE_MS.toLong())
            onRemove(w)
            removing = removing - w.id
        }
    }

    BoxWithConstraints(modifier = modifier.trackEditHold(hold)) {
        val gap = if (maxHeight < 600.dp) 8.dp else 12.dp
        val cellW = (maxWidth - gap * (COLS - 1)) / COLS
        val cellH = (maxHeight - gap * (ROWS - 1)) / ROWS
        val gapPx = with(density) { gap.toPx() }
        val cellWPx = with(density) { cellW.toPx() }
        val cellHPx = with(density) { cellH.toPx() }
        val stepX = with(density) { (cellW + gap).toPx() }
        val stepY = with(density) { (cellH + gap).toPx() }

        // Сетка и ghost-рамка цели ресайза. Всё состояние читается только в draw-фазе,
        // поэтому во время перетаскивания угла контент карточек не перестраивается.
        val gridAlpha by animateFloatAsState(
            targetValue = if (edit) 1f else 0f,
            animationSpec = tween(EvoMotion.MEDIUM),
            label = "editGrid"
        )
        if (edit || gridAlpha > 0.01f) {
            Canvas(Modifier.fillMaxSize()) {
                val dash = PathEffect.dashPathEffect(floatArrayOf(8f, 12f))
                for (c in 0..COLS) {
                    val x = (cellWPx + gapPx) * c
                    drawLine(
                        EvoAccentSoft.copy(alpha = EvoAccentSoft.alpha * gridAlpha),
                        Offset(x, 0f), Offset(x, size.height), 1f, pathEffect = dash
                    )
                }
                for (r in 0..ROWS) {
                    val y = (cellHPx + gapPx) * r
                    drawLine(
                        EvoAccentSoft.copy(alpha = EvoAccentSoft.alpha * gridAlpha),
                        Offset(0f, y), Offset(size.width, y), 1f, pathEffect = dash
                    )
                }
                val rs = resize
                val target = rs?.let { state -> widgets.firstOrNull { it.id == state.id } }
                if (rs != null && target != null) {
                    val sx = (target.spanX + (rs.dx / stepX).roundToInt())
                        .coerceIn(1, COLS - target.col)
                    val sy = (target.spanY + (rs.dy / stepY).roundToInt())
                        .coerceIn(1, ROWS - target.row)
                    val left = (cellWPx + gapPx) * target.col
                    val top = (cellHPx + gapPx) * target.row
                    val wpx = cellWPx * sx + gapPx * (sx - 1)
                    val hpx = cellHPx * sy + gapPx * (sy - 1)
                    drawRoundRect(
                        color = EvoAccent.copy(alpha = 0.4f),
                        topLeft = Offset(left, top),
                        size = Size(wpx, hpx),
                        cornerRadius = CornerRadius(22.dp.toPx(), 22.dp.toPx()),
                        style = Stroke(width = 2.dp.toPx(), pathEffect = dash)
                    )
                }
            }
        }

        widgets.forEach { w ->
            key(w.id) {
                val dragging = drag?.id == w.id
                val gone = w.id in removing
                val goneAlpha = animateFloatAsState(
                    targetValue = if (gone) 0f else 1f,
                    animationSpec = tween(EvoMotion.REMOVE_MS),
                    label = "goneAlpha"
                )
                val goneScale = animateFloatAsState(
                    targetValue = if (gone) 0.9f else 1f,
                    animationSpec = tween(EvoMotion.REMOVE_MS),
                    label = "goneScale"
                )

                // Появление: 0.9 → 1 и прозрачность, 200 мс.
                val appear = remember(w.id) { Animatable(0f) }
                LaunchedEffect(w.id) {
                    appear.snapTo(0f)
                    appear.animateTo(1f, tween(EvoMotion.ADD_MS))
                }
                // Ресайз: пока тянем — контент не меняется; на отпускании короткий «вдох».
                val sizePulse = remember(w.id) { Animatable(1f) }
                val sizeAlpha = remember(w.id) { Animatable(1f) }
                LaunchedEffect(w.spanX, w.spanY) {
                    sizePulse.snapTo(0.96f)
                    sizeAlpha.snapTo(0.75f)
                    sizePulse.animateTo(1f, tween(EvoMotion.MEDIUM))
                    sizeAlpha.animateTo(1f, tween(EvoMotion.MEDIUM))
                }
                // FLIP: сетка уже поставила карточку в новую клетку — рисуем её на старой
                // и съезжаем к нулю. После перетаскивания доезд считается от места броска.
                val settle = remember(w.id) { Animatable(Offset.Zero, Offset.VectorConverter) }
                var cell by remember(w.id) { mutableStateOf(IntOffset(w.col, w.row)) }
                LaunchedEffect(w.col, w.row) {
                    val next = IntOffset(w.col, w.row)
                    val old = cell
                    if (old != next) {
                        if (dragPlaced != w.id) {
                            val shift = flipShift(old.x, old.y, next.x, next.y, stepX, stepY)
                            settle.snapTo(Offset(shift.dx, shift.dy))
                            settle.animateTo(Offset.Zero, EvoMotion.position())
                        }
                        dragPlaced = null
                        cell = next
                    }
                }

                Box(
                    modifier = Modifier
                        .offset(
                            x = cellW * w.col + gap * w.col,
                            y = cellH * w.row + gap * w.row
                        )
                        .size(
                            width = cellW * w.spanX + gap * (w.spanX - 1),
                            height = cellH * w.spanY + gap * (w.spanY - 1)
                        )
                        // Поднятая карточка — над соседями и над рамкой цели.
                        .zIndex(if (dragging) 10f else 1f)
                        // Тень — в том же слое, что и сдвиг, без clip: раньше внешний
                        // Modifier.shadow (clip = true) обрезал карточку по исходной клетке,
                        // и она «исчезала», едва палец уводил её со места.
                        .graphicsLayer {
                            clip = false
                            shape = cardShape
                            shadowElevation = if (dragging) 8.dp.toPx() else 0f
                            val appearScale = 0.9f + 0.1f * appear.value
                            val s = appearScale * sizePulse.value * goneScale.value *
                                (if (dragging) 1.04f else 1f)
                            scaleX = s
                            scaleY = s
                            alpha = appear.value * sizeAlpha.value * goneAlpha.value *
                                (if (dragging) 0.95f else 1f)
                            translationX = (if (dragging) dragOffset.x else 0f) + settle.value.x
                            translationY = (if (dragging) dragOffset.y else 0f) + settle.value.y
                        }
                ) {
                    val shown = if (w.kind == WidgetKind.MEDIA && media.hasTrack) {
                        w.copy(
                            title = media.title ?: w.title,
                            subtitle = media.artist ?: media.album ?: "Яндекс Музыка"
                        )
                    } else w
                    // Живой виджет остаётся живым и в режиме правки: ввод перекрывает
                    // прозрачный слой ниже, поэтому тело карточки не подменяется.
                    EditHoldArea(enabled = w.kind != WidgetKind.CLIMATE) {
                        if (w.kind == WidgetKind.CLIMATE) ClimateWidget(
                            w = shown,
                            vehicle = vehicle,
                            onOpenHvac = { onLaunch(w) }
                        ) else if (w.kind == WidgetKind.FOG) FogWidget(
                            w = shown,
                            onToggle = { on ->
                                if (!fogStore.eulaAccepted) {
                                    Toast.makeText(ctx, "Откройте настройки и примите риски", Toast.LENGTH_LONG).show()
                                    onLaunch(w)
                                } else {
                                    val s = fogStore.get().copy(master = on)
                                    fogStore.set(s)
                                    FogBrakeRuntime.holdFeed(ctx, on)
                                    scope.launch(Dispatchers.IO) { FogBrakeRuntime.apply(s) }
                                }
                            },
                            onOpen = { onLaunch(w) },
                            onLongClick = { enterEdit() }
                        ) else if (w.kind == WidgetKind.MEDIA) MediaWidget(
                            w = shown,
                            media = media,
                            onOpen = { onLaunch(w) },
                            onLongClick = { enterEdit() }
                        ) else if (w.kind == WidgetKind.WEATHER) WeatherWidget(
                            w = shown,
                            onLongClick = { enterEdit() }
                        ) else if (w.kind == WidgetKind.QUICK) QuickTogglesWidget(
                            w = shown,
                            onLongClick = { enterEdit() }
                        ) else if (w.kind == WidgetKind.TRIP) TripWidget(
                            w = shown,
                            vehicle = vehicle,
                            onLongClick = { enterEdit() }
                        ) else if (w.kind == WidgetKind.RANGE) RangeWidget(
                            w = shown,
                            vehicle = vehicle,
                            onLongClick = { enterEdit() }
                        ) else if (w.kind == WidgetKind.BRAKE) BrakeWidget(
                            w = shown,
                            vehicle = vehicle,
                            onLongClick = { enterEdit() }
                        ) else if (w.kind == WidgetKind.TIRES) TireWidget(
                            w = shown,
                            vehicle = vehicle,
                            onLongClick = { enterEdit() }
                        ) else if (w.kind == WidgetKind.CHARGE) ChargeWidget(
                            w = shown,
                            vehicle = vehicle,
                            onLongClick = { enterEdit() }
                        ) else if (w.kind == WidgetKind.CAMERA) CameraWidget(
                            w = shown,
                            onOpenSettings = { onLaunch(w) },
                            onLongClick = { enterEdit() }
                        ) else if (w.kind == WidgetKind.FAVORITES) FavoritesWidget(
                            w = shown,
                            onLaunch = { pkg -> onLaunch(w.copy(packageName = pkg)) },
                            onConfigure = { onConfigure(w) },
                            onLongClick = { enterEdit() }
                        ) else if (w.kind == WidgetKind.FOLDER) FolderWidget(
                            w = shown,
                            onLaunch = { pkg -> onLaunch(w.copy(packageName = pkg)) },
                            onConfigure = { onConfigure(w) },
                            onLongClick = { enterEdit() }
                        ) else if (w.kind == WidgetKind.SEATS) SeatsWidget(
                            w = shown,
                            onLongClick = { enterEdit() }
                        ) else if (w.kind == WidgetKind.SEAT) SeatWidget(
                            w = shown,
                            onLongClick = { enterEdit() }
                        ) else if (w.kind == WidgetKind.VOLUME) VolumeWidget(
                            w = shown,
                            onLongClick = { enterEdit() }
                        ) else WidgetCard(
                            w = shown,
                            subtitle = when (w.id) {
                                "car" -> listOfNotNull(
                                    vehicle.soc?.let { "%.0f%%".format(it) },
                                    vehicle.battKw?.let { "%.0f кВт".format(it) },
                                    vehicle.speedKmh?.let { "$it км/ч" },
                                    vehicle.batteryTemp?.let { "%.0f°".format(it) }
                                ).joinToString(" · ").ifBlank { "нет данных" }
                                "climate" -> vehicle.climate?.let { "%.0f°".format(it) } ?: "нет данных"
                                "media" -> when {
                                    media.hasTrack -> media.artist ?: media.album ?: "Яндекс Музыка"
                                    !media.hasAccess -> "Нет доступа к медиа"
                                    else -> "Ничего не играет"
                                }
                                else -> if (w.kind == WidgetKind.FOLDER) HomeGrid.folderSubtitle(w) else shown.subtitle
                            },
                            data = cardData(w, vehicle),
                            art = if (w.kind == WidgetKind.MEDIA) media.art else null,
                            onClick = { if (!edit) onLaunch(w) },
                            onLongClick = { if (!edit) enterEdit() }
                        )
                    }

                    // Слой правки: прозрачный ввод + хром. Тело карточки не подменяется.
                    WidgetEditLayer(
                        w = w,
                        active = edit,
                        onTap = {
                            if (w.kind == WidgetKind.FAVORITES || w.kind == WidgetKind.FOLDER) {
                                onConfigure(w)
                            } else {
                                onSize(w)
                            }
                        },
                        onDragStart = {
                            drag = DragState(w.id, w.col, w.row)
                            dragOffset = Offset.Zero
                        },
                        onDrag = { amount -> dragOffset += amount },
                        onDragEnd = {
                            val cur = drag
                            if (cur != null) {
                                val dCol = (dragOffset.x / stepX).roundToInt()
                                val dRow = (dragOffset.y / stepY).roundToInt()
                                val end = dragOffset
                                // Куда реально встанет карточка (null — ход недопустим: возврат).
                                val dest = if (dCol != 0 || dRow != 0) {
                                    HomeGrid.move(widgets, w, dCol, dRow)
                                        ?.firstOrNull { it.id == w.id }
                                } else null
                                // FLIP от точки броска: в новой клетке карточка должна
                                // остаться там же, где её отпустили, без скачка на шаг сетки.
                                val start = if (dest != null) {
                                    val shift = flipShift(w.col, w.row, dest.col, dest.row, stepX, stepY)
                                    Offset(end.x + shift.dx, end.y + shift.dy)
                                } else end
                                drag = null
                                dragOffset = Offset.Zero
                                dragPlaced = if (dest != null && (dest.col != w.col || dest.row != w.row)) w.id else null
                                // Без кадра с нулевым смещением: settle ставим синхронно.
                                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                    settle.snapTo(start)
                                    settle.animateTo(Offset.Zero, EvoMotion.position())
                                }
                                // onMove зовём и при dest == null: недопустимый ход там no-op
                                // (HomeGrid.move → null), а решение «в папку» принимает onMove.
                                if (dCol != 0 || dRow != 0) onMove(w, dCol, dRow)
                            }
                        },
                        onDragCancel = {
                            val end = dragOffset
                            drag = null
                            dragOffset = Offset.Zero
                            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                settle.snapTo(end)
                                settle.animateTo(Offset.Zero, EvoMotion.position())
                            }
                        },
                        onResizeStart = { resize = ResizeState(w.id, w.spanX, w.spanY, 0f, 0f) },
                        onResize = { dx, dy ->
                            resize = resize?.let { it.copy(dx = it.dx + dx, dy = it.dy + dy) }
                        },
                        onResizeEnd = {
                            val cur = resize
                            resize = null
                            if (cur != null) {
                                onResize(
                                    w,
                                    w.spanX + (cur.dx / stepX).roundToInt(),
                                    w.spanY + (cur.dy / stepY).roundToInt()
                                )
                            }
                        },
                        onResizeCancel = { resize = null },
                        onRemove = { requestRemove(w) },
                        onDuplicate = { onDuplicate(w) },
                        onSize = { onSize(w) },
                        onMakeFolder = if (HomeGrid.isUserApp(w)) ({ onMakeFolder(w) }) else null
                    )
                }
            }
        }

        // Рамка цели перетаскивания: над соседями (zIndex 5), под самой карточкой (10).
        // drag/dragOffset читаются только в draw-фазе — карточки не пересобираются.
        if (edit) {
            Canvas(Modifier.fillMaxSize().zIndex(5f)) {
                val d = drag ?: return@Canvas
                val src = widgets.firstOrNull { it.id == d.id } ?: return@Canvas
                val off = dragOffset
                val dCol = (off.x / stepX).roundToInt()
                val dRow = (off.y / stepY).roundToInt()
                val col = (src.col + dCol).coerceIn(0, COLS - src.spanX)
                val row = (src.row + dRow).coerceIn(0, ROWS - src.spanY)
                val preview = if (dCol != 0 || dRow != 0) HomeGrid.move(widgets, src, dCol, dRow) else widgets
                val corner = CornerRadius(CardScale.RADIUS_DP.dp.toPx(), CardScale.RADIUS_DP.dp.toPx())
                val dash = PathEffect.dashPathEffect(floatArrayOf(14f, 10f))
                fun frame(c: Int, r: Int, sx: Int, sy: Int, color: Color, fill: Float) {
                    val tl = Offset(stepX * c, stepY * r)
                    val sz = Size(cellWPx * sx + gapPx * (sx - 1), cellHPx * sy + gapPx * (sy - 1))
                    drawRoundRect(color.copy(alpha = fill), tl, sz, corner)
                    drawRoundRect(color, tl, sz, corner, style = Stroke(2.dp.toPx(), pathEffect = dash))
                }
                if (preview == null) {
                    // Ход недопустим — красная рамка, при отпускании карточка вернётся.
                    frame(col, row, src.spanX, src.spanY, EvoDanger, 0.12f)
                    return@Canvas
                }
                val placed = preview.firstOrNull { it.id == src.id }
                if (placed == null) {
                    // Бросок в папку: подсвечиваем папку под пальцем.
                    val probe = src.copy(col = col, row = row)
                    widgets.firstOrNull { it.kind == WidgetKind.FOLDER && HomeGrid.overlaps(probe, it) }
                        ?.let { frame(it.col, it.row, it.spanX, it.spanY, EvoAccent, 0.22f) }
                    return@Canvas
                }
                // Обмен: куда уедет сосед.
                preview.forEach { p ->
                    if (p.id == src.id) return@forEach
                    val was = widgets.firstOrNull { it.id == p.id } ?: return@forEach
                    if (was.col != p.col || was.row != p.row) {
                        frame(p.col, p.row, p.spanX, p.spanY, EvoAccent.copy(alpha = 0.55f), 0.10f)
                    }
                }
                frame(placed.col, placed.row, placed.spanX, placed.spanY, EvoAccent, 0.18f)
            }
        }
    }
}

/**
 * Слой режима правки поверх живого виджета: прозрачный ввод перекрывает карточку,
 * а хром (размер, папка, копия, удаление, угол) появляется анимацией 150/120 мс.
 * На 1×1 четыре круглые кнопки не помещаются — там одно «⋯» с теми же действиями.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun WidgetEditLayer(
    w: HomeWidget,
    active: Boolean,
    onTap: () -> Unit,
    onDragStart: () -> Unit,
    onDrag: (Offset) -> Unit,
    onDragEnd: () -> Unit,
    onDragCancel: () -> Unit,
    onResizeStart: () -> Unit,
    onResize: (Float, Float) -> Unit,
    onResizeEnd: () -> Unit,
    onResizeCancel: () -> Unit,
    onRemove: () -> Unit,
    onDuplicate: () -> Unit,
    onSize: () -> Unit,
    onMakeFolder: (() -> Unit)?
) {
    AnimatedVisibility(
        visible = active,
        modifier = Modifier.fillMaxSize(),
        enter = fadeIn(tween(EvoMotion.REMOVE_MS)),
        exit = fadeOut(tween(EvoMotion.FAST))
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .pointerInput(w.id, w.col, w.row) {
                    detectDragGestures(
                        onDragStart = { onDragStart() },
                        onDrag = { change, amount ->
                            change.consume()
                            onDrag(Offset(amount.x, amount.y))
                        },
                        onDragEnd = { onDragEnd() },
                        onDragCancel = { onDragCancel() }
                    )
                }
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onTap
                )
        )
    }
    AnimatedVisibility(
        visible = active,
        modifier = Modifier.fillMaxSize(),
        enter = scaleIn(initialScale = 0.7f, animationSpec = tween(EvoMotion.MEDIUM)) +
            fadeIn(tween(EvoMotion.REMOVE_MS)),
        exit = scaleOut(targetScale = 0.85f, animationSpec = tween(EvoMotion.FAST)) +
            fadeOut(tween(EvoMotion.REMOVE_MS))
    ) {
        Box(Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier.align(Alignment.TopEnd),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                EditIcon(LineIcons.copy, "Копия карточки", onClick = onDuplicate)
                EditIcon(LineIcons.close, "Удалить карточку", danger = true, onClick = onRemove)
            }
            if (w.spanX == 1 && w.spanY == 1) {
                var menu by remember(w.id) { mutableStateOf(false) }
                Box(Modifier.align(Alignment.TopStart)) {
                    EditIcon(LineIcons.more, "Действия с карточкой", onClick = { menu = true })
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(
                            text = { Text("Размер", fontSize = 16.sp, color = EvoFg) },
                            onClick = { menu = false; onSize() }
                        )
                        DropdownMenuItem(
                            text = { Text("Копия", fontSize = 16.sp, color = EvoFg) },
                            onClick = { menu = false; onDuplicate() }
                        )
                        if (onMakeFolder != null) {
                            DropdownMenuItem(
                                text = { Text("В папку", fontSize = 16.sp, color = EvoFg) },
                                onClick = { menu = false; onMakeFolder() }
                            )
                        }
                        DropdownMenuItem(
                            text = { Text("Удалить", fontSize = 16.sp, color = EvoDanger) },
                            onClick = { menu = false; onRemove() }
                        )
                    }
                }
            } else {
                Row(
                    modifier = Modifier.align(Alignment.TopStart),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    EditIcon(LineIcons.resize, "Размер карточки", onClick = onSize)
                    if (onMakeFolder != null) {
                        EditIcon(LineIcons.folder, "Сделать папку", onClick = onMakeFolder)
                    }
                }
            }
            // Ручка ресайза: касание 64 dp, видимая часть 30 dp.
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .size(64.dp)
                    .pointerInput(w.id, w.col, w.row, w.spanX, w.spanY) {
                        detectDragGestures(
                            onDragStart = { onResizeStart() },
                            onDrag = { change, amount ->
                                change.consume()
                                onResize(amount.x, amount.y)
                            },
                            onDragEnd = { onResizeEnd() },
                            onDragCancel = { onResizeCancel() }
                        )
                    },
                contentAlignment = Alignment.Center
            ) {
                Box(
                    Modifier.size(30.dp).clip(RoundedCornerShape(9.dp)).background(EvoAccent),
                    contentAlignment = Alignment.Center
                ) {
                    LineIcon(LineIcons.resizeCorner, EvoOnAccent, 18.dp)
                }
            }
        }
    }
}

/** Круглая кнопка правки с касанием 56 dp и масштабом нажатия (0.94). */
@Composable
private fun EditIcon(
    icon: EvoIcon,
    description: String,
    danger: Boolean = false,
    onClick: () -> Unit
) {
    val interaction = remember { MutableInteractionSource() }
    val press = rememberPressScale(interaction, EvoMotion.PRESS_BUTTON)
    Box(
        modifier = Modifier
            .size(56.dp)
            .graphicsLayer {
                scaleX = press.value
                scaleY = press.value
            }
            .clickable(
                interactionSource = interaction,
                indication = null,
                onClick = onClick
            )
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center
    ) {
        Box(
            Modifier
                .size(36.dp)
                .clip(CircleShape)
                .background(if (danger) EvoDanger else EvoAccent.copy(alpha = 0.85f)),
            contentAlignment = Alignment.Center
        ) {
            LineIcon(icon, EvoOnAccent, 20.dp)
        }
    }
}

@Composable
private fun Badge(text: String, color: Color, fontSp: Float = 10f) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(color.copy(alpha = 0.16f))
            .padding(horizontal = 7.dp, vertical = 3.dp)
    ) {
        Text(text, fontSize = fontSp.sp, color = color, fontWeight = FontWeight.Medium)
    }
}

/** Данные «живых» карточек v2 (крупное значение, шкала, мини-статистика). Только показ. */
@Immutable
private data class CardData(
    val caption: String? = null,
    val meta: String? = null,
    val big: String,
    val bigUnit: String? = null,
    val bigNote: String? = null,
    val level: Float? = null,
    val levelColor: Color = EvoOk,
    val stats: List<Pair<String, String>> = emptyList(),
    /** Иконка по состоянию вместо общей [widgetIcon]. */
    val icon: EvoIcon? = null
)

private fun cardData(w: HomeWidget, v: VehicleGateway.State): CardData? = when (w.kind) {
    WidgetKind.STATUS -> {
        val soc = v.soc
        val fogLamp = (v.raw[VehicleGateway.FOG_LAMP_ID] ?: v.raw[VehicleGateway.FOG_STATUS_ID])
            ?.let { it != 0.0 }
        val fog = FogBrakeRuntime.status.value.kind
        CardData(
            caption = "Evolute i-Space",
            meta = if (GearMapper.known(v.gearSelector, v.reverse))
                "передача ${GearMapper.label(v.gearSelector, v.reverse)}" else null,
            big = soc?.let { "%.0f".format(it) } ?: "—",
            bigUnit = if (soc != null) "%" else null,
            bigNote = "заряд ВВБ",
            level = soc?.let { (it / 100.0).toFloat().coerceIn(0f, 1f) },
            levelColor = if (soc != null && soc < 15.0) EvoWarn else EvoOk,
            stats = listOf(
                "Скорость" to (v.speedKmh?.let { "$it км/ч" } ?: "—"),
                "Мощность" to (v.battKw?.let { "%.0f кВт".format(it) } ?: "—"),
                "Салон" to (ClimateCalibrationRuntime.calibration.value.apply(v.cabinTemp)
                    ?.let { "%.0f °C".format(it) } ?: "—"),
                "ПТФ" to when {
                    fogLamp == true -> "горят"
                    fog.working -> "авто"
                    fog == FogStatusKind.BLOCKED -> "закрыто"
                    fog != FogStatusKind.DISABLED -> "сбой"
                    else -> "—"
                }
            )
        )
    }
    WidgetKind.CLIMATE -> v.climate?.let { CardData(big = "%.0f°".format(it)) }
    WidgetKind.BATTERY -> {
        val soc = v.soc
        CardData(
            caption = "Батарея",
            big = soc?.let { "%.0f".format(it) } ?: "—",
            bigUnit = if (soc != null) "%" else null,
            bigNote = "заряд ВВБ",
            level = soc?.let { (it / 100.0).toFloat().coerceIn(0f, 1f) },
            levelColor = if (soc != null && soc < 15.0) EvoWarn else EvoOk,
            stats = listOf(
                // Самая тёплая ячейка ВВБ; v.batteryTemp — это салон.
                "Температура" to (ChargeState.of(v.raw).cellMaxC?.let { "$it °C" } ?: "—"),
                "Напряжение" to (v.voltage?.let { "%.0f В".format(it) } ?: "—"),
                "Запас" to (v.rangeTotal?.let { "$it км" } ?: "—"),
                "Мощность" to (v.battKw?.let { "%.0f кВт".format(it) } ?: "—")
            )
        )
    }
    WidgetKind.DOORS -> {
        val d = v.doors
        fun state(x: Boolean?): String = when (x) {
            true -> "открыто"
            false -> "закрыто"
            null -> "—"
        }
        CardData(
            caption = "Двери и замок",
            big = if (d.hasData) "${d.openDoors}" else "—",
            bigUnit = if (d.hasData) "откр." else null,
            bigNote = when {
                d.locked == true -> "заперто"
                d.locked == false -> "не заперто"
                else -> "замок: —"
            },
            level = if (d.hasData) (d.openDoors / 4f).coerceIn(0f, 1f) else null,
            levelColor = if (d.anyOpen) EvoWarn else EvoOk,
            stats = listOf(
                "Перед" to "${state(d.fl)} / ${state(d.fr)}",
                "Зад" to "${state(d.rl)} / ${state(d.rr)}",
                "Багажник" to state(d.trunk),
                "Капот" to state(d.frunk)
            ),
            icon = doorIcon(d)
        )
    }
    else -> null
}

@Composable
private fun IconTile(w: HomeWidget, size: Dp = 40.dp, stateIcon: EvoIcon? = null) {
    val pkg = HomeGrid.iconPackage(w)
    if (pkg != null) {
        AppIcon(pkg, size, fallback = w.glyph)
        return
    }
    if (w.kind == WidgetKind.FOLDER && w.packages.isNotEmpty()) {
        AppIcon(w.packages.first(), size, fallback = w.glyph)
        return
    }
    val corner = (size.value * 0.30f).dp
    Box(
        modifier = Modifier
            .size(size)
            .clip(RoundedCornerShape(corner))
            .background(EvoAccent.copy(alpha = 0.10f))
            .border(1.dp, EvoAccent.copy(alpha = 0.16f), RoundedCornerShape(corner)),
        contentAlignment = Alignment.Center
    ) {
        val icon = stateIcon ?: widgetIcon(w)
        // Глиф-иконка занимает ~55% плитки: в большой карточке не «точка», в маленькой не выпирает.
        if (icon != null) LineIcon(icon, EvoAccent, (size.value * 0.55f).dp)
        else Text(w.glyph, fontSize = (size.value * 0.5f).sp, color = EvoAccent, maxLines = 1)
    }
}

/** Плитка 1×1: только иконка 44 dp и заголовок, без бейджа и меты. */
@Composable
private fun TileCard(w: HomeWidget, art: Bitmap?, s: CardSizes) {
    Column(
        modifier = Modifier.fillMaxSize().padding(s.pad.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        if (art != null) {
            Image(
                bitmap = art.asImageBitmap(),
                contentDescription = null,
                modifier = Modifier.size(s.icon1x1Dp.dp).clip(RoundedCornerShape((s.icon1x1Dp * 0.2f).dp)),
                contentScale = ContentScale.Crop
            )
        } else {
            IconTile(w, s.icon1x1Dp.dp)
        }
        Spacer(Modifier.height((s.gap * 0.5f).dp))
        Text(
            w.title,
            fontSize = s.titleSp.sp,
            fontWeight = FontWeight.Medium,
            color = EvoFg,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center
        )
    }
}

/** Широкая строка 2×1: иконка 48, заголовок с подписью слева, значение 32 справа. */
@Composable
private fun WideRowCard(w: HomeWidget, subtitle: String, data: CardData?, art: Bitmap?, s: CardSizes) {
    Row(
        modifier = Modifier.fillMaxSize().padding(s.pad.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (art != null) {
            Image(
                bitmap = art.asImageBitmap(),
                contentDescription = null,
                modifier = Modifier
                    .size(CardScale.WIDE_ROW_ICON_DP.dp)
                    .clip(RoundedCornerShape((CardScale.WIDE_ROW_ICON_DP * 0.2f).dp)),
                contentScale = ContentScale.Crop
            )
        } else {
            IconTile(w, CardScale.WIDE_ROW_ICON_DP.dp, data?.icon)
        }
        Spacer(Modifier.width(s.gap.dp))
        Column(Modifier.weight(1f)) {
            Text(
                w.title,
                fontSize = CardScale.WIDE_ROW_TITLE_SP.sp,
                fontWeight = FontWeight.SemiBold,
                color = EvoFg,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                subtitle,
                fontSize = s.labelSp.sp,
                color = EvoMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (data != null) {
            Row(
                modifier = Modifier.padding(start = s.gap.dp),
                verticalAlignment = Alignment.Bottom
            ) {
                Text(
                    data.big,
                    fontSize = CardScale.WIDE_ROW_VALUE_SP.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = EvoFg,
                    style = tnum,
                    maxLines = 1
                )
                data.bigUnit?.let {
                    Text(
                        it,
                        fontSize = s.labelSp.sp,
                        color = EvoMuted,
                        modifier = Modifier.padding(start = 3.dp, bottom = 3.dp)
                    )
                }
            }
        } else if (w.on != null) {
            Switch(
                checked = w.on,
                onCheckedChange = null,
                modifier = Modifier.scale(1.1f),
                colors = SwitchDefaults.colors(
                    checkedThumbColor = EvoFg,
                    checkedTrackColor = EvoAccent.copy(alpha = 0.45f),
                    checkedBorderColor = Color.Transparent,
                    uncheckedThumbColor = EvoMuted,
                    uncheckedTrackColor = EvoLine,
                    uncheckedBorderColor = Color.Transparent
                )
            )
        }
    }
}

/** Обычная карточка 2×2 и больше: иконка, крупное значение, шкала и статистика. */
@Composable
private fun RegularCard(
    w: HomeWidget,
    subtitle: String,
    data: CardData?,
    art: Bitmap?,
    s: CardSizes,
    cw: Float,
    ch: Float,
    cardWidth: Float
) {
    // Порог — только выбор раскладки: «живое» содержимое, иначе заголовок и подпись.
    val rich = data != null && ch >= 92f
    val showBar = rich && data?.level != null && ch >= 110f
    // 3×2 и шире — статистика в строку; на 2×2 (уже 340 dp) её нет.
    val showStats = rich && data != null && data.stats.isNotEmpty() && ch >= 150f && cardWidth >= 340f
    Box(Modifier.fillMaxSize()) {
    Column(Modifier.fillMaxSize().padding(s.pad.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = s.headerRowDp.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (art != null) {
                val artDp = s.coverDp(cw, ch)
                Image(
                    bitmap = art.asImageBitmap(),
                    contentDescription = null,
                    modifier = Modifier
                        .size(artDp.dp)
                        .clip(RoundedCornerShape((artDp * 0.16f).dp)),
                    contentScale = ContentScale.Crop
                )
            } else {
                IconTile(w, s.iconTileDp.dp, data?.icon)
            }
            if (rich) {
                Spacer(Modifier.width(s.gap.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        w.title, fontSize = s.titleSp.sp, fontWeight = FontWeight.SemiBold,
                        color = EvoFg, maxLines = 1, overflow = TextOverflow.Ellipsis
                    )
                    data?.caption?.let {
                        Text(
                            it, fontSize = s.labelSp.sp, color = EvoMuted,
                            maxLines = 1, overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            } else {
                Spacer(Modifier.weight(1f))
            }
            CardMeta(w, data?.meta, fontSp = s.labelSp)
        }
        Spacer(Modifier.weight(1f))
        if (rich && data != null) {
            Row(verticalAlignment = Alignment.Bottom) {
                Text(
                    data.big, fontSize = s.heroSp.sp,
                    fontWeight = FontWeight.SemiBold, color = EvoFg, style = tnum,
                    lineHeight = (s.heroSp * 1.05f).sp, maxLines = 1
                )
                data.bigUnit?.let {
                    Text(
                        it, fontSize = s.unitSp.sp, color = EvoMuted,
                        modifier = Modifier.padding(start = 3.dp, bottom = (s.heroSp * 0.10f).dp)
                    )
                }
                data.bigNote?.let {
                    Text(
                        it, fontSize = s.labelSp.sp, color = EvoMuted, maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(start = 8.dp, bottom = (s.heroSp * 0.14f).dp)
                    )
                }
            }
            if (showBar) {
                Meter(
                    data.level ?: 0f, data.levelColor,
                    Modifier
                        .padding(
                            top = (s.gap * 0.5f).dp,
                            bottom = if (showStats) 8.dp else 0.dp
                        )
                        .fillMaxWidth()
                        .height(s.meterDp.dp)
                )
            }
            if (showStats) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy((s.gap * 0.5f).dp)
                ) {
                    data.stats.forEach { (k, v) ->
                        Column(Modifier.weight(1f)) {
                            Text(k, fontSize = s.statKeySp.sp, color = EvoMuted, maxLines = 1)
                            Text(
                                v, fontSize = s.statValueSp.sp, fontWeight = FontWeight.SemiBold,
                                color = EvoFg, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                style = tnum
                            )
                        }
                    }
                }
            }
        } else {
            Text(
                w.title, fontSize = s.titleSp.sp, fontWeight = FontWeight.SemiBold, color = EvoFg,
                maxLines = 1, overflow = TextOverflow.Ellipsis
            )
            Text(
                subtitle, fontSize = s.labelSp.sp, color = EvoMuted,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 4.dp, end = if (w.on != null) 64.dp else 0.dp)
            )
        }
    }
    if (w.on != null) {
        Switch(
            checked = w.on,
            onCheckedChange = null,
            modifier = Modifier.align(Alignment.BottomEnd).scale(1.15f),
            colors = SwitchDefaults.colors(
                checkedThumbColor = EvoFg,
                checkedTrackColor = EvoAccent.copy(alpha = 0.45f),
                checkedBorderColor = Color.Transparent,
                uncheckedThumbColor = EvoMuted,
                uncheckedTrackColor = EvoLine,
                uncheckedBorderColor = Color.Transparent
            )
        )
    }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun WidgetCard(
    w: HomeWidget,
    subtitle: String,
    data: CardData?,
    art: Bitmap?,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    val shape = RoundedCornerShape(CardScale.RADIUS_DP.dp)
    val interaction = remember { MutableInteractionSource() }
    val press = rememberPressScale(interaction, EvoMotion.PRESS_CARD)
    Box(
        modifier = Modifier
            .fillMaxSize()
            .graphicsLayer {
                scaleX = press.value
                scaleY = press.value
            }
            .clip(shape)
            .background(EvoGlassGradient)
            .drawBehind {
                // Внутренний верхний блик 1 px, как inset-тень в макете.
                drawLine(EvoFg.copy(alpha = 0.04f), Offset(0f, 0.5f), Offset(size.width, 0.5f), 1f)
            }
            .border(1.dp, EvoLine.copy(alpha = 0.9f), shape)
            .combinedClickable(
                interactionSource = interaction,
                indication = null,
                onClick = onClick,
                onLongClick = onLongClick
            )
            .semantics { contentDescription = "${w.title}: $subtitle" }
    ) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val s = CardScale.of(maxWidth.value, maxHeight.value)
            val cw = (maxWidth.value - s.pad * 2f).coerceAtLeast(1f)
            val ch = (maxHeight.value - s.pad * 2f).coerceAtLeast(1f)
            val wideRow = w.spanX >= 2 && w.spanY == 1
            when {
                s.compact && wideRow -> WideRowCard(w, subtitle, data, art, s)
                s.compact -> TileCard(w, art, s)
                else -> RegularCard(w, subtitle, data, art, s, cw, ch, maxWidth.value)
            }
        }
    }
}

/** Правый верх карточки: бейджи, статус-строка с точкой или стрелка «открыть». */
@Composable
private fun CardMeta(
    w: HomeWidget,
    meta: String?,
    modifier: Modifier = Modifier,
    fontSp: Float = 11.5f
) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (w.ours) Badge("EvoDeck", EvoOk, fontSp)
        val dot = (fontSp * 0.5f).coerceIn(4f, 8f).dp
        if (meta != null) {
            Box(Modifier.size(dot).clip(CircleShape).background(EvoOk))
            Text(meta, fontSize = fontSp.sp, color = EvoMuted, maxLines = 1)
        } else if (!w.ours && w.kind == WidgetKind.APP && w.packageName != null) {
            LineIcon(LineIcons.open, EvoMuted, (fontSp * 1.4f).coerceIn(14f, 22f).dp)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AddSheet(
    existing: List<HomeWidget>,
    onDismiss: () -> Unit,
    onAdd: (HomeWidget) -> Unit
) {
    val ctx = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var apps by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }

    // Список приложений — вне главного потока: binder + loadLabel десятков пакетов.
    LaunchedEffect(Unit) {
        apps = kotlinx.coroutines.withContext(Dispatchers.IO) {
            runCatching {
                val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                ctx.packageManager.queryIntentActivities(intent, 0)
                    .asSequence()
                    .map { it.loadLabel(ctx.packageManager).toString() to it.activityInfo.packageName }
                    .filter { it.second != ctx.packageName }
                    .distinctBy { it.second }
                    .sortedBy { it.first.lowercase() }
                    .toList()
            }.getOrDefault(emptyList())
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        sheetMaxWidth = 1400.dp,
        containerColor = EvoBg
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 28.dp, vertical = 8.dp)) {
            Text("Добавить виджет", fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = EvoFg)
            Spacer(Modifier.height(14.dp))
            Text("Виджеты EvoDeck", fontSize = 12.sp, color = EvoMuted)
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.padding(vertical = 10.dp).horizontalScroll(rememberScrollState())
            ) {
                HomeCatalog.templates.forEach { t ->
                    val placed = HomeCatalog.alreadyPlaced(existing, t)
                    Box(
                        modifier = Modifier
                            .height(86.dp)
                            .width(220.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .background(EvoCard)
                            .border(1.dp, EvoLine, RoundedCornerShape(16.dp))
                            .clickable(enabled = !placed) { onAdd(t) }
                            .padding(14.dp)
                    ) {
                        widgetIcon(t)?.let { LineIcon(it, if (placed) EvoMuted else EvoFg, 24.dp) }
                        Column(Modifier.align(Alignment.BottomStart)) {
                            Text(t.title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = if (placed) EvoMuted else EvoFg)
                            Text(if (placed) "уже на экране" else t.subtitle, fontSize = 11.sp, color = EvoMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
            Text("Приложения", fontSize = 12.sp, color = EvoMuted, modifier = Modifier.padding(top = 6.dp))
            LazyColumn(Modifier.fillMaxWidth().height(320.dp)) {
                items(apps) { (label, pkg) ->
                    val used = existing.any {
                        it.packageName == pkg || (it.kind == WidgetKind.FOLDER && pkg in it.packages)
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(56.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .clickable(enabled = !used) {
                                onAdd(
                                    HomeWidget(
                                        id = "pkg:$pkg",
                                        kind = WidgetKind.APP,
                                        title = label,
                                        subtitle = "приложение",
                                        glyph = label.take(1).uppercase(),
                                        packageName = pkg,
                                        col = 0, row = 0, spanX = 3, spanY = 2
                                    )
                                )
                            }
                            .padding(horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        AppIcon(pkg, 36.dp, fallback = label)
                        Spacer(Modifier.width(12.dp))
                        Text(label, fontSize = 15.sp, color = if (used) EvoMuted else EvoFg)
                        Spacer(Modifier.weight(1f))
                        Text(if (used) "уже добавлено" else "добавить", fontSize = 12.sp, color = EvoMuted)
                    }
                }
            }
        }
    }
}

/**
 * Размер карточки без перетаскивания угла: шаги ширины/высоты и готовые размеры.
 * Недоступные (нет места на сетке) варианты приглушены; при нехватке места
 * на текущей позиции карточка переезжает на ближайшее свободное место.
 */
@Composable
private fun SizeDialog(
    w: HomeWidget,
    widgets: List<HomeWidget>,
    onDismiss: () -> Unit,
    onApply: (Int, Int) -> Unit
) {
    fun can(sx: Int, sy: Int): Boolean =
        sx in 1..COLS && sy in 1..ROWS && (sx != w.spanX || sy != w.spanY) &&
            HomeGrid.resize(widgets, w, sx, sy) != null

    @Composable
    fun Stepper(label: String, value: Int, onMinus: (() -> Unit)?, onPlus: (() -> Unit)?) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, fontSize = 15.sp, color = EvoMuted, modifier = Modifier.width(90.dp))
            TextButton(enabled = onMinus != null, onClick = { onMinus?.invoke() }) {
                LineIcon(LineIcons.minus, if (onMinus != null) EvoAccent else EvoMuted, 24.dp)
            }
            Text(
                "$value", fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = EvoFg,
                modifier = Modifier.width(40.dp), textAlign = androidx.compose.ui.text.style.TextAlign.Center
            )
            TextButton(enabled = onPlus != null, onClick = { onPlus?.invoke() }) {
                LineIcon(LineIcons.plus, if (onPlus != null) EvoAccent else EvoMuted, 24.dp)
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = EvoCard,
        title = { Text("Размер: ${w.title}", fontSize = 20.sp, color = EvoFg, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Stepper(
                    "Ширина", w.spanX,
                    onMinus = if (can(w.spanX - 1, w.spanY)) ({ onApply(w.spanX - 1, w.spanY) }) else null,
                    onPlus = if (can(w.spanX + 1, w.spanY)) ({ onApply(w.spanX + 1, w.spanY) }) else null
                )
                Stepper(
                    "Высота", w.spanY,
                    onMinus = if (can(w.spanX, w.spanY - 1)) ({ onApply(w.spanX, w.spanY - 1) }) else null,
                    onPlus = if (can(w.spanX, w.spanY + 1)) ({ onApply(w.spanX, w.spanY + 1) }) else null
                )
                Text("Готовые размеры (клетки)", fontSize = 12.sp, color = EvoMuted, modifier = Modifier.padding(top = 6.dp))
                HomeGrid.SIZE_PRESETS.chunked(4).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        row.forEach { (sx, sy) ->
                            val current = sx == w.spanX && sy == w.spanY
                            val ok = current || can(sx, sy)
                            Box(
                                modifier = Modifier
                                    .height(44.dp)
                                    .width(72.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(if (current) EvoAccentSoft else EvoCard2)
                                    .border(1.dp, if (current) EvoAccent else EvoLine, RoundedCornerShape(12.dp))
                                    .clickable(enabled = ok && !current) { onApply(sx, sy) },
                                contentAlignment = Alignment.Center
                            ) {
                                Text("$sx×$sy", fontSize = 15.sp, color = if (ok) EvoFg else EvoMuted.copy(alpha = 0.5f))
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Готово", color = EvoAccent) }
        }
    )
}
