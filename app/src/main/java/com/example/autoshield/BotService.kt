package com.example.autoshield

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.KeyguardManager
import android.content.Intent
import android.graphics.*
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.PowerManager
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.widget.Toast
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import org.opencv.android.OpenCVLoader
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import java.util.concurrent.*
import kotlin.math.abs

class BotService : AccessibilityService() {
    companion object {
        const val GAME = "com.igg.android.lordsmobile"
        var instance: BotService? = null
    }

    private val worker = Executors.newSingleThreadScheduledExecutor()
    private val ocr by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }
    @Volatile private var inGame = false
    @Volatile private var lastApp: String? = null   // from window events
    @Volatile private var busy = false
    private var lastShot: Bitmap? = null
    private var lastShotAt = 0L
    private val templates = HashMap<String, Mat>()
    private var small: Mat? = null            // current screen; made only after OpenCV loads
    private var smallOf: Bitmap? = null
    private var gameLang: String? = null      // "en", "fr" or "ar", learned from the screen
    private val icons = HashMap<String, Mat>()

    private fun log(msg: String) { android.util.Log.d("AutoShield", msg) }

    override fun onServiceConnected() {
        // An alarm rang while the app was closed: do that try now
        android.os.Handler(mainLooper).postDelayed({
            val p = getSharedPreferences("shield", MODE_PRIVATE)
            val due = p.getLong("due", 0)
            p.edit().remove("due").apply()
            if (System.currentTimeMillis() - due < 5 * 60_000) renew()
        }, 2000)
        OpenCVLoader.initLocal()
        instance = this
        deleteSharedPreferences("pin")   // remove the password saved by the old version
        // Reads the shield timer every 1 s, only while the game is in front (never taps)
        worker.scheduleWithFixedDelay({ if (!busy && gameInFront() &&
            getSystemService(PowerManager::class.java).isInteractive) runCatching { readTimer(useIcon = true) }.onFailure { log("timer read failed: $it") } },
            1, 1, TimeUnit.SECONDS)
    }

    override fun onAccessibilityEvent(e: AccessibilityEvent) {
        val p = e.packageName?.toString() ?: return
        // Any app or home screen changes it.
        // Pop-ups over the game (Xiaomi, Google, system) are ignored.
        if (!isPopup(p)) lastApp = p
        if (p == GAME) inGame = true else if (p == packageName) inGame = false
    }

    // System pop-ups and keyboards do not mean that you left the game
    private fun isPopup(p: String) = p != "com.miui.home" && (p == "android" || p == "com.android.systemui" ||
        p.startsWith("com.google.android.gms") || p.startsWith("com.google.android.play.games") ||
        p.startsWith("com.miui.") || p.startsWith("com.xiaomi.") || p.contains("inputmethod"))

    private var wasInGame = false

    private fun gameInFront(): Boolean {
        val now = frontApp() == GAME
        if (now != wasInGame) log(if (now) "game in front: reading the timer" else "left the game ($lastApp): reading stopped")
        if (now && !wasInGame) getSharedPreferences("problems", MODE_PRIVATE).edit().clear().apply()
        wasInGame = now
        return now
    }

    // Asks Android which window is active; falls back to the events (pop-ups are ignored)
    private fun frontApp(): String? {
        val p = runCatching { rootInActiveWindow?.packageName?.toString() }.getOrNull()
        if (p != null && !isPopup(p)) lastApp = p
        return lastApp
    }

    private fun openGame() {
        packageManager.getLaunchIntentForPackage(GAME)?.let {
            runCatching { startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        }
    }

    // Problems of the last time the app opened the game: "R|..." red, "O|..." orange
    private fun problem(color: String, en: String, fr: String, ar: String) {
        val p = getSharedPreferences("problems", MODE_PRIVATE)
        p.edit().putString("list", p.getString("list", "") + "$color|$en|$fr|$ar\n").apply()
    }

    override fun onInterrupt() {}
    override fun onDestroy() { instance = null; worker.shutdownNow() }

    @Volatile private var run = 0   // a new number stops the older try
    private var ringtone: Ringtone? = null

    private fun isOn() = getSharedPreferences("app", MODE_PRIVATE).getBoolean("on", true)

    fun stop() {
        run++
        busy = false
        ringtone?.stop()
    }

    // force = the Test button: it restarts even if a try is still running
    fun renew(force: Boolean = false) {
        log("renew: on=${isOn()} busy=$busy locked=${getSystemService(KeyguardManager::class.java).isKeyguardLocked}")
        if (!isOn()) {
            if (force) Toast.makeText(this, tr("AutoShield is OFF", "AutoShield est désactivé", "AutoShield متوقف"), Toast.LENGTH_SHORT).show()
            return
        }
        if (busy && !force) return
        stop()
        getSharedPreferences("problems", MODE_PRIVATE).edit().clear().apply()
        val mine = run
        busy = true
        worker.execute {
            if (mine != run) return@execute
            busy = true
            // Was the screen off? Then nobody was using the phone
            val wasOff = !getSystemService(PowerManager::class.java).isInteractive
            val lock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP, "autoshield:run")
            lock.acquire(4 * 60_000L)
            var ok = false
            try {
                performGlobalAction(GLOBAL_ACTION_HOME)   // leave the other app
                Thread.sleep(300)
                startActivity(Intent(this, WakeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                if (getSystemService(KeyguardManager::class.java).isKeyguardLocked) {
                    Thread.sleep(1200)   // a swipe lock is dismissed by WakeActivity
                    check(!getSystemService(KeyguardManager::class.java).isKeyguardLocked) { "Turn off the screen lock" }
                }
                ok = runShield(mine, force)
            } catch (e: Exception) {
                android.util.Log.e("AutoShield", "renew failed", e)
                problem("R", "Stopped: ${e.message}", "Arrêt : ${e.message}", "توقف: ${e.message}")
            } finally {
                if (mine == run) {
                    wasInGame = lastApp == GAME   // keeps this try's problems until the next visit
                    busy = false
                    if (!ok) warn()
                    if (wasOff || force) screenOffLater(mine)   // also after a failed try
                }
                if (lock.isHeld) lock.release()
            }
        }
    }

    // Turns the screen off after the time chosen in the app (-1 = never)
    private fun screenOffLater(mine: Int) {
        val minutes = getSharedPreferences("app", MODE_PRIVATE).getInt("off_after", -1)
        if (minutes < 0) return
        val delay = minutes * 60_000L
        // Keeps the screen on, dimmed, until then
        if (delay > 0) getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "autoshield:off")
            .acquire(delay)
        worker.schedule(Runnable {
            if (mine == run && !busy) performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
        }, delay + 500, TimeUnit.MILLISECONDS)
    }

    // Plays the alarm sound without blocking the next try
    private fun warn() {
        val r = RingtoneManager.getRingtone(this, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM))
        ringtone = r
        r.play()
        worker.schedule(Runnable { r.stop() }, 20, TimeUnit.SECONDS)
    }

    private fun screen(): Bitmap? {
        // Android limits the screenshot rate: wait only for the time still left
        val wait = lastShotAt + 340 - System.currentTimeMillis()
        if (wait > 0) Thread.sleep(wait)
        lastShotAt = System.currentTimeMillis()
        val latch = CountDownLatch(1)
        var bmp: Bitmap? = null
        takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
            override fun onSuccess(s: ScreenshotResult) {
                bmp = Bitmap.wrapHardwareBuffer(s.hardwareBuffer, s.colorSpace)?.copy(Bitmap.Config.ARGB_8888, false)
                s.hardwareBuffer.close()
                latch.countDown()
            }
            override fun onFailure(code: Int) {
                log("screenshot failed, code=$code")
                latch.countDown()
            }
        })
        latch.await(5, TimeUnit.SECONDS)
        if (bmp != null) lastShot = bmp
        return bmp
    }

    // Grey and half size makes the search much faster
    private fun shrink(b: Bitmap): Mat {
        val m = Mat()
        Utils.bitmapToMat(b, m)
        Imgproc.cvtColor(m, m, Imgproc.COLOR_RGBA2GRAY)
        Imgproc.resize(m, m, Size(), 0.5, 0.5, Imgproc.INTER_AREA)
        return m
    }

    private fun find(shot: Bitmap, name: String, min: Double = 0.85): Rect? {
        if (smallOf !== shot) { small?.release(); small = shrink(shot); smallOf = shot }
        val t = templates.getOrPut(name) {
            shrink(assets.open(name).use { BitmapFactory.decodeStream(it) })
        }
        val out = Mat()
        Imgproc.matchTemplate(small!!, t, out, Imgproc.TM_CCOEFF_NORMED)
        val m = Core.minMaxLoc(out)
        out.release()
        log("$name score=${"%.2f".format(m.maxVal)} need=$min")
        if (m.maxVal < min) return null
        val x = m.maxLoc.x.toInt() * 2; val y = m.maxLoc.y.toInt() * 2
        return Rect(x, y, x + t.cols() * 2, y + t.rows() * 2)
    }

    // Tries base.png, base_fr.png, base_ar.png: the one that matches tells the game language
    private fun findVariant(shot: Bitmap, base: String): Rect? {
        val files = assets.list("")!!
            .filter { it == "$base.png" || (it.startsWith("${base}_") && it.endsWith(".png")) }
            .sortedByDescending { it == "${base}_$gameLang.png" }
        for (file in files) {
            val box = find(shot, file) ?: continue
            gameLang = if (file == "$base.png") "en" else file.removePrefix("${base}_").removeSuffix(".png")
            log("game language=$gameLang")
            return box
        }
        return null
    }

    private fun tap(x: Float, y: Float, secret: Boolean = false) {
        val path = Path().apply { moveTo(x, y) }
        val sent = dispatchGesture(GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 80)).build(),
            object : GestureResultCallback() {
                override fun onCancelled(g: GestureDescription?) = log("tap cancelled")
            }, null)
        if (!secret) log("tap $x,$y sent=$sent")
    }

    // Looks at the screen before every tap, so a tap lost behind an ad is simply done again
    private fun runShield(mine: Int, force: Boolean): Boolean {
        val closers = assets.list("")!!.filter { it.startsWith("close") }
        log("start, close images=$closers")
        val end = System.currentTimeMillis() + 3 * 60_000
        var confirmed = false   // OK was pressed: never press Use again
        var opened = false      // becomes true once step1 worked
        var last = ""
        var repeats = 0
        var seen = false
        var away = 0
        var swipes = 0          // swipes made while looking for the 4h shield
        var no4h = false        // 4h is in the list but you have none
        var blank = 0           // looks with no shield list after step2
        var sawStep1 = false
        var usedShield = false
        var adSeen = false      // a close button was on screen at the last look

        while (mine == run && System.currentTimeMillis() < end) {
            // Never tap outside the game. If you close it, the try ends.
            // The game often gives no window info, so use the window events
            val front = frontApp()
            if (front != GAME) {
                log("waiting for game, front app=$front")
                if (!seen && away % 12 == 11) openGame()   // not opened yet: try again
                away++
                if (seen && away > 20) {   // you closed it: leave you alone
                    problem("O", "The game was closed, so the try stopped", "Le jeu a été fermé, l’essai est arrêté", "أُغلقت اللعبة فتوقفت المحاولة")
                    return false
                }
                if (away > 120) break
                Thread.sleep(250)
                continue
            }
            seen = true
            away = 0
            if (confirmed && readTimer(useIcon = true)) {
                Alarm.cancel(this, 1)
                // Press close until no close button is left (up to 6 times)
                var closed = false
                for (n in 1..6) {
                    if (mine != run || lastApp != GAME) break
                    val shot = screen() ?: continue
                    val b = closers.firstNotNullOfOrNull { find(shot, it, 0.8) }
                    if (b == null) { closed = n > 1; break }
                    log("closing all, press=$n")
                    tap(b.exactCenterX(), b.exactCenterY())
                    Thread.sleep(600)
                }
                if (!closed) problem("O", "Shield used, but the shield tab may still be open (after2)",
                    "Bouclier utilisé, mais l’onglet est peut-être resté ouvert (after2)",
                    "استُعمل الدرع، لكن قد تبقى النافذة مفتوحة (after2)")
                return true
            }
            val shot = screen() ?: continue
            val x = closers.firstNotNullOfOrNull { find(shot, it, 0.8) }
            adSeen = x != null
            var name = ""
            var target: Rect? = null
            var scroll = 0       // 1 = further down the list, -1 = back up
            var first: Rect? = null

            // Until step2 is seen, search only close, step1 / step1b and step2
            val ok = if (opened) findVariant(shot, "after1") else null
            val step2 = if (ok == null && !confirmed) findVariant(shot, "step2") else null

            if (ok != null) { name = "ok"; target = ok }
            else if (step2 != null) {
                // A shield is already running (you put it yourself): save its time and stop
                if (!force && saveTime(shot, useIcon = false)) return true
                opened = true                       // step1 worked
                name = "step2"; target = step2; swipes = 0; blank = 0
            } else if (!opened) {
                first = findVariant(shot, "step1") ?: findVariant(shot, "step1b")
                if (x != null) { name = "x"; target = x }
                else if (first != null) { name = "step1"; target = first }
            } else if (!confirmed) {
                val list = findShield(shot, no4h)
                if (list.no4h) no4h = true
                if (list.use != null) { name = "use"; target = list.use }
                else if (list.scroll != 0) scroll = list.scroll
                else if (list.isList || swipes in 1..5) scroll = if (no4h || swipes % 6 < 3) 1 else -1
                else if (++blank >= 3) {            // the menu is gone: start again
                    if (x != null) { name = "x"; target = x }
                    opened = false
                    blank = 0
                }
            } else if (x != null) { name = "x"; target = x }

            // Count how many times the same button was pressed
            repeats = if (name == last) repeats + 1 else 0
            last = name
            if (name != "" && repeats >= 2) {       // pressed twice, nothing changed
                // Not working: try the other button
                if (name == "x" && first != null) { name = "step1"; target = first; last = name }
                else if (x != null) {
                    target = x
                    opened = false   // this may close the menu, so open it again
                }
                repeats = 0
            }

            val t = target
            log("step=$name press=${repeats + 1} step1done=$opened confirmed=$confirmed")
            if (t != null && mine == run) {
                tap(t.exactCenterX(), t.exactCenterY())
                if (name == "step1") sawStep1 = true
                if (name == "use") usedShield = true
                if (name == "ok") confirmed = true
                // Give the game time to open the next screen
                Thread.sleep(if (name == "step1" || name == "step2" || name == "use" || name == "ok") 350 else 150)
            } else if (scroll != 0) {
                swipes++
                swipe(shot.width / 2f, shot.height.toFloat(), scroll)
            }
        }
        if (mine != run) return false
        when {
            !seen -> problem("R", "The game did not open", "Le jeu ne s’est pas ouvert", "لم تُفتح اللعبة")
            confirmed -> problem("R", "after1 pressed, but the new shield time was not found",
                "after1 pressé, mais le nouveau temps est introuvable", "تم ضغط after1 لكن لم يظهر وقت الدرع")
            usedShield -> problem("R", "Failed using the shield: after1 / after1_ar not found",
                "Échec du bouclier : after1 / after1_ar introuvable", "فشل استعمال الدرع: لم يُعثر على after1 / after1_ar")
            opened -> problem("R", "No shield icon found (4h, 8h, 12h, 24h, 3d, 7d)",
                "Aucune icône de bouclier (4h, 8h, 12h, 24h, 3j, 7j)", "لم يُعثر على أيقونة درع (4h, 8h, 12h, 24h, 3d, 7d)")
            adSeen -> problem("R", "Could not close the ad (close1)", "Impossible de fermer la pub (close1)", "تعذر إغلاق الإعلان (close1)")
            sawStep1 -> problem("R", "Opening shields failed: step2 / step2_fr / step2_ar not found",
                "Ouverture des boucliers : step2 / step2_fr / step2_ar introuvable", "فشل فتح الدروع: step2 / step2_fr / step2_ar")
            else -> problem("R", "Opening the shield tab failed: step1 / step1b not found (or an unknown ad)",
                "Ouverture de l’onglet : step1 / step1b introuvable (ou pub inconnue)", "فشل فتح تبويب الدرع: step1 / step1b (أو إعلان غير معروف)")
        }
        saveLastShot()
        return false
    }

    // Keeps what the bot saw when it failed
    private fun saveLastShot() {
        val shot = lastShot ?: return
        val file = java.io.File(getExternalFilesDir(null), "failed.png")
        file.outputStream().use { shot.compress(Bitmap.CompressFormat.PNG, 100, it) }
        log("saved ${file.absolutePath}")
    }

    private class Shields(val use: Rect?, val isList: Boolean, val scroll: Int = 0, val no4h: Boolean = false)

    // Finds shields by the "4h" label on their icon, which is the same in every language.
    // A longer shield is used only if longerOk, or if you have no 4h left.
    private fun findShield(shot: Bitmap, longerOk: Boolean): Shields {
        val order = listOf("4h", "8h", "12h", "24h", "3d", "7d", "14d")
        val w = shot.width
        val scale = shot.height / 1080f      // the pictures were cut from a 1080 high screen
        val full = Mat()
        Utils.bitmapToMat(shot, full)
        Imgproc.cvtColor(full, full, Imgproc.COLOR_RGBA2GRAY)

        // Icons are on the left in English and French, on the right in Arabic
        fun iconColumn(x: Float) = x < w * 0.35f || x > w * 0.65f

        val labels = HashMap<String, Pair<Float, Float>>()
        val scores = HashMap<String, Double>()
        val files = assets.list("")!!.toSet()
        // 4h and 24h first. If 4h is there, the other pictures are not needed
        for (name in listOf("4h", "24h") + order.filter { it != "4h" && it != "24h" }) {
            if (!longerOk && name != "4h" && name != "24h" && "4h" in labels) break
            val file = "icon_$name.png"
            if (file !in files) continue
            val t = icons.getOrPut(file) {
                val m = Mat()
                Utils.bitmapToMat(assets.open(file).use { BitmapFactory.decodeStream(it) }, m)
                Imgproc.cvtColor(m, m, Imgproc.COLOR_RGBA2GRAY)
                Imgproc.resize(m, m, Size(), scale.toDouble(), scale.toDouble(), Imgproc.INTER_AREA)
                m
            }
            val out = Mat()
            Imgproc.matchTemplate(full, t, out, Imgproc.TM_CCOEFF_NORMED)
            val m = Core.minMaxLoc(out)
            out.release()
            val x = m.maxLoc.x.toFloat() + t.cols() / 2f
            val y = m.maxLoc.y.toFloat() + t.rows() / 2f
            log("$file score=${"%.2f".format(m.maxVal)}")
            if (m.maxVal >= 0.92 && iconColumn(x)) {
                // "4h" is also part of "24h": on the same icon, keep only the best match
                val same = labels.entries.firstOrNull { abs(it.value.second - y) < 60 * scale }?.key
                if (same == null || m.maxVal > scores.getValue(same) - 0.02) {
                    if (same != null) labels.remove(same)
                    labels[name] = x to y
                    scores[name] = m.maxVal
                }
            }
        }
        full.release()

        // Read the text only for shields that have no picture, and only if 4h was not seen
        if ("4h" !in labels) {
            val lines = Tasks.await(ocr.process(InputImage.fromBitmap(shot, 0)))
                .textBlocks.flatMap { it.lines }
            if (lines.any { it.text.contains("Bouclier") }) gameLang = "fr"
            else if (lines.any { it.text.contains("Shield") }) gameLang = "en"
            for (e in lines.flatMap { it.elements }) {
                val name = e.text.trim().lowercase()
                val box = e.boundingBox ?: continue
                if (name in order && name !in labels && iconColumn(box.exactCenterX()))
                    labels[name] = box.exactCenterX() to box.exactCenterY()
            }
        }
        if (labels.values.any { it.first > w / 2 }) gameLang = "ar"
        if (labels.isNotEmpty()) log("shields seen=${labels.keys} language=$gameLang")

        val list = labels.isNotEmpty()
        var none4h = false
        for (name in order) {
            val spot = labels[name]
            if (spot == null) {
                if (name == "4h" && !longerOk) return Shields(null, list)   // keep looking for 4h
                continue
            }
            val (x, y) = spot
            // "Use" sits on the same row, at the other side of the list
            val bx = if (x < w / 2) x + 1204 * scale else x - 1204 * scale
            val by = y - 69 * scale
            val move = if (by > shot.height * 0.92f) 1 else if (by < shot.height * 0.29f) -1 else 0
            if (move != 0) {
                if (name == "4h") return Shields(null, true, move)   // bring 4h fully into view
                continue
            }
            // You have none: this button buys with gems, so never press it
            if (costsGems(shot, bx.toInt(), by.toInt(), scale)) {
                log("$name costs gems, skipped")
                // No 4h left: search again with all the pictures
                if (name == "4h" && !longerOk) return findShield(shot, true)
                if (name == "4h") none4h = true
                continue
            }
            log("using $name")
            return Shields(Rect(bx.toInt() - 1, by.toInt() - 1, bx.toInt() + 1, by.toInt() + 1), true, no4h = none4h)
        }
        return Shields(null, list, no4h = none4h)
    }

    // A purple gem on the button means "buy and use"
    private fun costsGems(shot: Bitmap, bx: Int, by: Int, scale: Float): Boolean {
        val hsv = FloatArray(3)
        var purple = 0
        var total = 0
        for (x in (bx - (160 * scale).toInt()) until (bx + (160 * scale).toInt()) step 3)
            for (y in (by - (65 * scale).toInt()) until (by + (65 * scale).toInt()) step 3) {
                if (x !in 0 until shot.width || y !in 0 until shot.height) continue
                Color.colorToHSV(shot.getPixel(x, y), hsv)
                total++
                if (hsv[0] in 250f..310f && hsv[1] > 0.4f && hsv[2] > 0.4f) purple++
            }
        return purple > total * 0.005
    }

    private fun swipe(x: Float, h: Float, direction: Int) {
        val from = if (direction > 0) 0.75f else 0.45f
        val to = if (direction > 0) 0.45f else 0.75f
        val path = Path().apply { moveTo(x, h * from); lineTo(x, h * to) }
        dispatchGesture(GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 500)).build(), null, null)
        Thread.sleep(600)
    }

    // Reads the countdown shown under "Shield (...)" on the Turf Boosts screen
    private fun readTimer(useIcon: Boolean = false): Boolean {
        val s = screen() ?: return false
        return saveTime(s, useIcon)
    }

    // Saves the time only if it is next to the shield. No shield time = nothing changes
    private fun saveTime(s: Bitmap, useIcon: Boolean): Boolean {
        val lines = Tasks.await(ocr.process(InputImage.fromBitmap(s, 0))).textBlocks.flatMap { it.lines }
        val title = lines.firstOrNull { Regex("""(Shield|Bouclier)\s*\(""", RegexOption.IGNORE_CASE).containsMatchIn(it.text) }
            ?.boundingBox
        val icon = if (useIcon) find(s, "timer.png") else null
        val time = Regex("""(?:(\d+)\s*[dj]\s*)?(\d{1,2}):(\d{2}):(\d{2})""")
        log("timer read: title=${title != null} icon=${icon != null} times=" +
            lines.filter { time.containsMatchIn(it.text) }.map { "${it.text} y=${it.boundingBox?.centerY()}" } +
            " titleBottom=${title?.bottom} iconY=${icon?.centerY()}")
        var m = lines.firstNotNullOfOrNull { line ->
            val box = line.boundingBox
            val near = box != null && (
                (title != null && box.centerY() > title.bottom &&
                    box.centerY() < title.bottom + title.height() * 3) ||
                (icon != null && abs(box.centerY() - icon.centerY()) < icon.height() * 1.5))
            if (near) time.find(line.text) else null
        }
        // Digits missed on the full screen: read only the shield row again
        if (m == null && icon != null) {
            val top = icon.top.coerceIn(0, s.height - 1)
            val row = Bitmap.createBitmap(s, 0, top, s.width, minOf(icon.height() * 3 / 2, s.height - top))
            val texts = Tasks.await(ocr.process(InputImage.fromBitmap(row, 0))).textBlocks
                .flatMap { it.lines }.map { it.text }
            log("timer row read: $texts")
            m = texts.firstNotNullOfOrNull { time.find(it) }
        }
        if (m == null) return false
        val (d, h, min, sec) = m.destructured
        val left = ((d.toLongOrNull() ?: 0) * 86400 + h.toLong() * 3600 + min.toLong() * 60 + sec.toLong()) * 1000
        if (left <= 10_000 || (busy && left <= 5 * 60_000)) return false
        // Same time as already saved: no need to save it again
        if (abs(Alarm.shieldEnd(this) - System.currentTimeMillis() - left) < 30_000) { log("timer: same as saved"); return true }
        log("timer saved: ${left / 1000} s")
        Alarm.setShield(this, left)
        mainExecutor.execute { Toast.makeText(this, tr("Shield time saved", "Temps du bouclier enregistré", "تم حفظ وقت الدرع"), Toast.LENGTH_SHORT).show() }
        return true
    }
}
