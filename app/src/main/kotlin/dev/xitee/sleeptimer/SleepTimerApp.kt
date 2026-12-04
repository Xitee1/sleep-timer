package dev.xitee.sleeptimer

import android.app.Application
import dagger.hilt.android.HiltAndroidApp
import dev.xitee.sleeptimer.core.service.shizuku.PlayerFadeRecovery
import dev.xitee.sleeptimer.widget.TimerWidgetUpdater
import javax.inject.Inject

@HiltAndroidApp
class SleepTimerApp : Application() {

    @Inject lateinit var timerWidgetUpdater: TimerWidgetUpdater
    @Inject lateinit var playerFadeRecovery: PlayerFadeRecovery

    override fun onCreate() {
        super.onCreate()
        // Whoever wakes the process (activity, timer service, widget tap) also
        // brings the home-screen widgets in sync from here on.
        timerWidgetUpdater.start()
        // A Shizuku fade-out interrupted by process death leaves other apps' players
        // silent; remove it as soon as the process is back.
        playerFadeRecovery.start()
    }
}
