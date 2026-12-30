package com.evolute.evodeck.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** «Что глушит ассистента»: сводка по выводу [DeviceDiag.muteCmd]. Строки `dumpsys audio` — из пакета 27.12.2026 10:40 (F515, 140). */
class VoiceDiagTest {

    private val pkg = "com.huawei.voice.car"

    private fun op(p: String, uid: Int, live: String, saved: String = "", pid: String = "", rc: String = "0", savedUid: String = "") =
        "$p uid=$uid pid=$pid saved=[$saved] saved_uid=[$savedUid] rc=$rc live=[$live]"

    private fun raw(
        toggle: Boolean = true,
        ops: String = op(pkg, 10028, "PLAY_AUDIO: ignore; time=+2d10h ago ", "op n=\"28\" m=\"1\"", "2669") + "\n" +
            op("com.seres.settings", 1000, "No operations. Default mode: allow ", "op n=\"28\" m=\"3\"", "3244") + "\n" +
            op("ru.yandex.yandexnavi", 10041, "PLAY_AUDIO: allow; time=+7m ago ", pid = "7828"),
        target: String = "<string name=\"voice_target\">navi</string>",
        maps: String = "$pkg pid=2669 \ncom.seres.settings pid=3244  4 /data/local/tmp/evodeck/bin/evo-carvoicehook64.so;",
        players: String = "piid:1087 type:android.media.AudioTrack u/pid:10050/22164 state:started attr:usage=USAGE_MEDIA content=CONTENT_TYPE_MUSIC flags=0xA00\n" +
            "piid:1095 type:android.media.AudioTrack u/pid:10028/2669 state:started attr:usage=USAGE_ASSISTANT content=CONTENT_TYPE_SPEECH flags=0x800\n" +
            "  ducked players piids:\n  muted player piids:",
        streams: String = "STREAM_MUSIC muted=false Current: 1000000 (bus): 14",
        events: String = "12-27 10:38:16:362 new player piid:1007 uid/pid:10028/2669 type:android.media.AudioTrack attr:AudioAttributes: usage=USAGE_ASSISTANT content=CONTENT_TYPE_SPEECH\n" +
            "12-27 10:39:06:855 requestAudioFocus() from uid/pid 10028/2669 clientId=x callingPack=$pkg req=3 flags=0x0 sdk=29\n" +
            "12-27 10:39:10:477 new player piid:1127 uid/pid:10028/2669 type:android.media.AudioTrack attr:AudioAttributes: usage=USAGE_ASSISTANT content=CONTENT_TYPE_UNKNOWN"
    ) = "=== toggles\n    <string name=\"car_voice_items\">4110 light avm</string>\n    <boolean name=\"f_car_voice_mute\" value=\"true\" />\n" +
        "    <boolean name=\"f_mute_voice\" value=\"$toggle\" />\n=== voice target\n    $target\n" +
        "=== voice settings\nname=\"voice_recognition_service\" value=\"\"\nname=\"voice_interaction_service\" value=\"com.x/.V\"\nname=\"assistant\" value=\"\"\n" +
        "=== appops PLAY_AUDIO\n$ops\n=== helpers\nevo-voice-apply.sh: APPLY_OK evo-voice alive pid=6976\n=== hook maps\n$maps\ndumpsys audio rc=0 size=71234\n" +
        "=== audio focus\n  source:android.os.BinderProxy@e2 -- pack: YandexMusicLite.KorenskoyR -- client: c -- gain: GAIN -- flags: DELAY_OK -- loss: none -- notified: true -- uid: 10050\n" +
        "=== audio players\n$players\n=== audio streams\n$streams\n=== assistant events\n$events\n=== car audio\n"

    private fun sum(raw: String) = VoiceDiag.summary(raw)

    private val chosen = "<string name=\"voice_target\">system</string>"

    /** Ассистента выбрали на кнопку при включённом глушении: до 1.137 EvoDeck вызывал его и сам же лишал голоса. */
    @Test
    fun chosenAssistantIsNotBlamedOnTheToggle() {
        val stuck = sum(raw(target = chosen))
        assertEquals("ассистент выбран на руле и должен звучать, но запрет EvoDeck (PLAY_AUDIO=ignore) ещё не снят: вернёт сам за несколько минут", stuck.verdict)
        assertTrue(stuck.text, "кнопка голоса (231): штатный ассистент" in stuck.lines)
        val off = sum(raw(target = chosen).replace("=== toggles\n", "=== toggles\n    <boolean name=\"f_voice_keep_chosen\" value=\"false\" />\n"))
        assertEquals("заглушил EvoDeck — включён тумблер «Глушить голос штатного ассистента» (PLAY_AUDIO=ignore). " +
            "Ассистент выбран на руле, но «Не глушить выбранный ассистент» выключен", off.verdict)
        val heard = sum(raw(target = chosen, ops = op(pkg, 10028, "PLAY_AUDIO: allow ", pid = "1")))
        assertEquals("причины не видно: запрета на звук нет, плееры и потоки не заглушены", heard.verdict)
        assertTrue(heard.text, heard.lines.any { it.startsWith("решение EvoDeck: штатный ассистент звучит: он выбран на руле") })
        // Выбран другой кнопкой руля: в файлах этого не видно, говорит само приложение.
        assertTrue(VoiceDiag.summary(raw(), MuteVoicePlan.Want.CHOSEN).verdict.startsWith("ассистент выбран на руле и должен звучать"))
    }

    /** Данные пакета 27.12.2026 10:40, кнопка — на Навигатор: ассистент говорил и просил фокус, а звука не было. */
    @Test
    fun packetOf27December_mutedByEvoDeckToggle() {
        val s = sum(raw())
        assertEquals("заглушил EvoDeck — включён тумблер «Глушить голос штатного ассистента» (PLAY_AUDIO=ignore)", s.verdict)
        for (l in listOf(
            "тумблер «Глушить голос штатного ассистента»: ВКЛЮЧЁН; «Не глушить выбранный ассистент»: ВКЛЮЧЁН",
            "PLAY_AUDIO у ассистента: сейчас ignore, в файле ignore; pid 2669",
            "звук разрешён: com.seres.settings, ru.yandex.yandexnavi",
            "ассистент начинал говорить: 2 раз, последний — 12-27 10:39:10:477; сейчас играет: да",
            "аудиофокус сейчас: YandexMusicLite.KorenskoyR (GAIN, потеря none)",
            "решение EvoDeck: штатный ассистент заглушён",
            "кнопка голоса (231): Алиса в Яндекс Навигаторе",
            "помощники системы: voice_recognition_service=пусто, voice_interaction_service=com.x/.V, assistant=пусто",
            "тумблер «Глушить только подсказки машины» (ассистента не касается): ВКЛЮЧЁН, велено молчать: 1, из них предупреждений безопасности 0; отмечены без подтверждения и звучат: 4110 avm",
            "библиотеки: com.seres.settings pid=3244  4 /data/local/tmp/evodeck/bin/evo-carvoicehook64.so;"
        )) assertTrue("$l\n${s.text}", l in s.lines)
        assertFalse(s.text, "НЕ СОБРАНО" in s.text)
        assertTrue(VoiceDiag.report(raw()).startsWith("${VoiceDiag.TITLE}\nВЫВОД: заглушил EvoDeck"))
    }

    @Test
    fun muteWithoutToggleIsForeignOrLeftover() {
        val head = "звук запрещён (PLAY_AUDIO=ignore), но тумблер EvoDeck выключен"
        val s = sum(raw(toggle = false))
        assertEquals("$head и ставил не EvoDeck: включить и выключить тумблер — вернётся", s.verdict)
        val ours = "$head: осталось после EvoDeck, он вернёт звук сам за несколько минут"
        assertEquals(ours, sum(raw(toggle = false).replace("=== helpers\n", "=== helpers\nvoice-mute.on=on\n")).verdict)
        assertEquals(ours, sum(raw(toggle = false).replace("=== toggles\n", "=== toggles\n    <string name=\"mute_voice_prev_$pkg\">default</string>\n")).verdict)
        assertTrue("режим всего uid важнее", sum(raw(toggle = false, ops = op(pkg, 10028, "Uid mode: PLAY_AUDIO: deny PLAY_AUDIO: allow ", pid = "1")))
            .verdict.startsWith("звук запрещён (PLAY_AUDIO=deny)"))
    }

    /** Файл система пишет с опозданием: спрашиваем её саму, а в файл смотрим, только когда она молчит. */
    @Test
    fun liveModeWinsOverStaleFile() {
        val live = sum(raw(ops = op(pkg, 10028, "PLAY_AUDIO: allow ", "op n=\"28\" m=\"1\"", "1")))
        assertEquals("тумблер «Глушить голос штатного ассистента» включён, но запрета на звук нет — ассистент слышен", live.verdict)
        assertTrue(live.text, "PLAY_AUDIO у ассистента: сейчас allow, в файле ignore; pid 1" in live.lines)
        val hung = sum(raw(ops = op(pkg, 10028, "", "op n=\"28\" m=\"1\"", "1", rc = "137")))
        assertTrue(hung.verdict, hung.verdict.startsWith("заглушил EvoDeck"))
        assertTrue(hung.text, "PLAY_AUDIO у ассистента: сейчас не ответил (rc=137), в файле ignore; pid 1" in hung.lines)
        assertTrue(sum(raw(ops = op(pkg, 10028, "", "", "1", "137", savedUid = "op n=\"28\" m=\"1\""))).verdict.startsWith("заглушил"))
        assertEquals("право на звук не прочитано, причина не ясна", sum(raw(ops = op(pkg, 10028, "", pid = "1", rc = "137"))).verdict)
    }

    @Test
    fun otherReasonsAreNamed() {
        val open = op(pkg, 10028, "No operations. ", pid = "2669")
        assertEquals("причины не видно: запрета на звук нет, плееры и потоки не заглушены", sum(raw(false, open)).verdict)
        assertTrue(sum(raw(false, open, players = "piid:7 type:x u/pid:10028/2669 state:started attr:y\nducked players piids:\nmuted player piids: 5 7"))
            .verdict.startsWith("система заглушила плеер ассистента (piid 7)"))
        assertEquals("чужой плеер не в счёт", "причины не видно: запрета на звук нет, плееры и потоки не заглушены",
            sum(raw(false, open, players = "piid:7 type:x u/pid:10050/1 state:started attr:y\nmuted player piids: 7")).verdict)
        assertEquals("запрета на звук нет; возможно: заглушены потоки STREAM_ASSISTANT; в последних событиях он и не начинал говорить",
            sum(raw(false, open, players = "", streams = "STREAM_MUSIC muted=false Current: 5\nSTREAM_ASSISTANT muted=true Current: 0", events = "")).verdict)
        assertTrue(sum(raw(false, open, maps = "$pkg pid=2669  1 /data/local/tmp/other/x.so;")).verdict.endsWith("в процессе ассистента посторонняя библиотека"))
        assertEquals("процесс ассистента не запущен", sum(raw(false, op(pkg, 10028, "No operations. "))).verdict)
        assertEquals("ассистент com.huawei.voice.car не установлен", sum(raw(false, op("com.seres.settings", 1000, "No operations. "))).verdict)
        val navi = sum(raw(false, open + "\n" + op("ru.yandex.yandexnavi", 10041, "PLAY_AUDIO: ignore ")))
        assertTrue(navi.text, "ЕЩЁ ЗАГЛУШЁН: ru.yandex.yandexnavi — сейчас ignore, в файле записи нет" in navi.lines)
    }

    @Test
    fun buttonTargetIsExplained() {
        val s = sum(raw(target = "<string name=\"voice_target\">custom</string>\n    <string name=\"voice_package\">su.dsr.x</string>"))
        assertTrue(s.text, "кнопка голоса (231): приложение su.dsr.x" in s.lines)
        assertTrue("не задано — штатный", "кнопка голоса (231): штатный ассистент" in sum(raw(target = "")).lines)
    }

    /** Что из фраз машины молчит — по ответу хука, а не по списку в настройках. */
    @Test
    fun realSilentPhrasesAreNamed() {
        fun phrases(alive: String, uptime: String = "1003.20 1.0", avm: Boolean = false, maps: String? = null) = VoiceDiag.silentPhrases(
            (if (maps == null) raw() else raw(maps = maps)).replace("=== helpers\n", "=== helpers\ncarvoice.alive=$alive\nuptime=$uptime\n" +
                "evo-avmvoice-apply.sh: ${if (avm) "APPLY_OK evo-avmvoice alive pid=22765" else "APPLY_FAIL evo-avmvoice not running"}\n"))
        val head = "фразы машины молчат на самом деле: "
        assertEquals(head + "фраз 2, из них предупреждений безопасности 1 [4109 light] — БЕЗОПАСНОСТЬ: 4109 «Машина приближается сзади»; комфорт: light «Включите фары»",
            phrases("1000 ver=3 voices=17 bad=0 miss=phone set=1 4109 light phone   ").replace("[light 4109]", "[4109 light]"))
        assertTrue(phrases("1000 ver=3 miss=- set=0", avm = true).contains("предупреждений безопасности 1 [avm] — БЕЗОПАСНОСТЬ: avm «Парковка начата»"))
        assertEquals(head + "ни одна", phrases("1000 ver=3 miss=- set=0"))
        assertEquals("хука в процессе нет — строка прошлой загрузки не в счёт", head + "ни одна", phrases("1000 ver=3 miss=- set=1 4109", maps = "com.seres.settings pid=3244 "))
        assertEquals(head + "про фразы Настроек неизвестно: хук загружен, но не отвечает", phrases("500 ver=3 miss=- set=1 4109"))
        assertTrue(VoiceDiag.silentPhrases("").endsWith("не прочитано"))
        val s = sum(raw().replace("=== toggles\n", "=== toggles\n    <string name=\"car_voice_safety_ok\">4110</string>\n") +
            "=== car voice suppressed\n12-27 10:11:02.100 4109 ADS_SPEAK_BEWARE_BEHIND — подавлено\nup=5 SUPPRESSED phone X=1 — подавлено\n")
        assertTrue(s.text, s.lines.any { it.endsWith("велено молчать: 2, из них предупреждений безопасности 1; отмечены без подтверждения и звучат: avm") })
        assertTrue(s.text, "не прозвучало из-за глушения, последнее: 12-27 10:11:02 4109 «Машина приближается сзади»; up=5 SUPPRESSED phone X=1" in s.lines)
    }

    /** Недочитанный вывод не выдаём за «всё в порядке». */
    @Test
    fun missingSectionsAreNamed() {
        val cut = raw().substringBefore("=== audio focus").replace("rc=0 size=71234", "rc=137 size=0")
        val s = sum(cut)
        assertTrue(s.verdict.startsWith("заглушил EvoDeck"))
        assertTrue(s.text, "НЕ СОБРАНО: аудиофокус, плееры, громкость потоков, звук ассистента" in s.lines)
        assertTrue(s.text, "НЕ СОБРАНО: dumpsys audio rc=137 size=0" in s.lines)
        assertFalse("вывод есть — код не важен", "НЕ СОБРАНО" in sum(raw().replace("rc=0 size", "rc=127 size")).text)
        assertTrue("срок вышел посередине", "НЕ СОБРАНО: dumpsys audio rc=137 size=71234" in sum(raw().replace("rc=0 size", "rc=137 size")).lines)
        val none = sum("")
        assertEquals("право на звук не прочитано, причина не ясна", none.verdict)
        assertTrue(none.text, "тумблер «Глушить голос штатного ассистента»: не прочитан; «Не глушить выбранный ассистент»: не прочитан" in none.lines)
    }
}
