package com.evolute.evodeck.core

import android.content.Context
import com.evolute.evodeck.core.avas.AvasBridge
import com.evolute.evodeck.core.wheel.WheelApply
import com.evolute.evodeck.core.wheel.WheelLog
import com.evolute.evodeck.feature.Feature
import com.evolute.evodeck.feature.Kind

class CapabilityException(message: String) : IllegalStateException(message)

/**
 * Обёртка над Applier: preflight по requires, выполнение и watchdog/rollback
 * для известных целей. Это первый шаг к Capability-реестру из ARCHITECTURE §3.
 */
object CapabilityExecutor {

    private const val WHEEL = "wheel_remap"
    private const val SYSTEM_SERVICE = "com.core.system.service"
    const val SOURCE_BOOT = "boot"

    /** [source] — кто просит: для кнопок руля пишется в журнал и в agent.log. */
    fun apply(
        ctx: Context,
        feature: Feature,
        on: Boolean,
        deadline: Deadline = Deadline.NONE,
        source: String = "ui"
    ): String {
        val problems = preflight(ctx, feature, deadline)
        if (problems.isNotEmpty()) {
            throw CapabilityException(problems.joinToString("; "))
        }
        if (feature.id == WHEEL) return applyWheel(ctx, feature, on, deadline, source)
        if (feature.id == InstallAutoGrant.FEATURE_ID) return InstallAutoGrant.apply(ctx, on)
        return try {
            Applier.applyFeature(ctx, feature, on, deadline)
        } catch (t: Throwable) {
            val rb = rollback(ctx, feature, on, deadline, source)
            val suffix = if (rb != null) "; откат: ${rb.take(120)}" else ""
            throw CapabilityException("${t.message ?: "ошибка"}$suffix")
        }
    }

    /** Кнопки руля: откат — только если помощника точно нет (см. [WheelApply]). */
    private fun applyWheel(
        ctx: Context,
        feature: Feature,
        on: Boolean,
        deadline: Deadline,
        source: String
    ): String = try {
        WheelApply.execute(
            on = on,
            source = source,
            run = { state, from ->
                val tagged = feature.copy(onArgs = feature.onArgs + from, offArgs = feature.offArgs + from)
                Applier.applyFeature(ctx, tagged, state, deadline)
            },
            probe = { WheelApply.parse(Applier.shell(ctx, WheelApply.PROBE_CMD, deadline)) },
            pause = { deadline.pause(it) },
            log = WheelLog::add
        )
    } catch (e: WheelApply.Failure) {
        throw CapabilityException(e.message ?: "ошибка")
    }

    /** Для ACTION-скриптов: preflight, затем произвольное выполнение без rollback. */
    fun runAction(ctx: Context, feature: Feature, block: () -> String): String {
        val problems = preflight(ctx, feature)
        if (problems.isNotEmpty()) {
            throw CapabilityException(problems.joinToString("; "))
        }
        return block()
    }

    fun preflight(
        ctx: Context,
        feature: Feature,
        deadline: Deadline = Deadline.NONE
    ): List<String> {
        val problems = LinkedHashSet<String>()
        for (req in feature.requires) {
            when {
                req.contains("root ADB", ignoreCase = true) ||
                    req.contains("ADB включён", ignoreCase = true) -> {
                    if (!Applier.adbReady(ctx, deadline)) problems.add("нет root ADB")
                }
                req.contains(SYSTEM_SERVICE, ignoreCase = true) -> {
                    if (pidOf(ctx, SYSTEM_SERVICE, deadline).isEmpty()) problems.add("нет $SYSTEM_SERVICE")
                }
                // VIN, Cluster API, CarProperty, FogBrake, климат, 12 В, CAN,
                // версия Музыки проверяются в диалогах/на месте.
                else -> Unit
            }
        }
        return problems.toList()
    }

    /** Для тумблеров откат — это тот же applyFeature(off); действия не откатываем автоматически. */
    private fun rollback(
        ctx: Context,
        feature: Feature,
        on: Boolean,
        deadline: Deadline,
        source: String
    ): String? {
        if (!on || feature.kind != Kind.TOGGLE) return null
        if (feature.id == InstallAutoGrant.FEATURE_ID) return null
        if (feature.id == CoverBridge.FEATURE_ID) return null
        // Загрузка возвращает уже включённое: откат выключил бы его, хотя тумблер стоит. Дотянет хранитель.
        if (source == SOURCE_BOOT) return null
        // Повторное «вкл» через API при уже включённом тумблере: откат сам включил бы AVAS, повторит AvasKeeper.
        if (source == "api" && feature.id == AvasBridge.FEATURE_ID && AvasBridge.enabled(ctx)) return null
        return runCatching { Applier.applyFeature(ctx, feature, false, deadline) }.getOrNull()
    }

    private fun pidOf(ctx: Context, pkg: String, deadline: Deadline): String =
        runCatching {
            Applier.shell(ctx, "pidof $pkg 2>/dev/null | awk '{print \$1}'", deadline).trim()
        }.getOrDefault("")
}
