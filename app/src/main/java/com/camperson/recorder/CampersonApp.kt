package com.camperson.recorder

import android.app.Application
import com.camperson.recorder.settings.SettingsStore

class CampersonApp : Application() {
    override fun onCreate() {
        super.onCreate()
        SettingsStore.init(this)
    }
}
