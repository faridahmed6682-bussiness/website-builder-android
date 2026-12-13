package com.farid.websitebuilder.core

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import com.farid.websitebuilder.R

/**
 * Application entry point. Creates the notification channels used by the
 * background agent work, job-finished alerts and the live voice call.
 *
 * Channel ids are stable public constants: the foreground services in
 * `bg/` must post their notifications on exactly these channels.
 */
class App : Application() {

    override fun onCreate() {
        super.onCreate()
        instance = this
        createNotificationChannels()
    }

    private fun createNotificationChannels() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        // Ongoing agent work: quiet, persistent progress while a turn runs.
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_AGENT_WORK,
                getString(R.string.channel_agent_work_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = getString(R.string.channel_agent_work_desc)
                setShowBadge(false)
            },
        )

        // Finished / failed jobs: the user may be away from the app.
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_AGENT_DONE,
                getString(R.string.channel_agent_done_name),
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = getString(R.string.channel_agent_done_desc)
            },
        )

        // Live voice call: ongoing-call notification for the microphone
        // foreground service. Default importance (no heads-up) so it does
        // not interrupt the call itself.
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_LIVE_CALL,
                getString(R.string.channel_live_call_name),
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = getString(R.string.channel_live_call_desc)
                setShowBadge(false)
            },
        )
    }

    companion object {
        /** Ongoing agent-turn progress (foreground service). */
        const val CHANNEL_AGENT_WORK = "agent_work"

        /** Agent job finished / failed alerts. */
        const val CHANNEL_AGENT_DONE = "agent_done"

        /** Ongoing live voice call (microphone foreground service). */
        const val CHANNEL_LIVE_CALL = "live_call"

        @Volatile
        lateinit var instance: App
            private set
    }
}
