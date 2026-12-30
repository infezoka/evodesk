package com.evolute.evodeck.core

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.evolute.evodeck.core.VoiceMutePlan.Left
import com.evolute.evodeck.core.VoiceReturnPlan.Did
import com.evolute.evodeck.core.VoiceReturnPlan.Part
import com.evolute.evodeck.core.assist.AssistLaunch
import com.evolute.evodeck.core.wheel.WheelVoice
import com.evolute.evodeck.feature.FeatureCatalog
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.lang.reflect.Proxy

/**
 * Включить → выключить → перезагрузить настоящими [MuteVoiceBridge], [CarVoiceBridge] и [VoiceMutes]. Машина — модель: AppOps в памяти и на
 * диске, помощники, хук в Настройках. Отвечает на те же команды, что уходят в ADB.
 */
class VoiceMutesTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val store = HashMap<String, Any?>()
    private var clock = 1_000_000L
    private val car = Car()

    private inline fun <reified T> proxy(crossinline call: (String, Array<Any?>) -> Any?): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, m, a -> call(m.name, a ?: emptyArray()) } as T

    private val prefs: SharedPreferences = run {
        lateinit var editor: SharedPreferences.Editor
        editor = proxy { name, a ->
            when {
                name.startsWith("put") -> { store[a[0] as String] = a[1]; editor }
                name == "remove" -> { store.remove(a[0]); editor }
                name == "commit" -> true
                name == "apply" -> null
                else -> editor
            }
        }
        proxy { name, a ->
            when {
                name == "edit" -> editor
                name == "contains" -> store.containsKey(a[0])
                name.startsWith("get") -> store[a[0]] ?: a[1]
                else -> null
            }
        }
    }

    private val ctx: Context = object : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = prefs
        override fun getFilesDir(): File = tmp.root
        override fun getPackageName() = "com.evolute.evodeck"
    }

    private inner class Car {
        /** Режим сейчас и в appops.xml: система пишет файл не сразу. */
        var op = "default"
        var disk = "default"
        var voice = false
        var avm = false
        var hookLoaded = false
        var hookSet = "0"
        var flagVoice = ""
        var flagAvm = ""
        var flagHook = ""
        var hookSilent = false
        var appOpsBroken = false
        var adbDown = false
        /** `appops get` завис: ответа нет. */
        var getSilent = false
        /** Режим всего uid: EvoDeck его не ставит. */
        var uidMode: String? = null
        /** ADB рвётся на команде, где это верно, и дальше лежит. */
        var dropAt: (String) -> Boolean = { false }
        val log = ArrayList<String>()

        fun muted() = op == "ignore" || avm || hookSet != "0"

        fun reboot() {
            op = disk
            voice = false
            avm = false
            hookLoaded = false
            hookSet = "0"
        }

        private fun xml(): String {
            val m = mapOf("allow" to 0, "ignore" to 1)[disk]
            return "MV_UID=10028\nMV_SHARED=1\nMV_XML_BEGIN\n<pkg n=\"${MuteVoicePlan.TARGET}\">\n<uid n=\"10028\">\n" +
                (if (m == null) "" else "<op n=\"28\" m=\"$m\" />\n") + "</uid>\n</pkg>\nMV_XML_END\n"
        }

        fun shell(cmd: String): String {
            log += cmd
            if (dropAt(cmd)) adbDown = true
            if (adbDown) throw IOException("EOFException")
            return when {
                cmd == VoiceMutePlan.readCommand() -> xml() + "VM_F_voice-mute=$flagVoice\nVM_F_car-voice=$flagHook\nVM_F_avm-voice=$flagAvm\n" +
                    "VM_P_VoiceMute=${if (voice) " 6976" else ""}\nVM_P_AvmMute=${if (avm) " 22765" else ""}\nVM_S=3244\nVM_L=${if (hookLoaded) 4 else 0}\n" +
                    "VM_K=${if (hookLoaded) "${if (hookSilent) 500 else 1000} ver=3 voices=17 bad=0 miss=- set=$hookSet   " else ""}\n" +
                    "VM_T=1003.20 5000.10\nVM_A=1000\nVM_END\n"
                cmd == MuteVoicePlan.probeCommand(MuteVoicePlan.TARGET) -> xml()
                "appops set" in cmd -> {
                    if (!appOpsBroken) op = Regex("PLAY_AUDIO (\\w+)").find(cmd)!!.groupValues[1]
                    "MV_SET_RC=0\nMV_GET_RC=0\nPLAY_AUDIO: $op\n"
                }
                cmd == MuteVoicePlan.getCommand(MuteVoicePlan.TARGET) -> if (getSilent) "MV_GET_RC=137\n" else
                    "MV_GET_RC=0\n" + (uidMode?.let { "Uid mode: PLAY_AUDIO: $it\n" } ?: "") + (if (op == "default") { if (uidMode == null) "No operations.\n" else "" } else "PLAY_AUDIO: $op; time=+1h2m ago\n")
                MuteVoicePlan.HELPER in cmd -> when {
                    " off" in cmd -> { voice = false; flagVoice = "off"; "APPLY_OK evo-voice off" }
                    " on" in cmd -> { voice = true; flagVoice = "on"; "APPLY_OK evo-voice on pid=6976" }
                    else -> if (voice) "APPLY_OK evo-voice alive pid=6976" else "APPLY_FAIL evo-voice not running"
                }
                CarVoicePlan.AVM_SCRIPT in cmd -> when {
                    " off" in cmd -> { avm = false; flagAvm = "off"; "APPLY_OK evo-avmvoice off" }
                    " on" in cmd -> { avm = true; flagAvm = "on"; "APPLY_OK evo-avmvoice on pid=22765" }
                    else -> if (avm) "APPLY_OK evo-avmvoice alive pid=22765" else "APPLY_FAIL evo-avmvoice not running"
                }
                CarVoicePlan.SCRIPT in cmd -> when {
                    " off" in cmd -> {
                        flagHook = "0"
                        if (hookSilent && hookLoaded) "APPLY_FAIL evo-carvoice off: hook silent pid=3244"
                        else { hookSet = "0"; "APPLY_OK evo-carvoice off" }
                    }
                    " on " in cmd -> {
                        hookLoaded = true
                        flagHook = "1 " + args(cmd, "on")
                        hookSet = flagHook
                        "APPLY_OK evo-carvoice on pid=3244 miss=-"
                    }
                    " check " in cmd -> if (hookLoaded && hookSet == "1 " + args(cmd, "check"))
                        "APPLY_OK evo-carvoice on pid=3244 miss=-" else "APPLY_FAIL evo-carvoice hook not loaded pid=3244"
                    else -> ""
                }
                else -> error("неизвестная команда: $cmd")
            }
        }

        /** Система записала AppOps на диск. */
        fun flush() { disk = op }
    }

    @Before
    fun setUp() {
        VoiceMutes.now = { clock }
        VoiceMutes.resetForTest()
    }

    @After
    fun tearDown() {
        VoiceMutes.now = { android.os.SystemClock.elapsedRealtime() }
        VoiceMutes.resetForTest()
    }

    /** Как дашборд: сначала запись тумблера, потом команда; отказ включения возвращает «выкл» с откатом. */
    private fun assistant(on: Boolean): String {
        store[MuteVoiceBridge.PREF_KEY] = on
        return MuteVoiceBridge.set(ctx, on, car::shell)
    }

    private fun phrases(on: Boolean): String {
        store[CarVoiceBridge.PREF_KEY] = on
        return CarVoiceBridge.set(ctx, on, car::shell)
    }

    /** Выбор с экрана: предупреждения безопасности подтверждены. */
    private fun pick(vararg ids: String) {
        store[CarVoiceBridge.KEY_ITEMS] = CarVoicePlan.format(ids.toSet())
        store[CarVoiceBridge.KEY_SAFETY_OK] = CarVoicePlan.format(CarVoicePlan.safety(ids.toSet()))
    }

    private fun args(cmd: String, word: String) = cmd.substringAfter(" $word ").substringBefore(" 2>&1").replace(CarVoicePlan.SAFETY_MARK, "")

    private fun keep(afterMs: Long = 66_000L): Pair<Boolean, String>? {
        clock += afterMs
        return VoiceMutes.keep(ctx, car::shell)
    }

    /** Новая загрузка: процесс EvoDeck новый, настройки прежние. */
    private fun reboot() {
        car.reboot()
        clock = 90_000L
        VoiceMutes.resetForTest()
    }

    @Test
    fun `nothing is muted by default and nothing is written`() {
        assertFalse(MuteVoiceBridge.isEnabled(ctx) || CarVoiceBridge.isEnabled(ctx))
        assertNull(keep())
        assertEquals("одна команда, только чтение", listOf(VoiceMutePlan.readCommand()), car.log)
        assertNull("всё выключено и чисто — больше не спрашиваем", keep(24 * 3_600_000L))
        assertEquals(1, car.log.size)
    }

    @Test
    fun `assistant toggle changes only its own package and comes back`() {
        car.op = "allow"; car.flush()
        assistant(true)
        assertEquals("ignore", car.op)
        assertFalse("фразы машины и автопарковка не тронуты", car.hookLoaded || car.avm)
        assertTrue(car.log.filter { "appops set" in it }.all { "appops set ${MuteVoicePlan.TARGET} PLAY_AUDIO" in it })
        car.flush()
        assistant(false)
        assertEquals("исходный режим, а не просто default", "allow", car.op)
        assertFalse("evo-voice остановлен", car.voice)
        car.flush()
        assertTrue("возврат ещё не подтверждён с диска", MuteVoiceBridge.owes(ctx))
        assertNull(keep())
        assertFalse(MuteVoiceBridge.owes(ctx))
    }

    /** Питание пропало раньше, чем AppOps записался: после загрузки там снова ignore, а тумблер выключен. */
    @Test
    fun `off that did not reach the disk is finished after reboot`() {
        assistant(true); car.flush()
        assistant(false)
        reboot()
        assertEquals("ignore", car.op)
        val r = keep(0)!!
        assertTrue(r.second, r.first && r.second.contains("тумблер выключен, а ассистент молчал"))
        assertEquals("default", car.op)
        car.flush()
        assertNull(keep())
        reboot()
        assertNull(keep(0))
        assertFalse(car.muted())
    }

    /** Команда выключения не прошла: тумблер выключен, ответ честный, повтор — сам. */
    @Test
    fun `failed off is told and retried`() {
        assistant(true); car.flush()
        car.appOpsBroken = true
        assertTrue(assistant(false).contains("ещё не вернулся, повторю сам"))
        assertEquals(false, store[MuteVoiceBridge.PREF_KEY])
        assertFalse(keep()!!.first)
        assertNull("не чаще паузы", keep(60_000L))
        car.appOpsBroken = false
        assertTrue(keep(300_000L)!!.first)
        assertEquals("default", car.op)
    }

    @Test
    fun `adb lost during off is not success`() {
        pick("4106", "avm")
        assistant(true); phrases(true); car.flush()
        car.adbDown = true
        assertTrue(assistant(false).contains("ещё не вернулся"))
        assertTrue(phrases(false).contains("вернуть звук не вышло"))
        assertTrue(runCatching { keep() }.isFailure)
        car.adbDown = false
        assertTrue(keep(1_000L)!!.first)
        assertFalse(car.muted() || car.voice)
    }

    /** Пустой ответ ADB — не «пакет не установлен»: раньше это считалось удачным выключением. */
    @Test
    fun `cut answer is not taken for missing package`() {
        assertFalse(MuteVoicePlan.parseProbe("", MuteVoicePlan.TARGET).complete)
        assistant(true)
        store[MuteVoiceBridge.PREF_KEY] = false
        val msg = MuteVoiceBridge.set(ctx, false) { if ("appops" in it || "packages.list" in it) "" else car.shell(it) }
        assertTrue(msg, msg.contains("ADB не ответил"))
        assertTrue(MuteVoiceBridge.owes(ctx))
        assertNull("и проверка по обрывку не решает", VoiceMutePlan.parse("MV_UID=\nMV_XML_BEGIN\nMV_XML_END\n"))
    }

    @Test
    fun `phrases off stops hook and parking helper`() {
        pick("4110", "4106", "avm")
        phrases(true)
        assertEquals("1 4110 4106", car.hookSet)
        assertTrue(car.avm)
        assertEquals("ассистент — другой тумблер", "default", car.op)
        assertEquals("голосовые подсказки машины возвращены", phrases(false))
        assertFalse(car.muted())
        assertNull(keep())
    }

    @Test
    fun `silent hook on off is told and does not turn the toggle back`() {
        pick("4106")
        phrases(true)
        car.hookSilent = true
        val msg = phrases(false)
        assertTrue(msg, msg.contains("вернуть звук не вышло") && msg.contains("перезагрузка ГУ"))
        assertEquals(false, store[CarVoiceBridge.PREF_KEY])
        assertEquals("0", car.flagHook)
    }

    /** Машина 27.12.2026: 20 пунктов из 21 отмечены до обновления, подтверждений нет. Комфорт молчит, предупреждения возвращаются. */
    @Test
    fun `update gives the safety warnings back`() {
        val old = CarVoicePlan.ALL - CarVoicePlan.OTHER
        store[CarVoiceBridge.KEY_ITEMS] = CarVoicePlan.format(old)
        store[CarVoiceBridge.PREF_KEY] = true
        car.hookLoaded = true; car.avm = true; car.flagAvm = "on"
        car.hookSet = "1 " + CarVoicePlan.format(old - CarVoicePlan.AVM); car.flagHook = car.hookSet
        assertEquals(CarVoicePlan.COMFORT, CarVoiceBridge.selected(ctx))
        assertEquals(old - CarVoicePlan.COMFORT, CarVoiceBridge.waiting(ctx))
        assertEquals(13, CarVoiceBridge.waiting(ctx).size)
        assertEquals(0, CarVoiceBridge.safetyMuted(ctx))
        assertTrue(keep(0)!!.second.contains("evo-avmvoice"))
        assertTrue(CarVoiceBridge.keep(ctx, car::shell)!!.first)
        assertEquals("1 " + CarVoicePlan.format(CarVoicePlan.COMFORT), car.hookSet)
        assertFalse(car.avm)
        assertTrue(car.log.none { CarVoicePlan.SAFETY_MARK in it })
        // И если отмечены были одни предупреждения, хук отпускает всё.
        store[CarVoiceBridge.KEY_ITEMS] = "4110 4111"
        car.hookSet = "1 4110 4111"; car.flagHook = car.hookSet
        VoiceMutes.resetForTest()
        assertTrue(keep(0)!!.first)
        assertEquals("0", car.hookSet)
    }

    /** Экран: список новых предупреждений не принимает, подтверждение даётся одному и пропадает вместе с галочкой. */
    @Test
    fun `safety is muted one by one and only when confirmed`() {
        store[CarVoiceBridge.KEY_ITEMS] = "4106"
        CarVoiceBridge.select(ctx, CarVoicePlan.ALL) {}
        assertEquals(CarVoicePlan.COMFORT, CarVoiceBridge.selected(ctx))
        assertTrue("и в настройках их нет", CarVoiceBridge.waiting(ctx).isEmpty())
        CarVoiceBridge.muteSafety(ctx, "4109") {}
        assertEquals(CarVoicePlan.COMFORT + "4109", CarVoiceBridge.selected(ctx))
        phrases(true)
        assertEquals("1 " + CarVoicePlan.format(CarVoicePlan.COMFORT + "4109"), car.hookSet)
        CarVoiceBridge.select(ctx, CarVoicePlan.COMFORT) {}
        CarVoiceBridge.select(ctx, CarVoicePlan.COMFORT + "4109") {}
        assertEquals("вернули — нужно новое подтверждение", CarVoicePlan.COMFORT, CarVoiceBridge.selected(ctx))
        CarVoiceBridge.muteSafety(ctx, "4100") {}
        CarVoiceBridge.select(ctx, emptySet()) {}
        assertEquals("«Вернуть все подсказки»", emptySet<String>(), CarVoiceBridge.selected(ctx))
        for (id in listOf("light", "9999")) assertTrue(id, runCatching { CarVoiceBridge.muteSafety(ctx, id) {} }.isFailure)
    }

    @Test
    fun `phrases absent in the firmware are not called muted`() {
        val s = VoiceMutePlan.parse(car.apply { hookLoaded = true; hookSet = "1 4109 light phone" }.shell(VoiceMutePlan.readCommand()).replace("miss=-", "miss=phone"))!!
        assertEquals(setOf("phone"), s.hookMiss)
        val d = VoiceMutePlan.describe(s, false, setOf("4109", "light", "phone"), false)
        assertTrue(d, d.contains("фраз 2, из них предупреждений безопасности 1 [") && d.contains("БЕЗОПАСНОСТЬ: 4109 «Машина приближается сзади»") && !d.contains("телефон", true))
    }

    /** Часть списка: глушится только отмеченное, а помощник снятого пункта не висит. */
    @Test
    fun `partial list leaves no extra muter`() {
        pick("4106", "avm")
        phrases(true)
        pick("4106")
        phrases(true)
        assertFalse(car.avm)
        assertEquals("1 4106", car.hookSet)
        // Выключение помощника сорвалось: доделывает проверка, не трогая выбранную фразу.
        car.avm = true
        assertTrue(keep()!!.second.contains("evo-avmvoice"))
        assertFalse(car.avm)
        assertEquals("1 4106", car.hookSet)
        // Осталась одна автопарковка: хук обязан вернуть фразы.
        pick("avm")
        phrases(true)
        assertTrue(car.avm)
        assertEquals("0", car.hookSet)
        assertNull(keep())
        assertTrue("включённое проверка не снимает", car.avm)
    }

    @Test
    fun `reboot with toggles on keeps them and with toggles off stays silent free`() {
        pick("4106", "avm")
        assistant(true); phrases(true); car.flush()
        reboot()
        assertEquals("AppOps пережил перезагрузку", "ignore", car.op)
        assertNull("включённое — не остаток", keep(0))
        clock += 400_000L
        assertTrue(CarVoiceBridge.keep(ctx, car::shell)!!.first)
        assertTrue(car.avm && car.hookSet == "1 4106")
        assertTrue(MuteVoiceBridge.keep(ctx, car::shell)!!.first)
        assertTrue(car.voice)
        assistant(false); phrases(false); car.flush()
        reboot()
        assertNull(keep(0))
        assertFalse(car.muted() || car.voice)
    }

    /** Данные EvoDeck стёрли при включённых тумблерах: про ignore знает только флаг на машине. */
    @Test
    fun `reinstall finds what the previous install muted`() {
        pick("4106", "avm")
        assistant(true); phrases(true); car.flush()
        store.clear()
        VoiceMutes.resetForTest()
        car.appOpsBroken = true
        assertFalse(keep()!!.first)
        assertFalse("помощник остановлен, флага больше нет", car.flagVoice == "on")
        assertTrue("но долг записан", MuteVoiceBridge.owes(ctx))
        car.appOpsBroken = false
        assertTrue(keep(300_000L)!!.first)
        assertFalse(car.muted() || car.voice)
    }

    @Test
    fun `foreign ignore is named but not touched`() {
        car.op = "ignore"; car.flush()
        assertNull(keep())
        assertEquals("ignore", car.op)
        val s = VoiceMutePlan.parse(car.shell(VoiceMutePlan.readCommand()))!!
        assertTrue(VoiceMutePlan.describe(s, false, emptySet(), false).contains("ставил не EvoDeck"))
        // Подсказка из строки действительно помогает.
        assistant(true); assistant(false)
        assertEquals("default", car.op)
    }

    /** Состояние машины из логов 27.12.2026 (dev-40bdd8c4251272ed). */
    @Test
    fun `journal names package uid and mechanism`() {
        val items = CarVoicePlan.ALL - CarVoicePlan.OTHER
        val s = VoiceMutePlan.State(
            MuteVoicePlan.Probe(10028, 1, "ignore"), "on", listOf(6976), 3244, true,
            VoiceMutePlan.hookSet("211259 ver=3 voices=17 bad=0 miss=- set=1 ${CarVoicePlan.format(items - CarVoicePlan.AVM)}     ", 211260L),
            "1 x", 1000, "on", listOf(22765)
        )
        val d = VoiceMutePlan.describe(s, true, items, true)
        for (w in listOf(
            "com.huawei.voice.car uid=10028 заглушён, AppOps PLAY_AUDIO=ignore", "evo-voice pid=6976, не глушит",
            "com.seres.settings uid=1000 pid=3244: заглушено хуком evo-carvoicehook64, не AppOps: фраз 19, из них предупреждений безопасности 12",
            "com.seres.avm uid=1000: заглушена, evo-avmvoice pid=22765"
        )) assertTrue("$w\n$d", d.contains(w))
        assertTrue("включено — остатков нет", VoiceMutePlan.leftovers(s, true, items, true).isEmpty())
        assertEquals(Left.values().toSet(), VoiceMutePlan.leftovers(s, false, emptySet(), true))
        val ok = MuteVoicePlan.HelperReply(true, "evo-carvoice on pid=3244 miss=-")
        val m = CarVoicePlan.mechanism(setOf("4110", "avm"), ok, MuteVoicePlan.HelperReply(false, "evo-avmvoice rc=1"))
        assertTrue(m, m.contains("заглушено фраз 1, из них предупреждений безопасности 1 [4110]") && m.contains("НЕ заглушена, evo-avmvoice rc=1"))
    }

    @Test
    fun `hook line is trusted only while fresh`() {
        assertEquals("1 4110", VoiceMutePlan.hookSet("100 ver=3 set=1 4110  ", 110L))
        assertEquals("0", VoiceMutePlan.hookSet("100 ver=3 set=0", 100L))
        assertNull(VoiceMutePlan.hookSet("100 ver=3 set=0", 111L))
        assertNull("строка прошлой загрузки", VoiceMutePlan.hookSet("9000 ver=3 set=1 4110", 100L))
        assertNull(VoiceMutePlan.hookSet("", 100L))
    }

    @Test
    fun `labels do not mix the assistant and the car`() {
        val a = FeatureCatalog.byId(MuteVoiceBridge.FEATURE_ID)!!
        val c = FeatureCatalog.byId(CarVoiceBridge.FEATURE_ID)!!
        assertTrue(a.subtitle.startsWith("Только ответы ассистента"))
        assertEquals("Глушить только подсказки машины (ADAS, AVM)", c.title)
        assertTrue(c.subtitle.contains("а не ассистента"))
        assertEquals(0, CarVoicePlan.safety(CarVoicePlan.COMFORT).size)
    }

    // ---- «не глушить выбранный ассистент»

    /** «Куда голос с руля»: запись и та же проверка, что после неё идёт в машине. */
    private fun voiceTo(target: String): String? {
        store[WheelVoice.KEY_TARGET] = target
        return MuteVoiceBridge.refresh(ctx, car::shell)
    }

    /**
     * Логи 27.12.2026: глушение включено, голос с руля у Навигатора; в 10:38:08 выбран штатный ассистент — семь вызовов, фокус взят, речь
     * идёт, `PLAY_AUDIO=ignore`. Теперь он звучит, а у Навигатора снова молчит.
     */
    @Test
    fun `chosen assistant speaks and is muted again when another one is chosen`() {
        car.op = "allow"; car.flush()
        store[WheelVoice.KEY_TARGET] = WheelVoice.TARGET_NAVI
        assistant(true); car.flush()
        assertEquals("ignore", car.op)
        assertTrue(AssistLaunch.muted(ctx)!!.contains("не будет слышно"))
        val note = voiceTo(WheelVoice.TARGET_SYSTEM)!!
        assertTrue(note, note.contains("звучит: он выбран на руле"))
        assertEquals("исходный режим", "allow", car.op)
        assertNull("предупреждать не о чем", AssistLaunch.muted(ctx))
        assertTrue("тумблер не тронут, журнал речи идёт", MuteVoiceBridge.isEnabled(ctx) && car.voice)
        assertNull("второй раз ничего не делаем", voiceTo(WheelVoice.TARGET_SYSTEM))
        car.flush()
        assertNull("выбранный — не остаток и не пропажа", keep())
        assertNull(MuteVoiceBridge.keep(ctx, car::shell))
        assertEquals("allow", car.op)
        assertTrue(voiceTo(WheelVoice.TARGET_ALICE)!!.contains("заглушён"))
        assertEquals("ignore", car.op)
        car.flush()
        assistant(false)
        assertEquals("allow", car.op)
    }

    /** Обновление на той машине: `ignore` стоит с 1.136, ассистент уже выбран. Звук возвращается сам. */
    @Test
    fun `update lifts the old mute of the chosen assistant`() {
        for (record in listOf(true, false)) {
            store.clear()
            car.op = "ignore"; car.flush(); car.voice = true; car.flagVoice = "on"
            store[MuteVoiceBridge.PREF_KEY] = true
            store[WheelVoice.KEY_TARGET] = WheelVoice.TARGET_SYSTEM
            if (record) store["mute_voice_prev_" + MuteVoicePlan.TARGET] = "default"
            VoiceMutes.resetForTest()
            val r = keep(0)!!
            assertTrue(r.second, r.first && r.second.contains("выбран на руле, а молчал"))
            assertEquals("default", car.op)
            assertTrue("журнал речи не остановлен", car.voice)
            car.flush()
            assertNull(keep())
            reboot()
            assertNull(keep(0))
            assertEquals("default", car.op)
        }
    }

    @Test
    fun `keep chosen switched off mutes even the chosen one`() {
        store[WheelVoice.KEY_TARGET] = WheelVoice.TARGET_SYSTEM
        assertTrue(assistant(true).contains("звучит: он выбран на руле"))
        assertEquals("default", car.op)
        MuteVoiceBridge.setKeepChosen(ctx, false, car::shell)
        assertEquals("ignore", car.op)
        MuteVoiceBridge.setKeepChosen(ctx, true, car::shell)
        assertEquals("default", car.op)
        assistant(false)
        val before = car.log.size
        assertTrue(MuteVoiceBridge.setKeepChosen(ctx, false, car::shell).contains("сейчас не глушится"))
        assertEquals("глушение выключено — ADB не нужен", before, car.log.size)
    }

    @Test
    fun `lost adb on choice is told and finished later`() {
        store[WheelVoice.KEY_TARGET] = WheelVoice.TARGET_NAVI
        assistant(true); car.flush()
        car.adbDown = true
        assertTrue(voiceTo(WheelVoice.TARGET_SYSTEM)!!.contains("повторю сам"))
        car.adbDown = false
        assertTrue(keep()!!.first)
        assertEquals("default", car.op)
    }

    /** Выбор ассистента не меняет подсказки машины, а список подсказок — ассистента. */
    @Test
    fun `choice and phrases are independent`() {
        pick("4106", "avm")
        phrases(true)
        store[WheelVoice.KEY_TARGET] = WheelVoice.TARGET_NAVI
        assistant(true)
        voiceTo(WheelVoice.TARGET_SYSTEM)
        assertTrue(car.avm && car.hookSet == "1 4106")
        phrases(false)
        assertEquals("default", car.op)
        assertTrue(car.log.filter { "appops set" in it }.all { "appops set ${MuteVoicePlan.TARGET} PLAY_AUDIO" in it })
        for (other in listOf("yandex", "tts", "--uid")) assertTrue(other, car.log.none { other in it })
    }

    // ---- «Вернуть звук ассистента»

    private fun giveBack(prepare: () -> Unit = {}) = VoiceReturn.run(ctx, prepare, car::shell)

    private fun VoiceReturnPlan.Report.did(p: Part) = steps.first { it.part == p }.did

    private fun VoiceReturnPlan.Report.dids() = Part.values().map { did(it) }

    /** Как на машине 27.12: оба тумблера включены, всё заглушено и записано на диск. */
    private fun everythingMuted() {
        car.op = "allow"; car.flush()
        pick("4106", "4110", "avm")
        store[WheelVoice.KEY_TARGET] = WheelVoice.TARGET_NAVI
        assistant(true); phrases(true); car.flush()
        assertTrue(car.op == "ignore" && car.voice && car.avm && car.hookSet.startsWith("1 "))
        clock += 600_000L
        car.log.clear()
    }

    private fun togglesOff() = !MuteVoiceBridge.isEnabled(ctx) && !CarVoiceBridge.isEnabled(ctx)

    private fun silentFree() = !car.muted() && !car.voice && car.flagVoice != "on" && car.flagAvm != "on" && car.flagHook in setOf("", "0")

    @Test
    fun `one press returns everything and keeps the choices`() {
        everythingMuted()
        store[MuteVoiceBridge.KEEP_KEY] = false
        val items = store[CarVoiceBridge.KEY_ITEMS]
        val r = giveBack()
        assertEquals(List(4) { Did.RETURNED }, r.dids())
        assertEquals("Звук ассистента возвращён", r.title())
        assertTrue(silentFree() && togglesOff())
        assertEquals("исходный режим", "allow", car.op)
        assertEquals("список фраз цел", items, store[CarVoiceBridge.KEY_ITEMS])
        assertEquals("кнопка голоса та же", WheelVoice.TARGET_NAVI, store[WheelVoice.KEY_TARGET])
        assertEquals("настройка та же", false, store[MuteVoiceBridge.KEEP_KEY])
        assertTrue(r.text(), r.text().contains("PLAY_AUDIO: ignore → allow") && r.text().contains("Кнопка голоса вызывает не его") && r.text().contains("Список фраз сохранён"))
        val j = r.journal()
        for (w in listOf("Ассистент: возвращено", "evo-voice): возвращено", "Настройках): возвращено", "evo-avmvoice): возвращено", "ассистент вкл, подсказки вкл"))
            assertTrue("$w\n$j", w in j)
        car.flush()
        assertNull(keep())
        reboot()
        assertNull(keep(0))
        assertTrue(silentFree())
    }

    /** Второе нажатие и чистая машина: только чтение, ни одной команды, которая что-то меняет. */
    @Test
    fun `already off is not touched`() {
        val r = giveBack()
        assertEquals(List(4) { Did.ALREADY }, r.dids())
        assertEquals("EvoDeck ничего не глушит", r.title())
        val read = setOf(VoiceMutePlan.readCommand(), MuteVoicePlan.getCommand(MuteVoicePlan.TARGET))
        assertTrue(car.log.toString(), car.log.all { it in read })
        everythingMuted(); giveBack(); car.log.clear()
        assertEquals("файл ещё старый, но звук уже есть", List(4) { Did.ALREADY }, giveBack().dids())
        assertTrue(car.log.all { it in read })
        assertEquals("allow", car.op)
        // Записать на диск не успели: долг цел, после перезагрузки доделает проверка.
        reboot()
        assertEquals("ignore", car.op)
        assertTrue(keep(0)!!.first)
        assertEquals("allow", car.op)
    }

    @Test
    fun `only what is muted is returned`() {
        pick("avm"); phrases(true)
        val r = giveBack()
        assertEquals(listOf(Did.ALREADY, Did.ALREADY, Did.RETURNED), listOf(r.did(Part.ASSISTANT), r.did(Part.OBSERVER), r.did(Part.PARKING)))
        assertTrue(car.log.none { "appops set" in it })
        assertTrue(silentFree() && togglesOff())
        assertEquals("Ассистент не заглушён, глушение выключено", r.title())
    }

    @Test
    fun `one failed step does not stop the others and is finished later`() {
        everythingMuted()
        car.appOpsBroken = true
        val r = giveBack()
        assertEquals(listOf(Did.FAILED, Did.RETURNED, Did.RETURNED, Did.RETURNED), r.dids())
        assertEquals("Звук ассистента пока не вернулся", r.title())
        assertTrue(r.text(), r.text().contains("вернёт сам"))
        assertTrue(r.journal(), r.journal().contains("Ассистент: НЕ возвращено"))
        assertTrue("тумблеры назад не включились", togglesOff())
        car.appOpsBroken = false
        assertTrue(keep()!!.first)
        assertEquals("allow", car.op)
        assertTrue(silentFree())
    }

    @Test
    fun `silent hook fails only the phrases`() {
        everythingMuted()
        car.hookSilent = true
        val r = giveBack()
        assertEquals(listOf(Did.RETURNED, Did.RETURNED, Did.FAILED, Did.RETURNED), r.dids())
        assertEquals("Звук ассистента возвращён, остальное — не всё", r.title())
        assertTrue(r.text(), r.text().contains("перезагрузите ГУ"))
        reboot()
        assertFalse(car.hookLoaded)
        assertTrue(car.flagHook == "0" && togglesOff())
    }

    /** «Готово» от скрипта, а процесс жив: верим машине. */
    @Test
    fun `helper that lied is reported`() {
        everythingMuted()
        val r = VoiceReturn.run(ctx) { cmd -> car.shell(cmd).also { if (CarVoicePlan.AVM_SCRIPT in cmd) car.avm = true } }
        assertEquals(Did.FAILED, r.did(Part.PARKING))
        assertTrue(r.text(), r.text().contains("ещё жив, pid 22765"))
        assertTrue(keep()!!.first)
        assertTrue(silentFree())
    }

    /** ADB рвётся по очереди на каждой команде: что бы ни успело пройти, остальное доделает проверка — и сразу, и после перезагрузки. */
    @Test
    fun `adb lost at any command is finished by itself`() {
        everythingMuted()
        giveBack()
        val total = car.log.size
        assertTrue("$total", total >= 7)
        for (withReboot in listOf(false, true)) for (n in 1..total) {
            store.clear(); VoiceMutes.resetForTest()
            car.op = "default"; car.dropAt = { false }; car.adbDown = false
            everythingMuted()
            var i = 0
            car.dropAt = { ++i == n }
            val r = giveBack()
            car.dropAt = { false }
            val at = "обрыв на $n, перезагрузка $withReboot: ${r.journal()}"
            assertTrue(at, togglesOff())
            if (n < total) assertTrue(at, r.failed) else assertFalse(at, r.failed || r.checked)
            // «Вернулось» — только если и правда вернулось.
            if (r.did(Part.ASSISTANT) == Did.RETURNED) assertEquals(at, "allow", car.op)
            if (r.did(Part.PARKING) == Did.RETURNED) assertFalse(at, car.avm)
            if (r.did(Part.PHRASES) == Did.RETURNED) assertEquals(at, "0", car.hookSet)
            assertTrue("$at\nне ждём срок на каждом шаге", car.log.size <= n + 1)
            car.adbDown = false
            if (withReboot) reboot()
            keep(if (withReboot) 0L else 66_000L)
            assertTrue(at, silentFree())
            assertEquals(at, "allow", car.op)
            car.flush()
            assertNull(at, keep())
            assertFalse(at, MuteVoiceBridge.owes(ctx))
        }
    }

    /** ADB нет с самого начала: тумблеры всё равно выключены, итог честный. */
    @Test
    fun `no adb at all still switches the toggles off`() {
        everythingMuted()
        car.adbDown = true
        val r = giveBack { throw IOException("нет root ADB") }
        assertEquals(List(4) { Did.FAILED }, r.dids())
        assertTrue(togglesOff() && MuteVoiceBridge.owes(ctx))
        car.adbDown = false
        reboot()
        assertEquals("ignore", car.op)
        assertTrue(keep(0)!!.first)
        assertTrue(silentFree())
        assertEquals("allow", car.op)
    }

    /** Питание пропало сразу после нажатия, записи о долге не было (тумблер включала старая версия). */
    @Test
    fun `power lost right after the press is finished after reboot`() {
        everythingMuted()
        store.remove("mute_voice_prev_" + MuteVoicePlan.TARGET)
        MuteVoiceBridge.disarm(ctx, true)
        assertTrue(togglesOff() && MuteVoiceBridge.owes(ctx))
        car.flagVoice = ""
        reboot()
        assertTrue(keep(0)!!.first)
        assertTrue(silentFree())
    }

    @Test
    fun `foreign bans are named and left`() {
        for (mode in listOf("ignore", "deny")) {
            store.clear(); VoiceMutes.resetForTest(); car.log.clear()
            car.op = mode; car.flush()
            val r = giveBack()
            assertEquals(Did.FOREIGN, r.did(Part.ASSISTANT))
            assertEquals("Ассистента глушит не EvoDeck", r.title())
            assertEquals(mode, car.op)
            assertTrue(car.log.none { "appops set" in it })
            assertFalse("чужой долгом не стал", MuteVoiceBridge.owes(ctx))
            keep()
            assertEquals(mode, car.op)
        }
        // Чужой запрет не мешает вернуть своё.
        store.clear(); VoiceMutes.resetForTest()
        car.op = "ignore"; car.flush()
        pick("4106", "avm"); phrases(true)
        val r = giveBack()
        assertEquals(listOf(Did.FOREIGN, Did.ALREADY, Did.RETURNED, Did.RETURNED), r.dids())
        assertEquals("ignore", car.op)
        assertTrue(!car.avm && car.hookSet == "0")
    }

    @Test
    fun `ban of the whole uid is named and left`() {
        car.uidMode = "ignore"
        assertEquals(Did.FOREIGN, giveBack().did(Part.ASSISTANT))
        assertTrue(car.log.none { "appops set" in it })
        everythingMuted()
        val r = giveBack()
        assertEquals("свой снят, чужой назван", Did.FOREIGN, r.did(Part.ASSISTANT))
        assertTrue(r.text(), r.text().contains("на весь uid"))
        assertEquals("allow", car.op)
        assertTrue(car.log.none { "--uid" in it })
        assertEquals("deny", MuteVoicePlan.parseUidMode("Uid mode: PLAY_AUDIO: deny\nNo operations."))
        assertNull(MuteVoicePlan.parseUidMode("PLAY_AUDIO: ignore; time=+1h"))
    }

    /** `appops get` завис: свой запрет снимаем по записи, чужой не трогаем. */
    @Test
    fun `silent appops get falls back to the disk`() {
        everythingMuted()
        car.getSilent = true
        assertEquals(Did.RETURNED, giveBack().did(Part.ASSISTANT))
        assertEquals("allow", car.op)
        store.clear(); VoiceMutes.resetForTest()
        car.op = "ignore"; car.flush()
        assertEquals(Did.FOREIGN, giveBack().did(Part.ASSISTANT))
        assertEquals("ignore", car.op)
    }

    /** Выбранный на руле и так звучал: AppOps не трогаем, глушение выключаем. */
    @Test
    fun `chosen assistant stays chosen and audible`() {
        store[WheelVoice.KEY_TARGET] = WheelVoice.TARGET_SYSTEM
        assistant(true); clock += 600_000L; car.log.clear()
        val r = giveBack()
        assertEquals(listOf(Did.ALREADY, Did.RETURNED), listOf(r.did(Part.ASSISTANT), r.did(Part.OBSERVER)))
        assertTrue(car.log.none { "appops set" in it })
        assertEquals(WheelVoice.TARGET_SYSTEM, store[WheelVoice.KEY_TARGET])
        assertTrue(MuteVoiceBridge.keepsChosen(ctx) && togglesOff())
        assertTrue(r.text(), r.text().contains("Кнопка голоса вызывает штатного ассистента"))
    }

    /** Данные EvoDeck стёрли: тумблеров и записей нет, но флаг на машине говорит, что запрет наш. */
    @Test
    fun `own mute is recognised after reinstall`() {
        everythingMuted()
        store.clear(); VoiceMutes.resetForTest()
        val r = giveBack()
        assertEquals(Did.RETURNED, r.did(Part.ASSISTANT))
        assertTrue(silentFree())
    }

    @Test
    fun `return never touches system switches`() {
        everythingMuted(); giveBack()
        for (bad in listOf("setenforce", "WriteGate", "chcon", "settings put", " on ", "--uid")) assertTrue(bad, car.log.none { bad in it })
        val f = FeatureCatalog.byId(VoiceReturn.ACTION_ID)!!
        assertEquals(FeatureCatalog.S_SOUND, f.section)
        assertEquals("Вернуть звук ассистента", f.title)
    }

    /** Общему uid 1000 AppOps не ставим никогда: замолчала бы вся система. */
    @Test
    fun `appops is never used for the car`() {
        pick(*CarVoicePlan.ALL.toTypedArray())
        phrases(true); phrases(false); keep()
        assertTrue(car.log.none { "appops set" in it })
    }
}
