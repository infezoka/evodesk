package com.evolute.evodeck.core

import android.content.Context
import java.io.File

/**
 * Режим езды, приоритет тяги и яркость приборки через вендорский
 * `ISeresPlatformAdapter` напрямую из процесса EvoDeck ([PlatformAdapterClient]).
 * Нативно и без агента в голосовом процессе.
 *
 * Команды: `drive cycle | drive 1|2|3`, `power toggle | power 1|4`,
 * `cluster get | cluster 0..100`, `status`.
 */
object CarModeBridge {

    /** Порог яркости приборки 0..100 (см. [com.evolute.evodeck.core.cluster.ClusterDim]). */
    private const val KEY_DRIVE = "ID_SETTING_DRIVE_MODE"
    private const val KEY_DRIVE_CHECK = "ID_SETTING_CHECK_DRIVE_MODE"
    private const val KEY_POWER = "ID_VCH_POWER_MODE"
    private const val KEY_CLUSTER = "ID_IC_BRIGHTNESS"

    /** Выполнить команду (вызывать с IO-потока: bind/транзакции). Возвращает строку-итог. */
    fun send(ctx: Context, cmd: String): String {
        val app = ctx.applicationContext
        val safe = cmd.filter { it.isLetterOrDigit() || it == ' ' }.trim()
        if (safe.isEmpty()) return ""
        val res = runCatching { exec(app, safe) }.getOrElse {
            "APPLY_FAIL evo-carmode ${it.message ?: it.javaClass.simpleName}"
        }
        log(app, "cmd $safe -> $res")
        return res
    }

    private fun exec(ctx: Context, cmd: String): String {
        val p = cmd.split(Regex("\\s+")).filter { it.isNotEmpty() }
        return when (p.firstOrNull()) {
            "drive" -> {
                val cur = get(ctx, KEY_DRIVE).trim()
                val next = if (p.getOrNull(1) == "cycle") {
                    when (cur) {
                        "3" -> "2"
                        "2" -> "1"
                        "1" -> "3"
                        else -> "3"
                    }
                } else {
                    p.getOrNull(1).orEmpty()
                }
                if (next !in setOf("1", "2", "3")) return "APPLY_FAIL evo-carmode drive: неверное значение"
                val r = PlatformAdapterClient.set(ctx, KEY_DRIVE, next)
                val now = readBack(ctx, KEY_DRIVE, KEY_DRIVE_CHECK)
                val line = "APPLY_OK evo-carmode drive $cur -> $next now=$now ret=${r.actual ?: "null"}"
                if (r.ok) line else "APPLY_FAIL evo-carmode drive ${r.note}"
            }
            "power" -> {
                val cur = get(ctx, KEY_POWER).trim()
                val next = if (p.getOrNull(1) == "toggle") {
                    if (cur == "4") "1" else "4"
                } else {
                    p.getOrNull(1).orEmpty()
                }
                if (next !in setOf("1", "4")) return "APPLY_FAIL evo-carmode power: неверное значение"
                val r = PlatformAdapterClient.set(ctx, KEY_POWER, next)
                val now = get(ctx, KEY_POWER).trim()
                val line = "APPLY_OK evo-carmode power $cur -> $next now=$now ret=${r.actual ?: "null"}"
                if (r.ok) line else "APPLY_FAIL evo-carmode power ${r.note}"
            }
            "cluster" -> {
                val cur = get(ctx, KEY_CLUSTER).trim()
                if (p.getOrNull(1) == "get" || p.getOrNull(1) == null) {
                    return "APPLY_OK evo-carmode cluster $cur now=${cur.ifEmpty { "100" }}"
                }
                val n = p.getOrNull(1)?.toIntOrNull()?.coerceIn(0, 100) ?: 100
                val r = PlatformAdapterClient.set(ctx, KEY_CLUSTER, n.toString())
                val now = get(ctx, KEY_CLUSTER).trim()
                val effective = now.toIntOrNull()?.takeIf { it in 0..100 }?.toString()
                    ?: r.actual?.toIntOrNull()?.takeIf { it in 0..100 }?.toString()
                    ?: n.toString()
                val line = "APPLY_OK evo-carmode cluster $cur -> $n now=$effective ret=${r.actual ?: "null"}"
                if (r.ok) line else "APPLY_FAIL evo-carmode cluster ${r.note}"
            }
            "status" -> {
                val drive = get(ctx, KEY_DRIVE).trim()
                val power = get(ctx, KEY_POWER).trim()
                val cluster = get(ctx, KEY_CLUSTER).trim()
                "APPLY_OK evo-carmode status drive=$drive power=$power cluster=$cluster"
            }
            else -> "APPLY_FAIL evo-carmode unknown cmd: $cmd"
        }
    }

    private fun get(ctx: Context, key: String): String =
        PlatformAdapterClient.get(ctx, key)?.trim().orEmpty()

    /** После set драйв-режим читаем по CHECK-ключу, если основной отдаёт пусто/0. */
    private fun readBack(ctx: Context, key: String, checkKey: String): String {
        val v = get(ctx, key)
        if (v.isNotEmpty() && v != "0") return v
        val c = get(ctx, checkKey)
        return if (c.isNotEmpty() && c != "0") c else v
    }

    /** Строка в тот же журнал (попадает в пакет логов). */
    internal fun note(ctx: Context, msg: String) = log(ctx.applicationContext, msg)

    private fun log(ctx: Context, msg: String) {
        runCatching {
            val f = File(ctx.filesDir, "carmode-bridge.log")
            if (f.length() > 32 * 1024) f.writeText("")
            f.appendText("${System.currentTimeMillis()} $msg\n")
        }
    }
}
