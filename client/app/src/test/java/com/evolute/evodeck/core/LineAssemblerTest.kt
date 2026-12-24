package com.evolute.evodeck.core

import org.junit.Assert.assertEquals
import org.junit.Test

class LineAssemblerTest {

    private fun collect(vararg chunks: ByteArray, max: Int = 64 * 1024): List<String> {
        val out = ArrayList<String>()
        val a = LineAssembler(max)
        chunks.forEach { a.feed(it) { line -> out.add(line) } }
        return out
    }

    @Test
    fun splitsLineAcrossPackets() {
        val text = "EVOCAR_T t=1 0x1=2\n"
        val bytes = text.toByteArray()
        val cut = 7
        val out = collect(bytes.copyOfRange(0, cut), bytes.copyOfRange(cut, bytes.size))
        assertEquals(listOf("EVOCAR_T t=1 0x1=2"), out)
    }

    @Test
    fun keepsSeveralLinesFromOnePacket() {
        val out = collect("a\nb\nc".toByteArray())
        assertEquals(listOf("a", "b"), out)
    }

    @Test
    fun stripsCarriageReturn() {
        val out = collect("a\r\nb\r\n".toByteArray())
        assertEquals(listOf("a", "b"), out)
    }

    @Test
    fun survivesUtf8Split() {
        val bytes = "привет\n".toByteArray(Charsets.UTF_8)
        val out = collect(bytes.copyOfRange(0, 4), bytes.copyOfRange(4, bytes.size))
        assertEquals(listOf("привет"), out)
    }

    @Test
    fun dropsOversizedLineAndRecovers() {
        val out = collect("123456789\nok\n".toByteArray(), max = 8)
        assertEquals(listOf("ok"), out)
    }
}
