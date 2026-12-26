package com.camperson.recorder

import android.app.Activity
import android.app.Application
import android.os.Bundle
import com.camperson.recorder.settings.SettingsStore

class CampersonApp : Application() {

    private var startedActivities = 0

    /** 是否有已 Started 的 Activity(应用可见)。 */
    val isAppVisible: Boolean
        get() = startedActivities > 0

    override fun onCreate() {
        super.onCreate()
        instance = this
        SettingsStore.init(this)
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            // minSdk 26 < 29:该接口此版本段没有默认实现,必须全部覆写
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityStarted(activity: Activity) { startedActivities++ }
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) { startedActivities-- }
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }

    companion object {
        private lateinit var instance: CampersonApp

        /** 服务线程与生命周期回调同在主线程,直接读即可。 */
        @JvmStatic
        fun appIsVisible(): Boolean = instance.isAppVisible
    }
}
