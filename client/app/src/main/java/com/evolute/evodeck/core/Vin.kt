package com.evolute.evodeck.core

import java.util.Locale

/** VIN для `seres.vehicle.config.vin`: 17 символов A-Z/0-9, без I, O, Q. */
object Vin {
    private val VALID = Regex("^[A-HJ-NPR-Z0-9]{17}$")

    fun normalize(raw: String): String = raw.trim().uppercase(Locale.ROOT)

    fun isValid(raw: String): Boolean = VALID.matches(normalize(raw))
}
