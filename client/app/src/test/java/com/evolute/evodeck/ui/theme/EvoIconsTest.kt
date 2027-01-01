package com.evolute.evodeck.ui.theme

import androidx.compose.ui.graphics.vector.PathNode
import androidx.compose.ui.graphics.vector.PathParser
import com.evolute.evodeck.core.DoorState
import com.evolute.evodeck.core.climate.Airflow
import com.evolute.evodeck.core.climate.ClimateCardModel
import com.evolute.evodeck.core.seat.SeatChannel
import com.evolute.evodeck.core.weather.WeatherClient
import com.evolute.evodeck.feature.FeatureCatalog
import com.evolute.evodeck.scenario.FeatureIcon
import com.evolute.evodeck.ui.cluster.BrakeLampPainter
import com.evolute.evodeck.ui.cluster.BrakeLampState
import com.evolute.evodeck.ui.home.HomeCatalog
import com.evolute.evodeck.ui.home.HomeWidget
import com.evolute.evodeck.ui.home.RailIcon
import com.evolute.evodeck.ui.home.WidgetKind
import com.evolute.evodeck.ui.home.airflowIcon
import com.evolute.evodeck.ui.home.doorIcon
import com.evolute.evodeck.ui.home.featureIcon
import com.evolute.evodeck.ui.home.icon
import com.evolute.evodeck.ui.home.seatIcon
import com.evolute.evodeck.ui.home.weatherIcon
import com.evolute.evodeck.ui.home.widgetIcon
import com.evolute.evodeck.ui.scenario.icon
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EvoIconsTest {

    private val all = EvoIcons.ALL.values.flatten()
    private val main = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }
    private val docs: File? = listOf(File("../../docs"), File("../docs")).firstOrNull { it.isDirectory }

    /** Конечные точки контуров. Дуги и кривые за них выходят немного, на это — запас в [everyPathIsValidAndInsideTheGrid]. */
    private fun points(d: String): List<Pair<Float, Float>> {
        var x = 0f; var y = 0f; var sx = 0f; var sy = 0f
        val out = ArrayList<Pair<Float, Float>>()
        for (n in PathParser().parsePathString(d).toNodes()) {
            when (n) {
                is PathNode.MoveTo -> { x = n.x; y = n.y; sx = x; sy = y }
                is PathNode.RelativeMoveTo -> { x += n.dx; y += n.dy; sx = x; sy = y }
                is PathNode.LineTo -> { x = n.x; y = n.y }
                is PathNode.RelativeLineTo -> { x += n.dx; y += n.dy }
                is PathNode.HorizontalTo -> x = n.x
                is PathNode.RelativeHorizontalTo -> x += n.dx
                is PathNode.VerticalTo -> y = n.y
                is PathNode.RelativeVerticalTo -> y += n.dy
                is PathNode.CurveTo -> { x = n.x3; y = n.y3 }
                is PathNode.RelativeCurveTo -> { x += n.dx3; y += n.dy3 }
                is PathNode.ReflectiveCurveTo -> { x = n.x2; y = n.y2 }
                is PathNode.RelativeReflectiveCurveTo -> { x += n.dx2; y += n.dy2 }
                is PathNode.ArcTo -> { x = n.arcStartX; y = n.arcStartY }
                is PathNode.RelativeArcTo -> { x += n.arcStartDx; y += n.arcStartDy }
                is PathNode.Close -> { x = sx; y = sy }
                else -> error("не ждали $n")
            }
            out += x to y
        }
        return out
    }

    @Test
    fun everyPathIsValidAndInsideTheGrid() {
        assertTrue(all.size > 90)
        for (i in all) {
            assertTrue("$i: пустая", i.stroke.isNotEmpty() || i.solid.isNotEmpty())
            for (d in i.stroke + i.solid) {
                assertTrue("$i: контур начинается не с M: $d", d.startsWith("M"))
                val p = points(d)
                assertTrue("$i: одна точка: $d", p.size >= 2)
                for ((x, y) in p) assertTrue("$i: точка $x,$y вне поля 2…22: $d", x in 2f..22f && y in 2f..22f)
            }
        }
    }

    @Test
    fun namesAreUniqueAndEqualToProperties() {
        assertEquals(all.size, all.map { it.name }.toSet().size)
        val props = EvoIcons::class.java.declaredFields.filter { it.type == EvoIcon::class.java }.map { it.name }.toSet()
        assertEquals(props, all.map { it.name }.toSet())
        // Состояния различаются формой, а не только цветом.
        val shapes = all.groupBy { it.stroke to it.solid }.filterValues { it.size > 1 }
        assertTrue("одинаковый рисунок: ${shapes.values}", shapes.isEmpty())
    }

    @Test
    fun everyCardFeatureAndSectionHasAnIcon() {
        for (t in HomeCatalog.templates) assertNotNull(t.title, widgetIcon(t))
        fun app(id: String) = widgetIcon(HomeWidget(id, WidgetKind.APP, id, "", "", null, 0, 0, 1, 1))
        for (id in listOf("nav", "music", "phone", "cams", "apk", "perms", "autostart", "nav_1700000000")) assertNotNull(id, app(id))
        for (f in FeatureCatalog.features) assertNotNull("${f.id} «${f.title}»", featureIcon(f.id))
        assertEquals(RailIcon.entries.size, RailIcon.entries.map { it.icon() }.toSet().size)
        assertEquals(FeatureIcon.entries.size, FeatureIcon.entries.map { it.icon }.toSet().size)
    }

    @Test
    fun statesHaveTheirOwnShape() {
        assertEquals(4, BrakeLampState.entries.map { BrakeLampPainter.icon(it) }.toSet().size)
        val closed = DoorState(false, false, false, false, false, false, true)
        assertEquals(
            listOf(EvoIcons.doorsClosed, EvoIcons.doorOpen, EvoIcons.hood, EvoIcons.trunk),
            listOf(closed, closed.copy(rl = true, trunk = true), closed.copy(frunk = true), closed.copy(trunk = true)).map(::doorIcon)
        )
        for (c in SeatChannel.entries) {
            assertEquals("$c: три уровня", 3, (1..3).map { seatIcon(c, it, 24f) }.toSet().size)
            assertEquals("$c: мелко — без сиденья", 1, (0..3).map { seatIcon(c, it, 12f) }.toSet().size)
        }
        assertEquals(3, Airflow.CYCLE.map { airflowIcon(ClimateCardModel.airflowShort(it)) }.toSet().size)
        assertNotEquals(EvoIcons.parkingBrakeOn, EvoIcons.parkingBrakeOff)
        assertEquals(EvoIcons.rain, weatherIcon(WeatherClient.describe(61).icon))
        for (code in listOf(0, 2, 45, 61, 71, 95)) assertNotEquals("$code", EvoIcons.cloud, weatherIcon(WeatherClient.describe(code).icon))
    }

    /** Второго набора и знаков из шрифта вместо иконок быть не должно. */
    @Test
    fun iconsLiveInOnePlace() {
        val src = main.walk().filter { it.extension == "kt" }.associate { it.name to it.readText() }
        assertEquals(listOf("EvoIcons.kt"), src.filterValues { "PathParser()" in it }.keys.toList())
        val glyph = Regex("""Text\(\s*(if \([^)]*\)+ )?"[−+✓✕×›‹←→↑⤡▣▦⋯⇔✎⚙☀♥📁📄♪❄]"[,)]""")
        val bad = src.filterKeys { it != "SystemSoundsDialog.kt" }.flatMap { (n, t) -> glyph.findAll(t).map { "$n: ${it.value.trim()}" } }
        assertEquals(emptyList<String>(), bad)
    }

    /** `docs/icon-preview.html` собран из этого же кода. Изменили иконку — скопируйте готовый файл из временного пути. */
    @Test
    fun previewIsUpToDate() {
        val dir = docs ?: return // в публичном снимке docs/ не публикуется
        val html = preview()
        val doc = File(dir, "icon-preview.html")
        if (doc.isFile && doc.readText().replace("\r\n", "\n") == html) return
        val out = java.nio.file.Files.createTempDirectory("evodeck-icon-preview")
            .resolve("icon-preview.html").toFile().apply { writeText(html) }
        throw AssertionError("docs/icon-preview.html устарел: скопируйте ${out.absolutePath}")
    }

    private fun preview(): String = buildString {
        val colors = listOf("EvoFg" to "#EEF2FF", "EvoMuted" to "#8E9ABF", "EvoAccent" to "#8EA6FF", "EvoDanger" to "#FF7E9B")
        val sizes = listOf(20, 24, 32, 48)
        append(
            """<!DOCTYPE html>
<html lang="ru"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1"><title>EvoDeck: иконки</title>
<style>
body{margin:0;padding:28px;background:linear-gradient(#0B0F22,#05060D) fixed;color:#EEF2FF;font:14px/1.4 Roboto,system-ui,sans-serif}
h1{font-size:24px;margin:0 0 6px}h2{font-size:17px;margin:30px 0 12px}p{margin:0;color:#8E9ABF;max-width:760px}
main{display:grid;grid-template-columns:repeat(auto-fill,minmax(212px,1fr));gap:12px}
figure{margin:0;padding:14px;border:1px solid #252E4E;border-radius:16px;background:linear-gradient(135deg,#10152A,#161D38)}
figcaption{margin-top:10px;font-weight:600}figcaption span{display:block;font-weight:400;font-size:12px;color:#8E9ABF}
.r{display:flex;align-items:center;gap:14px;height:52px}.r+.r{height:34px}svg{flex:none}
use{stroke:currentColor;stroke-width:${EvoIcons.STROKE};stroke-linecap:round;stroke-linejoin:round;fill:none}
</style></head><body>
<h1>Иконки EvoDeck</h1>
<p>${all.size} иконок на сетке 24×24, линия ${EvoIcons.STROKE} dp. Верхний ряд — ${sizes.joinToString("/")} dp, нижний — ${colors.joinToString { it.first }}. Файл собирает EvoIconsTest из EvoIcons.kt, руками не править.</p>
<svg width="0" height="0" style="position:absolute"><defs>
"""
        )
        for (i in all) {
            append("<g id=\"${i.name}\">")
            i.solid.forEach { append("<path d=\"$it\" fill=\"currentColor\" fill-rule=\"evenodd\" stroke=\"none\"/>") }
            i.stroke.forEach { append("<path d=\"$it\"/>") }
            append("</g>\n")
        }
        append("</defs></svg>\n")
        fun svg(n: String, size: Int, color: String) = "<svg width=\"$size\" height=\"$size\" viewBox=\"0 0 24 24\" style=\"color:$color\"><use href=\"#$n\"/></svg>"
        val doc = Regex("""/\*\* (.+)\. \*/\n    val (\w+) = icon\(""").findAll(File(main, "com/evolute/evodeck/ui/theme/EvoIcons.kt").readText().replace("\r\n", "\n"))
            .associate { it.groupValues[2] to it.groupValues[1] }
        for ((title, icons) in EvoIcons.ALL) {
            append("<h2>$title</h2>\n<main>\n")
            for (i in icons) {
                append("<figure><div class=\"r\">").append(sizes.joinToString("") { svg(i.name, it, colors[0].second) }).append("</div>")
                append("<div class=\"r\">").append(colors.joinToString("") { svg(i.name, 28, it.second) }).append("</div>")
                append("<figcaption>${i.name}<span>${doc.getValue(i.name)}</span></figcaption></figure>\n")
            }
            append("</main>\n")
        }
        append("</body></html>\n")
    }
}
