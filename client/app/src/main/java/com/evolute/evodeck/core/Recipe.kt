package com.evolute.evodeck.core

import org.json.JSONObject

class Recipe(
    val ips: List<String>,
    val port: Int,
    val tester: Int,
    val ecu: Int,
    val session: ByteArray,
    val seedReq: ByteArray,
    val keySend: ByteArray,
    val seedKeyAdd: IntArray,
    val routine: ByteArray,
    val aesSeedReq: ByteArray?,
    val aesKeySend: ByteArray?,
    val aesKeys: List<ByteArray>,
    val aesConst: ByteArray?
) {
    companion object {
        fun fromJson(o: JSONObject): Recipe {
            val ipsArr = o.getJSONArray("ips")
            val ips = ArrayList<String>(ipsArr.length())
            for (i in 0 until ipsArr.length()) {
                val s = ipsArr.getString(i).trim()
                if (s.isNotEmpty()) ips.add(s)
            }
            val aes = o.optJSONObject("aes")
            val keys = ArrayList<ByteArray>()
            aes?.optJSONArray("keys")?.let { arr ->
                for (i in 0 until arr.length()) keys.add(unhex(arr.getString(i)))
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
                routine = bytes(o.getJSONArray("routine")),
                aesSeedReq = aes?.optJSONArray("seedReq")?.let { bytes(it) },
                aesKeySend = aes?.optJSONArray("keySend")?.let { bytes(it) },
                aesKeys = keys,
                aesConst = aes?.optString("const")?.takeIf { it.isNotBlank() }?.let { unhex(it) }
            )
        }

        private fun bytes(a: org.json.JSONArray): ByteArray =
            ByteArray(a.length()) { a.getInt(it).toByte() }

        private fun ints(a: org.json.JSONArray): IntArray =
            IntArray(a.length()) { a.getInt(it) and 0xff }

        private fun unhex(s: String): ByteArray {
            val clean = s.filter { !it.isWhitespace() }
            return ByteArray(clean.length / 2) {
                ((Character.digit(clean[it * 2], 16) shl 4) or
                    Character.digit(clean[it * 2 + 1], 16)).toByte()
            }
        }
    }
}
