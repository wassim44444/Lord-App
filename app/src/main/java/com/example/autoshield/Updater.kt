package com.example.autoshield

import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.Settings
import android.widget.Toast
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

// Looks at the latest GitHub release and offers to install it
object Updater {
    private const val API = "https://api.github.com/repos/wassim44444/Lord-App/releases/latest"
    private var checked = false

    fun check(a: Activity) {
        if (checked) return
        thread {
            runCatching {
                val con = URL(API).openConnection() as HttpURLConnection
                con.connectTimeout = 10_000
                con.readTimeout = 10_000
                val json = JSONObject(con.inputStream.bufferedReader().use { it.readText() })
                val latest = json.getString("tag_name").removePrefix("v")
                val current = a.packageManager.getPackageInfo(a.packageName, 0).versionName ?: "0"
                val assets = json.getJSONArray("assets")
                val apk = (0 until assets.length()).map { assets.getJSONObject(it) }
                    .firstOrNull { it.getString("name").endsWith(".apk") }
                    ?.getString("browser_download_url")
                if (apk != null && newer(latest, current)) a.runOnUiThread { ask(a, latest, apk) }
                else checked = true
            }.onFailure { android.util.Log.d("AutoShield", "update check failed: $it") }
        }
    }

    // "1.10" is newer than "1.9"
    private fun newer(new: String, old: String): Boolean {
        val n = new.split(".").map { it.toIntOrNull() ?: 0 }
        val o = old.split(".").map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(n.size, o.size)) {
            val d = n.getOrElse(i) { 0 } - o.getOrElse(i) { 0 }
            if (d != 0) return d > 0
        }
        return false
    }

    private fun ask(a: Activity, version: String, url: String) {
        if (a.isFinishing || a.isDestroyed) return
        AlertDialog.Builder(a)
            .setMessage(a.tr("A new version ($version) is available.",
                "Une nouvelle version ($version) est disponible.", "يتوفر إصدار جديد ($version)."))
            .setPositiveButton(a.tr("Update", "Mettre à jour", "تحديث")) { _, _ -> download(a, version, url) }
            .setNegativeButton(a.tr("Later", "Plus tard", "لاحقًا")) { _, _ -> checked = true }
            .show()
    }

    private fun download(a: Activity, version: String, url: String) {
        // Android asks once to let this app install updates
        if (!a.packageManager.canRequestPackageInstalls()) {
            Toast.makeText(a, a.tr("Allow installs, then come back and open the app again",
                "Autorisez l’installation, puis rouvrez l’application",
                "اسمح بالتثبيت ثم أعد فتح التطبيق"), Toast.LENGTH_LONG).show()
            a.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${a.packageName}")))
            a.finish()
            return
        }
        checked = true
        val dm = a.getSystemService(DownloadManager::class.java)
        val id = dm.enqueue(DownloadManager.Request(Uri.parse(url))
            .setTitle("AutoShield $version")
            .setDestinationInExternalFilesDir(a, Environment.DIRECTORY_DOWNLOADS, "update-$version-${System.currentTimeMillis()}.apk")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE))
        Toast.makeText(a, a.tr("Downloading…", "Téléchargement…", "جارٍ التنزيل…"), Toast.LENGTH_LONG).show()
        thread {
            while (true) {
                Thread.sleep(1000)
                val status = dm.query(DownloadManager.Query().setFilterById(id)).use {
                    if (it.moveToFirst()) it.getInt(it.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                    else DownloadManager.STATUS_FAILED
                }
                if (status == DownloadManager.STATUS_SUCCESSFUL) {
                    a.runOnUiThread {
                        a.startActivity(Intent(Intent.ACTION_VIEW)
                            .setDataAndType(dm.getUriForDownloadedFile(id), "application/vnd.android.package-archive")
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                    break
                }
                if (status == DownloadManager.STATUS_FAILED) {
                    checked = false
                    a.runOnUiThread { Toast.makeText(a, a.tr("Download failed", "Échec du téléchargement", "فشل التنزيل"), Toast.LENGTH_LONG).show() }
                    break
                }
            }
        }
    }
}
