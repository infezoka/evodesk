package com.evolute.evodeck.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File

/** Сетевые клиенты: имена файлов, обязательные метаданные, лимиты, multipart. */
class NetSafetyTest {

    private fun item(sha: String, size: Long) =
        ExtrasClient.Item("x", "p", "1.0", 1, "x.apk", size, sha)

    @Test
    fun extrasVersionIsSafeForFileName() {
        assertEquals("1.2.3-beta", ExtrasClient.safeVersion("1.2.3-beta"))
        val bad = ExtrasClient.safeVersion("../../shared_prefs/x")
        assertFalse(bad, bad.contains("/"))
        assertFalse(bad, bad.contains(".."))
        assertEquals("unknown", ExtrasClient.safeVersion(""))
        assertTrue(ExtrasClient.safeVersion("9".repeat(100)).length <= 40)
    }

    @Test
    fun extrasRequireShaAndSize() {
        val sha = "0123456789abcdef".repeat(4)
        assertTrue(ExtrasClient.metaOk(item(sha, 10)))
        assertFalse(ExtrasClient.metaOk(item("", 10)))
        assertFalse(ExtrasClient.metaOk(item(sha, 0)))
        assertFalse(ExtrasClient.metaOk(item("zz", 10)))
    }

    @Test
    fun catalogReadIsBounded() {
        assertArrayEquals(ByteArray(10) { 1 }, readLimited(ByteArrayInputStream(ByteArray(10) { 1 }), 10))
        assertNull(readLimited(ByteArrayInputStream(ByteArray(11)), 10))
    }

    @Test
    fun tripUrlHttpsOnly() {
        assertTrue(TripUploadStore.validUrl("https://ha.local:8123/api/upload"))
        assertFalse("cleartext при targetSdk 34 не работает", TripUploadStore.validUrl("http://192.168.1.10/up"))
        assertFalse(TripUploadStore.validUrl("ftp://x/y"))
        assertFalse(TripUploadStore.validUrl("https://"))
    }

    @Test
    fun multipartLengthMatchesBody() {
        val f = File.createTempFile("evo-mp", ".csv")
        try {
            f.writeText("a,b\n1,2\n")
            val mp = Multipart("----b").apply {
                field("device", "F515")
                field("note", "тест")
                file("files", f)
            }
            val out = ByteArrayOutputStream()
            mp.writeTo(out)
            assertEquals(mp.length(), out.size().toLong())
            assertTrue(out.toString("UTF-8").endsWith("------b--\r\n"))
        } finally {
            f.delete()
        }
    }
}
