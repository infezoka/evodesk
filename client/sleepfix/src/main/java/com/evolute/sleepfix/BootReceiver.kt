package com.evolute.sleepfix

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * После загрузки ГУ: отменить задание 808 и, при необходимости, запустить обрезку.
 *
 * Отмена действует до следующей загрузки: система каждый раз планирует задание заново.
 * Поэтому обработчик обязателен на каждом старте, а не разово.
 *
 * Работа идёт только при включённом «Автозапуске при загрузке» (по умолчанию включён);
 * проверка — в [BootFix]. Экран приложение не открывает никогда: после загрузки ничего
 * не всплывает поверх лаунчера.
 *
 * Работа идёт в отдельном потоке под `goAsync()`. Broadcast отпускается сразу после отмены
 * задания 808: BOOT_COMPLETED доставляется приложениям по очереди, и долгий обработчик
 * задерживал бы остальных. Обрезка после этого — пара коротких команд.
 *
 * Весь обработчик укладывается в общий срок [Deadline.BOOT_BUDGET_MS] (лимит broadcast — 60 с).
 * Никаких служб, будильников и wakelock.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val deadline = Deadline.after(Deadline.BOOT_BUDGET_MS)
        val pending = goAsync()
        val finished = AtomicBoolean(false)
        fun finish() {
            if (finished.compareAndSet(false, true)) runCatching { pending.finish() }
        }
        val ctx = context.applicationContext
        thread(name = "sleepfix-boot") {
            val log = SleepLog.get(ctx)
            try {
                BootFix.run(Settings(ctx).autostart, log) {
                    log.line("boot: BOOT_COMPLETED")
                    Bridge(ctx, Bridge.BOOT_SHELL_TIMEOUT_MS) { log.line(it) }.use { bridge ->
                        val adb = runCatching { bridge.ensureAdb(deadline) }
                            .onFailure { log.err("boot: локальный ADB", it) }
                            .getOrNull()
                        if (adb == null) {
                            finish()
                            log.line("boot: без локального ADB задание 808 не отменено — откройте SleepFix")
                            return@use
                        }
                        runCatching {
                            Maintenance.apply(adb, force = false, log, reason = "boot", deadline = deadline) {
                                // Отпустить broadcast сразу после отмены, не доводя до лимита 60 с.
                                finish()
                            }
                        }.onFailure { log.err("boot: обслуживание", it) }
                    }
                }
            } catch (t: Throwable) {
                log.err("boot", t)
            } finally {
                finish()
                if (deadline.expired) log.line("boot: общий срок ${Deadline.BOOT_BUDGET_MS / 1000} с вышел")
            }
        }
    }
}
