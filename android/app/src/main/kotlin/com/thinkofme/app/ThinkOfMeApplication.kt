package com.thinkofme.app

import android.app.Application
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.request.crossfade
import com.thinkofme.app.push.createNotificationChannels
import dagger.hilt.android.HiltAndroidApp

@HiltAndroidApp
class ThinkOfMeApplication : Application(), SingletonImageLoader.Factory {
    override fun onCreate() {
        super.onCreate()
        createNotificationChannels(this)
        // App Check: proves requests come from this app (debug builds use a debug token).
        if (com.google.firebase.FirebaseApp.getApps(this).isNotEmpty()) installAppCheck()
    }

    /** Photos fade in as they arrive instead of popping in (images already in memory show at once). */
    override fun newImageLoader(context: PlatformContext): ImageLoader =
        ImageLoader.Builder(context).crossfade(true).build()
}
