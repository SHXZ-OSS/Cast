package com.shxzhy.cast

import android.app.Application
import android.os.StrictMode
import com.shxzhy.cast.data.AppUpdater
import com.shxzhy.cast.rtc.ensureCastNotificationChannel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class CastApp : Application() {
    override fun onCreate() {
        super.onCreate()
        ensureCastNotificationChannel(this)
        appScope.launch { AppUpdater.clearCachedUpdates(applicationContext) }
        if (BuildConfig.DEBUG) {
            StrictMode.setThreadPolicy(
                StrictMode.ThreadPolicy.Builder()
                    .detectDiskReads()
                    .detectDiskWrites()
                    .detectNetwork()
                    .penaltyLog()
                    .build(),
            )
            StrictMode.setVmPolicy(
                StrictMode.VmPolicy.Builder()
                    .detectActivityLeaks()
                    .detectLeakedClosableObjects()
                    .penaltyLog()
                    .build(),
            )
        }
    }

    companion object {
        const val CHANNEL_CAST = "cast_active_channel"
        val appScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
