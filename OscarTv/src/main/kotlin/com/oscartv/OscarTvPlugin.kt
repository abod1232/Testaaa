package com.oscartv

import android.content.Context
import androidx.fragment.app.FragmentActivity
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class OscarTvPlugin : Plugin() {
    override fun load(context: Context) {
        // تسجيل المزود مع تمرير الـ Context لدعم الـ SharedPreferences
        registerMainAPI(OscarTvProvider(context))

        // ربط نافذة الإعدادات
        openSettings = { activityContext ->
            (activityContext as? FragmentActivity)?.let { activity ->
                val settingsFragment = OscarTvSettings()
                settingsFragment.show(activity.supportFragmentManager, "OscarTvSettings")
            }
        }
    }
}
