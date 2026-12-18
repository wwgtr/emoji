package com.wwgtr.emoji

import android.app.Application

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        OperationLog.init(this)
        ShizukuManager.attach(this)
    }
}
