package com.evolute.sleepfix

import android.app.Application

/** Журнал крашей в файл: приложение на этой прошивке не видно в logcat. */
class SleepFixApp : Application() {
    override fun onCreate() {
        super.onCreate()
        SleepLog.installCrashHandler(this)
    }
}
