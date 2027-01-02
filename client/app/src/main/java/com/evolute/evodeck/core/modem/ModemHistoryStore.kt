package com.evolute.evodeck.core.modem

import android.content.Context
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Локальный журнал исходящих SMS и последних USSD-ответов (с ограниченными правами файла). */
object ModemHistoryStore {

    private const val PREFS = "modem_messages"
    private const val KEY_OUT = "outgoing"
    private const val KEY_USSD = "ussd"
    private const val MAX = 100

    @Synchronized
    fun outgoing(ctx: Context): List<ModemSmsMessage> {
        val raw = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_OUT, "[]").orEmpty()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                ModemSmsMessage(
                    index = o.optInt("index", -1),
                    sender = o.optString("number"),
                    date = o.optString("date"),
                    text = decode(o.optString("text")),
                    incoming = false,
                    status = o.optString("status")
                )
            }
        }.getOrDefault(emptyList())
    }

    @Synchronized
    fun addOutgoing(ctx: Context, number: String, text: String, status: String) {
        val items = ArrayList(outgoing(ctx))
        items.add(
            0,
            ModemSmsMessage(
                sender = number,
                date = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date()),
                text = text,
                incoming = false,
                status = status
            )
        )
        save(ctx, items.take(MAX))
    }

    private fun save(ctx: Context, items: List<ModemSmsMessage>) {
        val arr = JSONArray()
        for (m in items) {
            arr.put(
                JSONObject()
                    .put("number", m.sender)
                    .put("date", m.date)
                    .put("text", encode(m.text))
                    .put("status", m.status)
            )
        }
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_OUT, arr.toString()).apply()
    }

    fun lastUssd(ctx: Context): String =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_USSD, "").orEmpty()

    @Synchronized
    fun setLastUssd(ctx: Context, code: String, answer: String) {
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_USSD, "$code\n$answer").apply()
    }

    private fun encode(s: String): String =
        Base64.encodeToString(s.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)

    private fun decode(s: String): String =
        runCatching { String(Base64.decode(s, Base64.NO_WRAP), Charsets.UTF_8) }.getOrDefault(s)
}
