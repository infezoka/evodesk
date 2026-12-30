package com.evolute.evodeck.ui.access

import com.evolute.evodeck.core.perm.PermExec
import com.evolute.evodeck.core.perm.PermissionManager
import com.evolute.evodeck.core.perm.PermissionManager.Item
import com.evolute.evodeck.core.perm.PermissionManager.Kind
import com.evolute.evodeck.core.perm.PermissionManager.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class OverlayAccessTest {

    private val self = "com.evolute.evodeck"

    private fun report(state: State, already: Boolean = false, detail: String = "") = PermissionManager.Report(
        "app.yamusic.car", 0,
        listOf(Item(OverlayAccess.OP, "Поверх других приложений", Kind.APPOP, true, state, detail, already)),
        granted = 1, skipped = 0, failures = 0
    )

    @Test
    fun packageComesOnlyFromPackageUri() {
        assertEquals("app.yamusic.car", OverlayAccess.pkgFrom("package", "app.yamusic.car", self))
        assertNull(OverlayAccess.pkgFrom(null, null, self))
        assertNull(OverlayAccess.pkgFrom("package", "", self))
        assertNull(OverlayAccess.pkgFrom("https", "app.yamusic.car", self))
        assertNull("себе доступ выдаёт SelfGrant", OverlayAccess.pkgFrom("package", self, self))
        // Имя уходит в shell без кавычек.
        assertNull(OverlayAccess.pkgFrom("package", "a.b; reboot", self))
        assertNull(OverlayAccess.pkgFrom("package", "a.b\$(id)", self))
    }

    @Test
    fun resultTellsTheTruth() {
        assertEquals("Я.Музыка: окна поверх других разрешены", OverlayAccess.done("Я.Музыка", report(State.GRANTED)))
        assertEquals(
            "Я.Музыка: не удалось — команда зависла",
            OverlayAccess.done("Я.Музыка", report(State.DENIED, detail = "команда зависла"))
        )
        assertTrue(OverlayAccess.done("Я.Музыка", report(State.UNKNOWN)).contains("не подтверждено"))
    }

    /** Подсказка нужна, только когда доступ появился сейчас: приложение само тумблер не включит. */
    @Test
    fun hintOnlyForNewlyGrantedOverlay() {
        assertTrue(PermExec.overlayHint(report(State.GRANTED)).orEmpty().contains("ещё раз"))
        assertNull(PermExec.overlayHint(report(State.GRANTED, already = true)))
        assertNull(PermExec.overlayHint(report(State.DENIED)))
    }

    /** Экран ловит только запрос с пакетом и не попадает в задачу EvoDeck. */
    @Test
    fun manifestDeclaresNarrowFilter() {
        val xml = listOf(File("src/main/AndroidManifest.xml"), File("app/src/main/AndroidManifest.xml"))
            .first { it.isFile }.readText()
        val body = xml.substringAfter("android:name=\".ui.access.OverlayAccessActivity\"").substringBefore("</activity>")
        assertTrue(body.contains("android.settings.action.MANAGE_OVERLAY_PERMISSION"))
        assertTrue(body.contains("<data android:scheme=\"package\" />"))
        assertTrue(body.contains("android:taskAffinity=\"\""))
        assertEquals(1, Regex("<intent-filter").findAll(body).count())
    }
}
