package com.evolute.evodeck.core.modem

/** Команда сбора модемной диагностики для пакета «Логи → Отправить». */
object ModemDiag {
    const val CMD = "sh /data/local/tmp/evodeck/apply/evo-modem.sh diag 2>&1"
}
