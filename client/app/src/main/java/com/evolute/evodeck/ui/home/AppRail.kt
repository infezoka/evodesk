package com.evolute.evodeck.ui.home

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.evolute.evodeck.BuildConfig
import com.evolute.evodeck.DashboardActivity
import com.evolute.evodeck.core.CoverBridge
import com.evolute.evodeck.core.InstallAllowBridge
import com.evolute.evodeck.core.Journal
import com.evolute.evodeck.core.Links
import com.evolute.evodeck.core.InstallAutoGrant
import com.evolute.evodeck.core.LogFixBridge
import com.evolute.evodeck.core.ScriptLogs
import com.evolute.evodeck.core.autostart.SelfLaunch
import com.evolute.evodeck.feature.FeatureCatalog
import com.evolute.evodeck.feature.Kind
import com.evolute.evodeck.ui.theme.EvoAccent
import com.evolute.evodeck.ui.theme.EvoAccentEdge
import com.evolute.evodeck.ui.theme.EvoAccentFill
import com.evolute.evodeck.ui.theme.EvoCard2
import com.evolute.evodeck.ui.theme.EvoFg
import com.evolute.evodeck.ui.theme.EvoIcon
import com.evolute.evodeck.ui.theme.EvoLine
import com.evolute.evodeck.ui.theme.EvoMuted
import com.evolute.evodeck.ui.theme.EvoOk
import com.evolute.evodeck.ui.theme.EvoOnAccent
import com.evolute.evodeck.ui.theme.EvoRailGradient

/**
 * Левое меню EvoDeck — одно на главном экране (HomeActivity) и в разделах
 * (DashboardActivity): те же пункты, порядок, иконки, размеры и подпись версии.
 * Модель без Compose-зависимостей — проверяется unit-тестами (AppRailModelTest).
 */
internal enum class RailIcon { HOME, APPS, TOOL, SOUND, GAUGE, CAR, STATS, SPARK, THANKS }

internal sealed interface RailTarget {
    /** Главный экран (HomeActivity). */
    object Home : RailTarget
    /** Раздел DashboardActivity (значение из [FeatureCatalog.sections]). */
    data class Section(val section: String) : RailTarget
    /** Отдельный экран статистики поездок. */
    object TripStats : RailTarget
    /** «О программе» — версия и QR поддержки проекта. */
    object About : RailTarget
}

internal data class RailEntry(val label: String, val icon: RailIcon, val target: RailTarget)

/**
 * Размеры рельсы по доступной области панели (dp/sp). Экран ГУ 160 dpi, 1 dp ≈ 0,17 мм.
 * Высоту пункта и зазор считает [AppRailModel.metrics].
 */
internal data class RailMetrics(
    val compact: Boolean,
    val dense: Boolean,
    val itemHeightDp: Int,
    val gapDp: Int
) {
    val widthDp: Int get() = if (compact) 84 else 244
    /**
     * Боковые поля сетки главного экрана. Вместе с широкой рельсой — 274 dp, как было при
     * рельсе 214 dp (26 + 34): ширина карточек не меняется, иначе часть из них (климат 4×4,
     * 8×2) теряет кнопку в ряду.
     */
    val contentStartDp: Int get() = if (compact) 26 else 14
    val contentEndDp: Int get() = if (compact) 34 else 16
    val horizontalPaddingDp: Int get() = if (compact) 10 else 8
    val verticalPaddingDp: Int get() = if (dense) 12 else 20
    /** Плашка иконки и сама иконка. */
    val iconBoxDp: Int get() = if (itemHeightDp >= 64) 40 else 34
    val iconDp: Int get() = if (itemHeightDp >= 64) 24 else 20
    /** «Автоматизация» и «Обслуживание» с бейджем влезают в 244 dp без обрезки. */
    val labelSp: Int get() = 18
}

internal object AppRailModel {

    /** Подпись раздела в рельсе (короче, чем заголовок раздела). */
    fun sectionLabel(section: String): String = when (section) {
        FeatureCatalog.S_CLUSTER -> "Приборка"
        else -> section
    }

    fun sectionIcon(section: String): RailIcon = when (section) {
        FeatureCatalog.S_PROGRAMS -> RailIcon.APPS
        FeatureCatalog.S_SERVICE -> RailIcon.TOOL
        FeatureCatalog.S_SOUND -> RailIcon.SOUND
        FeatureCatalog.S_CLUSTER -> RailIcon.GAUGE
        FeatureCatalog.S_CAR -> RailIcon.CAR
        else -> RailIcon.SPARK
    }

    /** Пункты над распоркой: Главная, разделы, «Статистика» перед «Автоматизация». */
    val top: List<RailEntry> = buildList {
        add(RailEntry("Главная", RailIcon.HOME, RailTarget.Home))
        FeatureCatalog.sections.forEach { s ->
            if (s == FeatureCatalog.S_DATA) add(RailEntry("Статистика", RailIcon.STATS, RailTarget.TripStats))
            add(RailEntry(sectionLabel(s), sectionIcon(s), RailTarget.Section(s)))
        }
    }

    /** Пункт под распоркой. */
    val bottom: RailEntry = RailEntry("О программе", RailIcon.THANKS, RailTarget.About)

    val all: List<RailEntry> get() = top + bottom

    /**
     * Активный пункт: [selectedSection] == null — главный экран («Главная»),
     * иначе — выбранный раздел.
     */
    fun isActive(entry: RailEntry, selectedSection: String?): Boolean = when (val t = entry.target) {
        RailTarget.Home -> selectedSection == null
        is RailTarget.Section -> t.section == selectedSection
        else -> false
    }

    /**
     * 1920×1080 mdpi — широкая рельса с подписями; 1280×720 hdpi и уже — только иконки.
     * Полосы SystemUI то есть, то скрыты, поэтому высота пункта не фиксирована: пункты
     * делят доступную высоту, но не выше [MAX_ITEM_DP] и не ниже [MIN_ITEM_DP].
     */
    fun metrics(maxWidthDp: Float, maxHeightDp: Float): RailMetrics {
        val compact = maxWidthDp < 1000f
        val dense = maxHeightDp < 820f
        // Что останется пунктам и зазорам после отступов рельсы и шапки с логотипом.
        val free = maxHeightDp - (if (dense) 24 else 40) - headerDp(compact, dense)
        fun itemFor(gap: Int): Int = ((free - gap * GAPS) / all.size).toInt()
        val gap = if (dense) 6 else 8
        val item = itemFor(gap)
        return when {
            itemFor(ROOMY_GAP_DP) >= MAX_ITEM_DP -> RailMetrics(compact, dense, MAX_ITEM_DP, ROOMY_GAP_DP)
            item >= MIN_ITEM_DP -> RailMetrics(compact, dense, item.coerceAtMost(MAX_ITEM_DP), gap)
            else -> RailMetrics(compact, dense, MIN_ITEM_DP, 4)
        }
    }

    /** Цель и зазор из `docs/ARCHITECTURE.md`: 88 и 12 px (на ГУ 1 px = 1 dp). */
    const val MAX_ITEM_DP = 88
    const val ROOMY_GAP_DP = 12
    const val MIN_ITEM_DP = 48

    /** Зазоры в колонке рельсы: шапка, все пункты и распорка. */
    private val GAPS: Int get() = all.size + 1

    /** Высота шапки с логотипом, с запасом на крупный системный шрифт. */
    fun headerDp(compact: Boolean, dense: Boolean): Int =
        if (compact) (if (dense) 38 else 44) else (if (dense) 60 else 66)

    fun versionLabel(versionName: String, channel: String): String = "v$versionName · $channel"

    /**
     * Бейджи рельсы: по каждому разделу — число включённых тумблеров ([Kind.TOGGLE]),
     * только если их больше нуля. Общая функция для HomeActivity и DashboardActivity.
     */
    fun badges(toggleStates: Map<String, Boolean>): Map<String, String> =
        FeatureCatalog.sections.mapNotNull { s ->
            val on = FeatureCatalog.bySection(s).count { it.kind == Kind.TOGGLE && toggleStates[it.id] == true }
            if (on > 0) s to "$on" else null
        }.toMap()
}

/** Состояние тумблеров для бейджей рельсы (дёшево: только SharedPreferences). */
internal object AppRailState {

    /**
     * То же, что DashboardActivity показывает в тумблерах: `features`/`f_<id>`, а для
     * функций с отдельным хранилищем — их isEnabled (там отдельные значения по умолчанию).
     */
    fun toggleStates(ctx: Context): Map<String, Boolean> {
        val prefs = ctx.getSharedPreferences("features", Context.MODE_PRIVATE)
        val m = HashMap<String, Boolean>()
        FeatureCatalog.features.filter { it.kind == Kind.TOGGLE }.forEach {
            m[it.id] = prefs.getBoolean("f_${it.id}", false)
        }
        m[SelfLaunch.FEATURE_ID] = SelfLaunch.isEnabled(ctx)
        m[ScriptLogs.FEATURE_ID] = ScriptLogs.isEnabled(ctx)
        m[InstallAutoGrant.FEATURE_ID] = InstallAutoGrant.isEnabled(ctx)
        m[InstallAllowBridge.FEATURE_ID] = InstallAllowBridge.isEnabled(ctx)
        m[LogFixBridge.FEATURE_ID] = LogFixBridge.isEnabled(ctx)
        m[CoverBridge.FEATURE_ID] = CoverBridge.isEnabled(ctx)
        return m
    }

    fun badges(ctx: Context): Map<String, String> =
        runCatching { AppRailModel.badges(toggleStates(ctx)) }.getOrDefault(emptyMap())
}

/** Действия рельсы, общие для обоих экранов. */
internal object AppRailActions {

    fun openSection(activity: Activity, section: String) {
        runCatching {
            activity.startActivity(
                Intent(activity, DashboardActivity::class.java)
                    .putExtra(DashboardActivity.EXTRA_SECTION, section)
            )
        }.onFailure { Journal.line("rail: раздел $section не открылся: ${it.message}") }
    }

    fun openTripStats(activity: Activity) {
        runCatching {
            activity.startActivity(Intent(activity, com.evolute.evodeck.ui.stats.TripStatsActivity::class.java))
        }.onFailure { Journal.line("rail: статистика не открылась: ${it.message}") }
    }

    /** «Поддержать проект»: браузер, а если его на ГУ нет — показать ссылку текстом. */
    fun openThanks(activity: Activity) {
        val url = Links.THANKS_URL
        Journal.line("thanks: открываю $url")
        runCatching {
            activity.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }.onFailure {
            Journal.line("thanks: браузер не открылся: ${it.message}")
            AlertDialog.Builder(activity)
                .setTitle("Спасибо за поддержку!")
                .setMessage("Браузер на ГУ не найден. Откройте ссылку на телефоне:\n\n" + Links.display(url))
                .setPositiveButton("OK", null)
                .show()
        }
    }
}

internal fun RailIcon.icon(): EvoIcon = when (this) {
    RailIcon.HOME -> LineIcons.home
    RailIcon.APPS -> LineIcons.apps
    RailIcon.TOOL -> LineIcons.tool
    RailIcon.SOUND -> LineIcons.sound
    RailIcon.GAUGE -> LineIcons.gauge
    RailIcon.CAR -> LineIcons.car
    RailIcon.STATS -> LineIcons.stats
    RailIcon.SPARK -> LineIcons.spark
    RailIcon.THANKS -> LineIcons.heart
}

/**
 * Рельса для обоих экранов.
 * @param selectedSection null — главный экран, иначе выбранный раздел Dashboard.
 * @param badges подпись-бейдж по разделу (например, число включённых функций).
 * @param onClick обработка клика; экран решает, что делать с [RailTarget].
 */
@Composable
internal fun AppRail(
    selectedSection: String?,
    metrics: RailMetrics,
    zones: DecorZones,
    badges: Map<String, String> = emptyMap(),
    onClick: (RailTarget) -> Unit
) {
    val compact = metrics.compact
    val dense = metrics.dense
    // У рельсы из иконок нет места под чёрную дыру — убираем зону декора.
    LaunchedEffect(compact) { if (compact) zones.rail = Rect.Zero }
    Column(
        modifier = Modifier
            .width(metrics.widthDp.dp)
            .fillMaxHeight()
            .background(EvoRailGradient)
            .drawBehind {
                val x = size.width - 0.5f
                drawLine(EvoLine.copy(alpha = 0.45f), Offset(x, 0f), Offset(x, size.height), 1.dp.toPx())
            }
            .padding(horizontal = metrics.horizontalPaddingDp.dp, vertical = metrics.verticalPaddingDp.dp),
        verticalArrangement = Arrangement.spacedBy(metrics.gapDp.dp),
        horizontalAlignment = if (compact) Alignment.CenterHorizontally else Alignment.Start
    ) {
        if (compact) {
            OrbitLogo(30.dp, Modifier.padding(top = 2.dp, bottom = if (dense) 6.dp else 12.dp))
        } else {
            Row(
                modifier = Modifier.padding(start = 10.dp, end = 10.dp, top = 2.dp, bottom = if (dense) 8.dp else 14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OrbitLogo(30.dp)
                Spacer(Modifier.width(11.dp))
                Column {
                    Text("EvoDeck", fontSize = 19.sp, fontWeight = FontWeight.SemiBold, color = EvoFg)
                    Text(
                        AppRailModel.versionLabel(BuildConfig.VERSION_NAME, BuildConfig.CHANNEL),
                        fontSize = 11.sp, color = EvoMuted, maxLines = 1, overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
        AppRailModel.top.forEach { e ->
            val section = (e.target as? RailTarget.Section)?.section
            AppRailItem(
                label = e.label,
                icon = e.icon.icon(),
                active = AppRailModel.isActive(e, selectedSection),
                metrics = metrics,
                badge = section?.let { badges[it] }
            ) { onClick(e.target) }
        }
        // Пустой низ рельсы — место для чёрной дыры (только у широкой рельсы).
        Spacer(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .then(
                    if (compact) Modifier
                    else Modifier.onGloballyPositioned { zones.rail = it.boundsInRoot() }
                )
        )
        val b = AppRailModel.bottom
        AppRailItem(b.label, b.icon.icon(), active = false, metrics = metrics, badge = null) {
            onClick(b.target)
        }
    }
}

@Composable
private fun AppRailItem(
    label: String,
    icon: EvoIcon,
    active: Boolean,
    metrics: RailMetrics,
    badge: String?,
    onClick: () -> Unit
) {
    val compact = metrics.compact
    val shape = RoundedCornerShape(16.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(metrics.itemHeightDp.dp)
            .clip(shape)
            .background(if (active) EvoAccentFill else Color.Transparent)
            .border(1.dp, if (active) EvoAccentEdge else Color.Transparent, shape)
            .clickable { onClick() }
            .padding(horizontal = if (compact) 0.dp else 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = if (compact) Arrangement.Center else Arrangement.Start
    ) {
        Box(
            modifier = Modifier
                .size(metrics.iconBoxDp.dp)
                .clip(RoundedCornerShape(11.dp))
                .background(if (active) EvoAccent else EvoCard2.copy(alpha = 0.85f)),
            contentAlignment = Alignment.Center
        ) {
            LineIcon(icon, if (active) EvoOnAccent else EvoMuted, metrics.iconDp.dp)
        }
        if (!compact) {
            Spacer(Modifier.width(10.dp))
            Text(
                label,
                fontSize = metrics.labelSp.sp,
                color = if (active) EvoFg else EvoMuted,
                fontWeight = if (active) FontWeight.Medium else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            if (badge != null) {
                Spacer(Modifier.width(6.dp))
                Box(
                    Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(EvoOk.copy(alpha = 0.16f))
                        .padding(horizontal = 7.dp, vertical = 3.dp)
                ) {
                    Text(badge, fontSize = 13.sp, color = EvoOk, fontWeight = FontWeight.Medium, maxLines = 1)
                }
            }
        }
    }
}
