package com.evolute.evodeck.core.climate

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Таймаут блокирующего транспорта не маскируется под «ошибку, ничего не произошло». */
class ClimateControllerTest {

    private class Transport(private val blockMs: Long) : ClimateTransport {
        override val ready: Boolean = true
        var calls = 0
        override suspend fun set(key: String, value: String): TransportReply {
            calls++
            // Блокирующая запись не отменяется таймаутом withTimeout.
            withContext(NonCancellable) { delay(blockMs) }
            return TransportReply(true, "ok")
        }
    }

    private fun freshState(now: Long) = ClimateState(
        targetTemp = 22.0,
        power = true,
        receivedAt = now - 100
    )

    @Test
    fun timeoutReturnsUnknownAndDoesNotRetry() = runBlocking {
        val now = 1_000_000L
        val transport = Transport(blockMs = 80)
        val controller = ClimateController(
            transport = transport,
            clock = { now },
            writeTimeoutMs = 30
        )
        controller.confirmed = setOf(ClimateControl.TEMP)
        val result = controller.execute(ClimateCommands.temp(22.5), freshState(now))
        assertTrue("ожидался Unknown, получено $result", result is ClimateResult.Unknown)
        val unknown = result as ClimateResult.Unknown
        assertEquals("ID_HVAC_TEMP_FL", unknown.cmd.key)
        assertTrue(unknown.reason.contains("таймаут"))
        assertEquals(1, transport.calls)
    }

    @Test
    fun successStillReturnsSent() = runBlocking {
        val now = 1_000_000L
        val transport = Transport(blockMs = 0)
        val controller = ClimateController(transport = transport, clock = { now })
        controller.confirmed = setOf(ClimateControl.TEMP)
        val result = controller.execute(ClimateCommands.temp(22.5), freshState(now))
        assertTrue(result is ClimateResult.Sent)
        assertEquals(1, transport.calls)
    }
}
