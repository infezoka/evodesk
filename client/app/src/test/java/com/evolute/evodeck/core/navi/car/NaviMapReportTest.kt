package com.evolute.evodeck.core.navi.car

import com.evolute.evodeck.core.navi.car.NaviMapReport.Refusal
import com.evolute.evodeck.core.navi.car.NaviMapReport.Trip
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NaviMapReportTest {

    private val ready = NaviMapReport(navigator = "31.1.3", service = "Car", cluster = true, api = "1…7", surfaceAsked = true, width = 580, height = 400)
    private val trip = Trip("налево", "350 м", "улица Лесная", 4, "17:42", "18 км")

    @Test
    fun verdictNamesTheFirstObstacle() {
        assertTrue(NaviMapReport().verdict.contains("не установлен"))
        assertTrue(NaviMapReport(navigator = "1").verdict.contains("нет службы"))
        assertTrue(ready.copy(surfaceAsked = false).verdict.contains("карту не запросил"))
        assertTrue(ready.verdict.contains("ничего в нём не нарисовал"))
        assertTrue(ready.copy(frames = 40).verdict.contains("кадр пустой"))
        assertEquals("Навигатор отдал карту 580×400", ready.copy(frames = 40, picture = true).verdict)
    }

    @Test
    fun unknownHostIsToldApartFromOtherFailures() {
        val trace = "java.lang.IllegalArgumentException: Unknown host 'com.evolute.evodeck', uid:10053\n\tat x.y"
        assertTrue(NaviMapReport.isUnknownHost(trace, security = false))
        assertTrue(NaviMapReport.isUnknownHost(null, security = true))
        assertFalse(NaviMapReport.isUnknownHost("java.lang.IllegalStateException: no session", security = false))
        assertEquals("Unknown host 'com.evolute.evodeck', uid:10053", NaviMapReport.reason(trace))
        assertEquals("причина не названа", NaviMapReport.reason(null))
        assertTrue(ready.copy(refusal = Refusal("проверка программы", "…", true)).verdict.contains("не пустил EvoDeck"))
        assertTrue(ready.copy(refusal = Refusal("запуск", "нет ответа", false)).verdict.contains("«запуск»: нет ответа"))
    }

    /** Файл уходит разработчику: по улице и времени прибытия видно, где человек и куда едет. */
    @Test
    fun fileHasNoStreetOrArrival() {
        val r = ready.copy(frames = 40, picture = true, trip = trip, steps = listOf("  0.1 с  связь есть"))
        val f = r.file("2026-12-27 17:00:00", "1.147")
        assertFalse(f, f.contains("Лесная") || f.contains("17:42"))
        assertTrue(f, f.contains("улица: есть") && f.contains("прибытие: есть") && f.contains("манёвр: налево"))
        assertTrue("на экране — целиком", r.tripLine(withRoad = true)!!.contains("улица Лесная"))
    }

    @Test
    fun tripLineOnlyWhenMapWasReached() {
        assertNull(NaviMapReport().tripLine(true))
        assertNull(ready.copy(refusal = Refusal("a", "b", true)).tripLine(true))
        assertTrue(ready.tripLine(true)!!.contains("постройте"))
        assertNotNull(ready.copy(trip = trip).tripLine(true))
    }

    /** Манёвр приходит из шаблона, прибытие — из поездки, в любом порядке. */
    @Test
    fun laterEmptyFieldsKeepEarlierOnes() {
        val a = Trip(maneuver = "налево", lanes = 3).plus(Trip(arrival = "17:42")).plus(Trip(distance = "80 м"))
        assertEquals(Trip("налево", "80 м", null, 3, "17:42", null), a)
        assertTrue(Trip().isEmpty)
    }

    @Test
    fun onlyStandingStill() {
        assertNotNull(NaviMapReport.busyReason(5))
        assertNull(NaviMapReport.busyReason(0))
        assertNull("скорость неизвестна: приборку проверка не трогает", NaviMapReport.busyReason(null))
    }

    @Test
    fun maneuversAreNamed() {
        assertEquals("налево", NaviMapReport.maneuver(7))
        assertEquals("направо", NaviMapReport.maneuver(8))
        assertEquals("прямо", NaviMapReport.maneuver(36))
        for (i in (1..29) + (32..50)) assertFalse("$i", NaviMapReport.maneuver(i).startsWith("код"))
        assertEquals("код 0", NaviMapReport.maneuver(0))
    }
}
