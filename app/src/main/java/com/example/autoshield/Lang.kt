package com.example.autoshield

import android.content.Context

// Picks the text for the chosen language: "en", "fr" or "ar"
fun Context.tr(en: String, fr: String, ar: String): String =
    when (getSharedPreferences("app", Context.MODE_PRIVATE).getString("lang", "en")) {
        "fr" -> fr
        "ar" -> ar
        else -> en
    }
