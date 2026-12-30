package com.evolute.evodeck.core

/** Внешние ссылки приложения — одно место для замены. */
object Links {
    /** «Поддержать проект» / «Спасибо» (CloudTips). */
    const val THANKS_URL = "https://pay.cloudtips.ru/p/de260b0a"

    /** Короткая подпись ссылки для показа текстом (без схемы). */
    fun display(url: String): String = url.removePrefix("https://").removePrefix("http://").trimEnd('/')
}
