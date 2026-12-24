package com.evolute.evodeck.core.dim

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Чистые функции «Затемнения экрана»: диапазон, альфа, решение apply, порядок команд, R. */
class ScreenDimTest {

    @Test
    fun `range is 0 to 90 and default is off`() {
        assertEquals(0, ScreenDim.MIN_PERCENT)
        assertEquals(90, ScreenDim.MAX_PERCENT)
        assertEquals(0, ScreenDim.DEFAULT_PERCENT)
        assertFalse(ScreenDim.isActive(ScreenDim.DEFAULT_PERCENT))
    }

    @Test
    fun `clamp keeps percent in range`() {
        assertEquals(0, ScreenDim.clamp(-5))
        assertEquals(0, ScreenDim.clamp(0))
        assertEquals(1, ScreenDim.clamp(1))
        assertEquals(45, ScreenDim.clamp(45))
        assertEquals(80, ScreenDim.clamp(80))
        assertEquals(90, ScreenDim.clamp(90))
        assertEquals("сохранённые 95 прошлых версий", 90, ScreenDim.clamp(95))
        assertEquals(90, ScreenDim.clamp(99))
        assertEquals(90, ScreenDim.clamp(100))
        assertEquals(90, ScreenDim.clamp(Int.MAX_VALUE))
        assertEquals(0, ScreenDim.clamp(Int.MIN_VALUE))
    }

    @Test
    fun `float clamp rounds and rejects nan`() {
        assertEquals(12, ScreenDim.clamp(12.4f))
        assertEquals(13, ScreenDim.clamp(12.6f))
        assertEquals(90, ScreenDim.clamp(99.9f))
        assertEquals(0, ScreenDim.clamp(-0.4f))
        assertEquals(0, ScreenDim.clamp(Float.NaN))
        assertEquals(0, ScreenDim.clamp(Float.POSITIVE_INFINITY))
    }

    @Test
    fun `zero is off, anything above is active`() {
        assertFalse(ScreenDim.isActive(0))
        assertFalse(ScreenDim.isActive(-10))
        assertTrue(ScreenDim.isActive(1))
        assertTrue(ScreenDim.isActive(80))
        assertTrue(ScreenDim.isActive(90))
        assertTrue(ScreenDim.isActive(200))
    }

    @Test
    fun `percent to alpha`() {
        assertEquals(0f, ScreenDim.alphaOf(0), 0f)
        assertEquals(0.01f, ScreenDim.alphaOf(1), 1e-6f)
        assertEquals(0.5f, ScreenDim.alphaOf(50), 1e-6f)
        assertEquals(0.8f, ScreenDim.alphaOf(80), 1e-6f)
        assertEquals(0.9f, ScreenDim.alphaOf(90), 1e-6f)
        // Выше максимума — не темнее 0.9.
        assertEquals(0.9f, ScreenDim.alphaOf(100), 1e-6f)
        assertEquals(0f, ScreenDim.alphaOf(-1), 0f)
    }

    @Test
    fun `alpha never exceeds max`() {
        for (p in -10..150) {
            val a = ScreenDim.alphaOf(p)
            assertTrue("p=$p a=$a", a in 0f..0.9f)
        }
    }

    @Test
    fun `argb is black with alpha channel`() {
        assertEquals(0x00000000, ScreenDim.argbOf(0))
        assertEquals(0x80000000.toInt(), ScreenDim.argbOf(50))
        assertEquals(0xCC000000.toInt(), ScreenDim.argbOf(80))
        assertEquals(0xE6000000.toInt(), ScreenDim.argbOf(90))
        assertEquals(0xE6000000.toInt(), ScreenDim.argbOf(100))
        for (p in 0..90) {
            assertEquals("rgb must stay black, p=$p", 0, ScreenDim.argbOf(p) and 0x00FFFFFF)
        }
    }

    @Test
    fun `alpha 255 scale`() {
        assertEquals(0, ScreenDim.alpha255Of(0))
        assertEquals(128, ScreenDim.alpha255Of(50))
        assertEquals(204, ScreenDim.alpha255Of(80))
        assertEquals(230, ScreenDim.alpha255Of(90))
    }

    @Test
    fun `label for ui`() {
        assertEquals("выкл", ScreenDim.label(0))
        assertEquals("35%", ScreenDim.label(35))
        assertEquals("80%", ScreenDim.label(80))
        assertEquals("90%", ScreenDim.label(90))
        assertEquals("90%", ScreenDim.label(150))
    }

    @Test
    fun `toggle target turns off or restores last`() {
        assertEquals(0, ScreenDim.toggleTarget(current = 35, last = 35))
        assertEquals(0, ScreenDim.toggleTarget(current = 90, last = 10))
        assertEquals(55, ScreenDim.toggleTarget(current = 0, last = 55))
        assertEquals(90, ScreenDim.toggleTarget(current = 0, last = 120))
        assertEquals(ScreenDim.DEFAULT_LAST, ScreenDim.toggleTarget(current = 0, last = 0))
        assertEquals(ScreenDim.DEFAULT_LAST, ScreenDim.toggleTarget(current = -3, last = -1))
        assertTrue(ScreenDim.isActive(ScreenDim.DEFAULT_LAST))
    }

    @Test
    fun `night window supports overnight and daytime`() {
        // 21:00–07:00
        assertTrue(ScreenDim.inNightWindow(21 * 60, 21 * 60, 7 * 60))
        assertTrue(ScreenDim.inNightWindow(23 * 60 + 30, 21 * 60, 7 * 60))
        assertTrue(ScreenDim.inNightWindow(0, 21 * 60, 7 * 60))
        assertTrue(ScreenDim.inNightWindow(6 * 60 + 59, 21 * 60, 7 * 60))
        assertFalse(ScreenDim.inNightWindow(7 * 60, 21 * 60, 7 * 60))
        assertFalse(ScreenDim.inNightWindow(20 * 60 + 59, 21 * 60, 7 * 60))
        // 09:00–18:00
        assertTrue(ScreenDim.inNightWindow(9 * 60, 9 * 60, 18 * 60))
        assertFalse(ScreenDim.inNightWindow(18 * 60, 9 * 60, 18 * 60))
        // пустое окно
        assertFalse(ScreenDim.inNightWindow(12 * 60, 12 * 60, 12 * 60))
    }

    @Test
    fun `next boundary calculation and formatting`() {
        assertEquals(60, ScreenDim.minutesToNextBoundary(20 * 60, 21 * 60, 7 * 60))
        assertEquals(60, ScreenDim.minutesToNextBoundary(6 * 60, 21 * 60, 7 * 60))
        assertEquals(420, ScreenDim.minutesToNextBoundary(0, 21 * 60, 7 * 60))
        assertNull(ScreenDim.minutesToNextBoundary(10 * 60, 10 * 60, 10 * 60))
        assertEquals("07:05", ScreenDim.formatMinute(7 * 60 + 5))
        assertEquals("00:00", ScreenDim.formatMinute(1440))
        assertEquals(30, ScreenDim.shiftMinute(23 * 60 + 45, 45))
        assertEquals(23 * 60 + 30, ScreenDim.shiftMinute(0, -30))
    }

    @Test
    fun `night target applies only when enabled and inside window`() {
        val cfg = ScreenDim.NightConfig(enabled = true, startMinute = 21 * 60, endMinute = 7 * 60, percent = 85)
        assertEquals(85, ScreenDim.nightTarget(cfg, 23 * 60))
        assertEquals(85, ScreenDim.nightTarget(cfg, 6 * 60))
        assertEquals(0, ScreenDim.nightTarget(cfg, 12 * 60))
        assertEquals(0, ScreenDim.nightTarget(cfg.copy(enabled = false), 23 * 60))
        assertEquals(0, ScreenDim.nightTarget(cfg.copy(percent = 0), 23 * 60))
        // нормализация значений из prefs
        val n = ScreenDim.NightConfig(startMinute = 1500, endMinute = -30, percent = 150).normalized()
        assertEquals(60, n.startMinute)
        assertEquals(1410, n.endMinute)
        assertEquals(90, n.percent)
        assertTrue(ScreenDim.PRESETS.all { it in ScreenDim.MIN_PERCENT..ScreenDim.MAX_PERCENT })
        assertTrue(ScreenDim.PRESETS.last() == ScreenDim.MAX_PERCENT)
        assertEquals(listOf(20, 40, 60, 80, 90), ScreenDim.PRESETS)
        assertEquals("ночные 95 прошлых версий", 90, ScreenDim.scheduledTarget(cfg.copy(percent = 95), 23 * 60, manual = 0))
    }

    @Test
    fun `schedule keeps manual percent outside night window`() {
        val cfg = ScreenDim.NightConfig(enabled = true, startMinute = 21 * 60, endMinute = 7 * 60, percent = 85)
        assertEquals(85, ScreenDim.scheduledTarget(cfg, 23 * 60, manual = 30))
        assertEquals(30, ScreenDim.scheduledTarget(cfg, 12 * 60, manual = 30))
        assertEquals(0, ScreenDim.scheduledTarget(cfg, 12 * 60, manual = 0))
        // Выключенное расписание — всегда ручной процент.
        assertEquals(30, ScreenDim.scheduledTarget(cfg.copy(enabled = false), 23 * 60, manual = 30))
        assertEquals(90, ScreenDim.scheduledTarget(cfg, 12 * 60, manual = 150))
    }

    // ------------------------------------------------------------ по исходникам

    @Test
    fun `night schedule does not overwrite manual and survives clock changes`() {
        val dim = src("src/main/java/com/evolute/evodeck/core/dim/ScreenDim.kt")
        val alarm = dim.substringAfter("fun onNightAlarm(").substringBefore("fun toggleTarget(")
        assertFalse("ночной режим не должен писать ручной процент", alarm.contains("persist = true"))
        assertTrue(alarm.contains("scheduledTarget("))
        assertTrue("нужен точный будильник", dim.contains("setExactAndAllowWhileIdle"))
        val manifest = src("src/main/AndroidManifest.xml")
        val decl = manifest.substringAfter("android:name=\".core.dim.ScreenDimScheduleReceiver\"", "")
            .substringBefore("</receiver>")
        assertTrue(decl, decl.contains("android.intent.action.TIME_SET"))
        assertTrue(decl, decl.contains("android.intent.action.TIMEZONE_CHANGED"))
    }

    private fun src(path: String): String =
        listOf(File(path), File("app", path)).firstOrNull { it.exists() }?.readText()
            ?: error("не найден $path (cwd=${File(".").absolutePath})")

    @Test
    fun `service is declared private foreground special use`() {
        val manifest = src("src/main/AndroidManifest.xml")
        val decl = manifest.substringAfter("android:name=\".core.dim.ScreenDimService\"", "")
            .substringBefore("/>")
        assertTrue("ScreenDimService не объявлен", decl.isNotEmpty())
        assertTrue(decl, decl.contains("android:exported=\"false\""))
        assertTrue(decl, decl.contains("android:foregroundServiceType=\"specialUse\""))
        assertTrue(manifest.contains("android.permission.SYSTEM_ALERT_WINDOW"))
        assertTrue(manifest.contains("android.permission.FOREGROUND_SERVICE_SPECIAL_USE"))
    }

    @Test
    fun `exit button appears only when the screen is really dark`() {
        for (p in listOf(0, 1, 20, 40, 60, 69)) assertFalse("$p%", ScreenDim.exitVisible(p))
        for (p in listOf(70, 80, 85, 90, 99)) assertTrue("$p%", ScreenDim.exitVisible(p))
        assertFalse("на R слой снят — кнопки тоже нет", ScreenDim.exitVisible(ScreenDim.windowPercent(90, reverse = true)))
        assertTrue("вернулись из R", ScreenDim.exitVisible(ScreenDim.windowPercent(90, reverse = false)))
        assertTrue("самое тёмное всегда с выходом", ScreenDim.exitVisible(ScreenDim.MAX_PERCENT))
        assertTrue("ночной процент по умолчанию — тоже", ScreenDim.exitVisible(ScreenDim.DEFAULT_NIGHT_PERCENT))
    }

    @Test
    fun `exit button names the action first and the state later`() {
        assertEquals("Затемнение 80% · нажмите, чтобы выключить", ScreenDim.exitLabel(80, hint = true))
        assertEquals("☾ 80%", ScreenDim.exitLabel(80, hint = false))
        assertEquals("☾ 90%", ScreenDim.exitLabel(95, hint = false))
        assertFalse("«Выкл» читалось как «сейчас выключено»", ScreenDim.exitLabel(80, true).startsWith("Выкл"))
    }

    /** Плитка, виджет и диалог читают одно значение, и меняет его один вызов. */
    @Test
    fun `shown percent has a single source`() {
        ScreenDim.publish(60)
        val ctx = null as android.content.Context?
        assertEquals(60, shown(ctx))
        ScreenDim.publish(0)
        assertEquals("кнопка на слое: 0 виден сразу", 0, shown(ctx))
        ScreenDim.publish(95)
        assertEquals(90, shown(ctx))
        ScreenDim.publish(0)
        val service = src("src/main/java/com/evolute/evodeck/core/dim/ScreenDimService.kt")
        assertTrue(service.substringAfter("private fun shutdown(").substringBefore("override fun onDestroy").contains("ScreenDim.publish(0)"))
        assertTrue(service.substringAfter("private fun applyPercent(").substringBefore("private fun syncWindow").contains("ScreenDim.publish(p)"))
        val dim = src("src/main/java/com/evolute/evodeck/core/dim/ScreenDim.kt")
        assertEquals("state меняет только publish", 1, Regex("(?m)^ +state\\.value = p$").findAll(dim).count())
    }

    /** `load` до prefs не доходит, раз процент уже применяли: Context не нужен. */
    private fun shown(ctx: android.content.Context?): Int {
        val f = ScreenDim::class.java.getDeclaredField("uiState").apply { isAccessible = true }
        val v = f.get(ScreenDim) as androidx.compose.runtime.IntState
        assertNull(ctx)
        return v.intValue
    }

    @Test
    fun `dim overlay has a clickable off button on top`() {
        val service = src("src/main/java/com/evolute/evodeck/core/dim/ScreenDimService.kt")
        assertTrue("кнопка выхода должна добавляться в attach", service.substringAfter("private fun attach(").contains("syncExit(manager, ctx, percent)"))
        assertTrue("кнопка должна быть отдельным окном поверх слоя", service.contains("EvoDeck/dim-off"))
        assertTrue(service.contains("contentDescription = \"Выключить затемнение\""))
        assertTrue("клик должен сбрасывать затемнение в 0", service.contains("ScreenDim.off(this@ScreenDimService)"))
        assertTrue("кнопка должна сниматься вместе со слоем", service.substringAfter("private fun detach(").substringBefore("private fun shutdown(").contains("removeExit(manager)"))
    }

    // ------------------------------------------------------------ решение apply

    @Test
    fun `zero always stops, even without permission`() {
        for (running in listOf(false, true)) {
            for (can in listOf(false, true)) {
                assertEquals(ScreenDim.Action.STOP, ScreenDim.decide(0, can, running))
                assertEquals(ScreenDim.Action.STOP, ScreenDim.decide(-5, can, running))
            }
        }
    }

    @Test
    fun `no overlay permission never starts the service`() {
        assertEquals(ScreenDim.Action.NO_PERMISSION, ScreenDim.decide(40, canOverlay = false, running = false))
        assertEquals(ScreenDim.Action.NO_PERMISSION, ScreenDim.decide(40, canOverlay = false, running = true))
    }

    @Test
    fun `start when idle, update when running`() {
        assertEquals(ScreenDim.Action.START, ScreenDim.decide(1, canOverlay = true, running = false))
        assertEquals(ScreenDim.Action.START, ScreenDim.decide(120, canOverlay = true, running = false))
        assertEquals(ScreenDim.Action.UPDATE, ScreenDim.decide(45, canOverlay = true, running = true))
    }

    // ------------------------------------------------------------ порядок команд

    @Test
    fun `older or duplicate command is stale`() {
        assertTrue(ScreenDim.isStaleSeq(seq = 3, lastApplied = 5))
        assertTrue(ScreenDim.isStaleSeq(seq = 5, lastApplied = 5))
        assertFalse(ScreenDim.isStaleSeq(seq = 6, lastApplied = 5))
        assertFalse(ScreenDim.isStaleSeq(seq = 1, lastApplied = 0))
    }

    @Test
    fun `unsequenced command is never stale`() {
        // Перезапуск системой (intent == null) и кнопка уведомления — без номера.
        assertFalse(ScreenDim.isStaleSeq(seq = 0, lastApplied = 0))
        assertFalse(ScreenDim.isStaleSeq(seq = 0, lastApplied = 99))
    }

    @Test
    fun `out of order delivery keeps final slider value`() {
        // Слайдер: 30 (intent до onCreate), 60 (прямой вызов), 0 (intent) …, финал 45.
        // Доставка не по порядку: применяются только команды новее последней применённой.
        val sent = listOf(1L to 30, 2L to 60, 3L to 0, 4L to 45)
        val delivered = listOf(sent[1], sent[3], sent[0], sent[2])
        var last = 0L
        var shown = 0
        for ((seq, p) in delivered) {
            if (ScreenDim.isStaleSeq(seq, last)) continue
            last = seq
            shown = p
        }
        assertEquals(45, shown)
    }

    // ------------------------------------------------------------ задний ход

    private fun s(sel: Int?, rev: Int?, age: Long) = ScreenDim.GearSample(sel, rev, age)

    @Test
    fun `reverse hides the window, other gears keep it`() {
        assertEquals(0, ScreenDim.windowPercent(60, reverse = true))
        assertEquals(60, ScreenDim.windowPercent(60, reverse = false))
        assertEquals(90, ScreenDim.windowPercent(150, reverse = false))
        assertFalse(ScreenDim.isActive(ScreenDim.windowPercent(90, reverse = true)))
    }

    @Test
    fun `reverse detected by selector or reverse flag`() {
        assertTrue(ScreenDim.reverseActive(s(13, null, 100)))
        assertTrue(ScreenDim.reverseActive(s(15, 1, 100))) // признак R приоритетнее
        assertFalse(ScreenDim.reverseActive(s(14, 0, 100)))
        assertFalse(ScreenDim.reverseActive(s(15, null, 100)))
        assertFalse(ScreenDim.reverseActive(s(0, 0, 100)))
    }

    @Test
    fun `no data or stale data does not hide the window`() {
        assertFalse(ScreenDim.reverseActive())
        assertFalse(ScreenDim.reverseActive(null, null))
        assertFalse(ScreenDim.reverseActive(s(null, null, 0)))
        assertFalse(ScreenDim.reverseActive(s(13, 1, ScreenDim.REVERSE_STALE_MS + 1)))
        // Часы ушли назад: «будущий» снимок старше порога — тоже нет данных.
        assertFalse(ScreenDim.reverseActive(s(13, 1, -ScreenDim.REVERSE_STALE_MS - 1)))
        assertTrue(ScreenDim.reverseActive(s(13, 1, ScreenDim.REVERSE_STALE_MS)))
    }

    @Test
    fun `freshest source wins`() {
        // Поток в этом процессе свежее файла: вышли из R.
        assertFalse(ScreenDim.reverseActive(s(14, 0, 50), s(13, 1, 900)))
        // Файл свежее (поток ведёт :cluster, State здесь старый).
        assertTrue(ScreenDim.reverseActive(s(14, 0, 4_000), s(13, 1, 300)))
        // Свежий источник без передачи не перекрывает старый, но годный.
        assertTrue(ScreenDim.reverseActive(s(null, null, 10), s(13, 1, 800)))
        // Устаревший R не перекрывает свежий D.
        assertFalse(ScreenDim.reverseActive(s(13, 1, 60_000), s(14, 0, 200)))
    }

    @Test
    fun `gear from vehicle json`() {
        assertEquals(13 to 1, ScreenDim.gearFromSnapshot("{\"speed\":0,\"gearSel\":13,\"reverse\":1,\"raw\":{}}"))
        assertEquals(14 to null, ScreenDim.gearFromSnapshot("{\"gearSel\": 14}"))
        assertEquals(null to null, ScreenDim.gearFromSnapshot("{\"speed\":5}"))
        assertEquals(null to null, ScreenDim.gearFromSnapshot(""))
        assertEquals(null to null, ScreenDim.gearFromSnapshot("{\"gearSel\":"))
    }

    @Test
    fun `error text only for failures`() {
        assertNull(ScreenDim.errorText(ScreenDim.Result.ON))
        assertNull(ScreenDim.errorText(ScreenDim.Result.OFF))
        assertTrue(ScreenDim.errorText(ScreenDim.Result.NO_PERMISSION)!!.contains("поверх"))
        assertTrue(ScreenDim.errorText(ScreenDim.Result.FAILED) != null)
    }
}
