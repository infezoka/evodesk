package com.evolute.evodeck.core.voice

import android.content.Context
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import org.json.JSONObject

data class VoiceJob(
    val id: String,
    val command: String,
    val args: JSONObject
)

/**
 * Tiny HTTP client for the multi-tenant relay. It only knows the site id and
 * the device token; the server never sends shell, only command IDs.
 */
object VoiceApi {

    fun poll(ctx: Context): VoiceJob? {
        val s = VoiceConfig.load(ctx)
        if (s.siteId.isBlank() || s.deviceToken.isBlank()) return null
        val path = "/v1/voice/poll?site=" + enc(s.siteId)
        val text = get(ctx, path, s.deviceToken) ?: return null
        val o = runCatching { JSONObject(text) }.getOrNull() ?: return null
        if (o.isNull("id")) return null
        val id = o.optString("id", "")
        val command = o.optString("command", "")
        if (id.isBlank() || command.isBlank()) return null
        return VoiceJob(id, command, o.optJSONObject("args") ?: JSONObject())
    }

    fun result(
        ctx: Context,
        job: VoiceJob,
        ok: Boolean,
        state: String,
        message: String
    ) {
        val s = VoiceConfig.load(ctx)
        val body = JSONObject()
            .put("id", job.id)
            .put("command", job.command)
            .put("ok", ok)
            .put("state", state)
            .put("message", message.take(500))
            .toString()
        post(ctx, "/v1/voice/result", s.deviceToken, body)
    }

    private fun get(ctx: Context, path: String, token: String): String? {
        val conn = URL(VoiceConfig.effectiveBaseUrl(VoiceConfig.load(ctx)) + path)
            .openConnection() as HttpURLConnection
        conn.setRequestProperty("X-Device-Token", token)
        conn.connectTimeout = 8_000
        conn.readTimeout = 12_000
        return try {
            if (conn.responseCode !in 200..299) null
            else conn.inputStream.bufferedReader().use { it.readText() }
        } catch (_: Throwable) {
            null
        } finally {
            conn.disconnect()
        }
    }

    private fun post(ctx: Context, path: String, token: String, body: String) {
        val conn = URL(VoiceConfig.effectiveBaseUrl(VoiceConfig.load(ctx)) + path)
            .openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.setRequestProperty("X-Device-Token", token)
        conn.setRequestProperty("Content-Type", "application/json")
        conn.connectTimeout = 8_000
        conn.readTimeout = 12_000
        try {
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            conn.responseCode
        } catch (_: Throwable) {
        } finally {
            conn.disconnect()
        }
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
}
