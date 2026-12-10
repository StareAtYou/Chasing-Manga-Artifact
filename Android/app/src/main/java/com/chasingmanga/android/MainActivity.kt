package com.chasingmanga.android

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.ViewModelProvider
import com.chasingmanga.android.ui.MangaApp

class MainActivity : ComponentActivity() {
    override fun onStart() {
        super.onStart()
        UpdateCheckService.schedule(applicationContext)
        val preferences = getSharedPreferences("update-schedule", MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (now - preferences.getLong("lastActiveCheck", 0L) >= 30 * 60 * 1000L) {
            preferences.edit().putLong("lastActiveCheck", now).apply()
            ViewModelProvider(this)[MangaViewModel::class.java].checkUpdates()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val model = ViewModelProvider(this)[MangaViewModel::class.java]
        setContent { MangaApp(model) }
    }
}
