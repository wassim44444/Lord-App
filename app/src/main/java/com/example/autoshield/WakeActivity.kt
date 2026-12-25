package com.example.autoshield

import android.app.Activity
import android.app.KeyguardManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper

class WakeActivity : Activity() {
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        val guard = getSystemService(KeyguardManager::class.java)
        if (!guard.isKeyguardLocked) openGame()
        else guard.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
            override fun onDismissSucceeded() = openGame()
            override fun onDismissCancelled() = finish()
            override fun onDismissError() = finish()
        })
    }

    private fun openGame() {
        Handler(Looper.getMainLooper()).postDelayed({
            packageManager.getLaunchIntentForPackage(BotService.GAME)?.let { startActivity(it) }
            finish()
        }, 100)
    }
}
