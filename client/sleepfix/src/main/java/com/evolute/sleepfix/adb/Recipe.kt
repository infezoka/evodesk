package com.evolute.sleepfix.adb

import org.json.JSONObject

/**
 * Параметры DoIP-рутины включения ADB (`assets/recipe.json`).
 *
 * Копия `core/Recipe.kt` EvoDeck, из которой убраны поля, которых нет в `Doip.enable`:
 * `dataOn`/`dataOff` и ветка `aes`. Значения — из `client/app/src/main/assets/recipe.json`.
 */
class Recipe(
    val ips: List<String>,
    val port: Int,
    val tester: Int,
    val ecu: Int,
    val session: ByteArray,
    val seedReq: ByteArray,
    val keySend: ByteArray,
    val seedKeyAdd: IntArray,
    val routine: ByteArray
) {
    companion object {
        fun fromJson(o: JSONObject): Recipe {
            val ipsArr = o.getJSONArray("ips")
            val ips = ArrayList<String>(ipsArr.length())
            for (i in 0 until ipsArr.length()) {
                val s = ipsArr.getString(i).trim()
                if (s.isNotEmpty()) ips.add(s)
            }
            return Recipe(
                ips = ips,
                port = o.getInt("port"),
                tester = o.getInt("tester"),
                ecu = o.getInt("ecu"),
                session = bytes(o.getJSONArray("session")),
                seedReq = bytes(o.getJSONArray("seedReq")),
                keySend = bytes(o.getJSONArray("keySend")),
                seedKeyAdd = ints(o.getJSONArray("seedKeyAdd")),
                routine = bytes(o.getJSONArray("routine"))
            )
        }

        private fun bytes(a: org.json.JSONArray): ByteArray =
            ByteArray(a.length()) { a.getInt(it).toByte() }

        private fun ints(a: org.json.JSONArray): IntArray =
            IntArray(a.length()) { a.getInt(it) and 0xff }
    }
}
