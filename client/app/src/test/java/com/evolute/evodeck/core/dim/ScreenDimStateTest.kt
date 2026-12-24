package com.evolute.evodeck.core.dim

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.compose.runtime.IntState
import com.evolute.evodeck.core.quick.HuBrightness
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Показанный процент и prefs: старые значения, отказ окна, гонки. Настоящий [ScreenDim] на prefs в памяти. */
class ScreenDimStateTest {

    private val store = HashMap<String, Any?>()
    @Volatile private var onWrite: () -> Unit = {}

    private val prefs: SharedPreferences = run {
        lateinit var editor: SharedPreferences.Editor
        editor = proxy { name, a ->
            when {
                name.startsWith("put") -> { onWrite(); synchronized(store) { store[a[0] as String] = a[1] }; editor }
                name == "commit" -> true
                name == "apply" -> null
                else -> editor
            }
        }
        proxy { name, a ->
            when {
                name == "edit" -> editor
                name == "contains" -> synchronized(store) { store.containsKey(a[0]) }
                name.startsWith("get") -> synchronized(store) { store[a[0]] ?: a[1] }
                else -> null
            }
        }
    }

    private inline fun <reified T> proxy(crossinline call: (String, Array<Any?>) -> Any?): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, m, a ->
            call(m.name, a ?: emptyArray())
        } as T

    private val ctx: Context = object : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = prefs
    }

    private fun field(name: String) = ScreenDim::class.java.getDeclaredField(name).apply { isAccessible = true }

    private fun reset() {
        @Suppress("UNCHECKED_CAST")
        (field("state").get(ScreenDim) as MutableStateFlow<Int?>).value = null
        ui().let { (it as androidx.compose.runtime.MutableIntState).intValue = -1 }
        field("undo").set(ScreenDim, null)
        field("choices").setInt(ScreenDim, 0)
        field("appliedInProcess").setBoolean(ScreenDim, false)
        field("nightPhase").set(ScreenDim, null)
    }

    private fun ui() = field("uiState").get(ScreenDim) as IntState

    @Before fun before() = reset()
    @After fun after() = reset()

    @Test
    fun `values of older versions are clamped when read`() {
        for (old in listOf(95, 99, 100, 1000)) {
            store[ScreenDim.KEY_PERCENT] = old
            store[ScreenDim.KEY_LAST] = old
            store[ScreenDim.KEY_NIGHT_ON] = true
            store[ScreenDim.KEY_NIGHT_PERCENT] = old
            assertEquals(90, ScreenDim.manual(ctx))
            assertEquals(90, ScreenDim.lastActive(ctx))
            assertEquals(90, ScreenDim.loadNight(ctx).percent)
            assertEquals("ночь или день — всё равно не темнее 90", 90, ScreenDim.scheduledNow(ctx))
            assertEquals(90, ScreenDim.load(ctx))
            assertEquals(90, ScreenDim.flow(ctx).value)
            reset()
        }
    }

    @Test
    fun `no overlay access keeps saved percent and shows zero`() {
        store[ScreenDim.KEY_PERCENT] = 40
        store[ScreenDim.KEY_LAST] = 40
        // Settings.canDrawOverlays в JVM недоступен — это и есть «нет доступа».
        assertEquals(ScreenDim.Result.NO_PERMISSION, ScreenDim.apply(ctx, 80))
        assertEquals("непоказанные 80 не сохранены", 40, store[ScreenDim.KEY_PERCENT])
        assertEquals(40, store[ScreenDim.KEY_LAST])
        assertEquals(0, ScreenDim.load(ctx))
        assertEquals(0, ScreenDim.flow(ctx).value)
    }

    @Test
    fun `window that never appeared returns previous percent`() {
        store[ScreenDim.KEY_PERCENT] = 30
        store[ScreenDim.KEY_LAST] = 30
        ScreenDim.save(ctx, 80)
        field("undo").set(ScreenDim, ScreenDim.Saved(30, 30))
        ScreenDim.failed(ctx)
        assertEquals(30, store[ScreenDim.KEY_PERCENT])
        assertEquals(30, store[ScreenDim.KEY_LAST])

        ScreenDim.save(ctx, 80)
        field("undo").set(ScreenDim, ScreenDim.Saved(30, 30))
        ScreenDim.confirmed()
        ScreenDim.failed(ctx)
        assertEquals("окно уже показывали — поздний отказ выбор не трогает", 80, store[ScreenDim.KEY_PERCENT])

        field("undo").set(ScreenDim, ScreenDim.Saved(30, 30))
        ScreenDim.save(ctx, 0)
        ScreenDim.failed(ctx)
        assertEquals("«выключить» не откатывается", 0, store[ScreenDim.KEY_PERCENT])
    }

    /** Ползунок (IO) застрял на записи 90 %, а на главном потоке нажали кнопку выхода: последнее слово — за кнопкой. */
    @Test
    fun `slow save from io never overwrites the exit button`() {
        val inSave = CountDownLatch(1)
        val offDone = CountDownLatch(1)
        onWrite = {
            onWrite = {}
            inSave.countDown()
            // Без общего замка «выключить» успевало пройти целиком именно здесь.
            offDone.await(300, TimeUnit.MILLISECONDS)
        }
        val io = thread { ScreenDim.save(ctx, 90) }
        assertTrue(inSave.await(5, TimeUnit.SECONDS))
        ScreenDim.off(ctx)
        offDone.countDown()
        io.join()
        assertEquals(0, ui().intValue)
        assertEquals(0, ScreenDim.flow(ctx).value)
        assertEquals(0, store[ScreenDim.KEY_PERCENT])
    }

    @Test
    fun `clock sync inside the night does not bring darkness back`() {
        assertFalse("границу не пересекли", ScreenDim.clockReapplies(inside = true, before = true, chosen = true))
        assertFalse(ScreenDim.clockReapplies(inside = false, before = false, chosen = false))
        assertTrue("часы перевели через границу", ScreenDim.clockReapplies(inside = true, before = false, chosen = true))
        assertTrue(ScreenDim.clockReapplies(inside = false, before = true, chosen = false))
        assertTrue("новый процесс: применяем", ScreenDim.clockReapplies(inside = true, before = null, chosen = false))
        assertFalse("но не поверх выбора", ScreenDim.clockReapplies(inside = true, before = null, chosen = true))
    }

    @Test
    fun `user choice wins over late boot restore`() {
        assertFalse(ScreenDim.shouldRestore("boot", appliedInProcess = true, chosen = true))
        store[ScreenDim.KEY_NIGHT_ON] = true
        store[ScreenDim.KEY_NIGHT_START] = 0
        store[ScreenDim.KEY_NIGHT_END] = 1439
        ScreenDim.off(ctx)
        ScreenDim.restore(ctx, "boot")
        assertEquals(0, ScreenDim.load(ctx))
        assertEquals(1, ScreenDim.choices)
    }

    @Test
    fun `scale has no gaps at the edges`() {
        assertEquals(90, HuBrightness.layerFor(Int.MIN_VALUE))
        assertEquals(90, HuBrightness.layerFor(-11))
        assertEquals("предел не зависит от прежних 95", -10, HuBrightness.shown(0, 95))
        for (layer in 1..90) {
            val v = HuBrightness.shown(0, layer)!!
            assertTrue("$layer → $v", v in -10..-1)
            assertTrue("показанное не светлее слоя", HuBrightness.layerFor(v) >= layer)
        }
    }

    // ------------------------------------------------------------ по исходникам: сервис без Android не запустить

    private val service = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }
        .let { File(it, "com/evolute/evodeck/core/dim/ScreenDimService.kt").readText() }

    @Test
    fun `one exit button gives one off`() {
        val click = service.substringAfter("setOnClickListener { btn ->").substringBefore("val params")
        assertTrue(click.indexOf("if (used)") in 0 until click.indexOf("ScreenDim.off("))
    }

    @Test
    fun `hint timer dies with its button`() {
        assertTrue(service.substringAfter("private fun removeExit(").substringBefore("val v = exitView").contains("exitJob?.cancel()"))
        val timer = service.substringAfter("delay(ScreenDim.EXIT_HINT_MS)").substringBefore("pill.alpha")
        assertTrue(timer.contains("if (exitView !== pill) return@launch"))
    }

    @Test
    fun `lost window after reverse is reported as off`() {
        val tick = service.substringAfter("private fun onGearTick(").substringBefore("private fun notifKey(")
        assertTrue(tick.substringAfter("if (!syncWindow())").substringBefore("return").contains("shutdown(lastStartId)"))
    }
}
