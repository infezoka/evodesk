package com.evolute.sleepfix.adb

/** Копия `core/Hex.kt` EvoDeck (нужен только Doip для журнала сессии). */
object Hex {
    fun encode(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
