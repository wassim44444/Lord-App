package com.example.autoshield

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.*

object Alarm {
    private fun prefs(c: Context) = c.getSharedPreferences("shield", Context.MODE_PRIVATE)
    fun savedTime(c: Context) = prefs(c).getLong("at", 0)

    fun shieldEnd(c: Context) = prefs(c).getLong("end", 0)

    // Renews 5 minutes before the end, with a backup 10 seconds before
    fun setShield(c: Context, leftMs: Long) {
        val end = System.currentTimeMillis() + leftMs
        prefs(c).edit().putLong("end", end).apply()
        cancel(c, 0)
        if (leftMs > 5 * 60_000) set(c, end - 5 * 60_000)
        schedule(c, 1, end - 10_000)
    }

    fun set(c: Context, at: Long) {
        prefs(c).edit().putLong("at", at).apply()
        schedule(c, 0, at)
    }

    private fun intent(c: Context, id: Int) = PendingIntent.getBroadcast(c, id,
        Intent(c, AlarmReceiver::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    // setAlarmClock fires on time even in deep sleep
    private fun schedule(c: Context, id: Int, at: Long) {
        val pi = intent(c, id)
        c.getSystemService(AlarmManager::class.java).setAlarmClock(AlarmManager.AlarmClockInfo(at, pi), pi)
    }

    fun cancel(c: Context, id: Int) =
        c.getSystemService(AlarmManager::class.java).cancel(intent(c, id))
}

class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        android.util.Log.d("AutoShield", "alarm fired, action=${i.action} service=${BotService.instance != null}")
        if (i.action == Intent.ACTION_BOOT_COMPLETED || i.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            val left = Alarm.shieldEnd(c) - System.currentTimeMillis()
            if (left > 10_000) Alarm.setShield(c, left)
        } else {
            val due = c.getSharedPreferences("shield", Context.MODE_PRIVATE)
            due.edit().putLong("due", System.currentTimeMillis()).apply()
            BotService.instance?.let { due.edit().remove("due").apply(); it.renew() }
        }
    }
}
