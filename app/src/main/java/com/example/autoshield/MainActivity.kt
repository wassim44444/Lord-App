package com.example.autoshield

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.animation.AlphaAnimation
import android.view.animation.Animation
import android.widget.*

class MainActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var time: TextView
    private lateinit var status: TextView
    private lateinit var guide: LinearLayout   // shown until accessibility is on

    private fun serviceAllowed() = Settings.Secure.getString(contentResolver,
        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)?.contains("$packageName/") == true

    private lateinit var turnOn: () -> Unit

    // Big ON/OFF button that glows and pulses while ON
    private fun powerButton(): Button {
        val prefs = getSharedPreferences("app", MODE_PRIVATE)
        val b = button("", "#DC2626") {}
        fun paint() {
            val on = prefs.getBoolean("on", true)
            b.text = if (on) "● " + tr("ON", "ACTIVÉ", "تشغيل") else "○ " + tr("OFF", "DÉSACTIVÉ", "إيقاف")
            b.textSize = 24f
            b.background = round(if (on) "#16A34A" else "#DC2626").apply {
                if (on) setStroke(14, Color.parseColor("#6686EFAC"))
            }
            b.setShadowLayer(if (on) 30f else 0f, 0f, 0f, Color.WHITE)
            b.clearAnimation()
            if (on) b.startAnimation(AlphaAnimation(1f, 0.6f).apply {
                duration = 800; repeatMode = Animation.REVERSE; repeatCount = Animation.INFINITE
            })
        }
        fun setOn(on: Boolean) {
            prefs.edit().putBoolean("on", on).apply()
            if (!on) BotService.instance?.stop()   // the timer keeps counting, the game stays closed
            paint()
        }
        turnOn = { setOn(true) }
        b.setOnClickListener {
            if (!prefs.getBoolean("on", true)) setOn(true)
            else android.app.AlertDialog.Builder(this)
                .setMessage(tr(
                    "Turn AutoShield off? The timer keeps counting, but the game will not open and no shield will be used.",
                    "Désactiver AutoShield ? Le minuteur continue, mais le jeu ne s’ouvrira pas et aucun bouclier ne sera utilisé.",
                    "هل تريد إيقاف AutoShield؟ يستمر المؤقت، لكن اللعبة لن تُفتح ولن يُستعمل أي درع."))
                .setPositiveButton(tr("OK", "OK", "موافق")) { _, _ -> setOn(false) }
                .setNegativeButton(tr("Cancel", "Annuler", "إلغاء"), null)
                .show()
        }
        paint()
        return b
    }
    // Side card with a Language button; the 3 choices open under it
    private fun showMenu() {
        val dialog = android.app.Dialog(this)
        val prefs = getSharedPreferences("app", MODE_PRIVATE)
        val now = prefs.getString("lang", "en")
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 48, 48, 56)
            background = round("#14203A").apply { setStroke(3, Color.parseColor("#33486E")) }
            layoutDirection = this@MainActivity.window.decorView.layoutDirection
        }
        panel.addView(label("🛡️ AutoShield", 22f, Color.WHITE))
        val choices = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        add(panel, button("🌐  " + tr("Language", "Langue", "اللغة") + "  ▾", "#2563EB") {
            choices.visibility = if (choices.visibility == View.GONE) View.VISIBLE else View.GONE
        })
        for ((code, name) in listOf("en" to "EN   English", "fr" to "FR   Français", "ar" to "ع   العربية"))
            add(choices, button(if (code == now) "$name   ✓" else name, if (code == now) "#16A34A" else "#24344F") {
                prefs.edit().putString("lang", code).apply()
                dialog.dismiss()
                recreate()
            })
        panel.addView(choices)
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        dialog.setContentView(panel)
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setGravity(Gravity.TOP or Gravity.START)
        }
        dialog.show()
        dialog.window?.setLayout((resources.displayMetrics.widthPixels * 0.8).toInt(), -2)
    }

    private lateinit var problems: LinearLayout
    private lateinit var problemsTab: Button
    private var shown: String? = null

    private fun showProblems() {
        val list = getSharedPreferences("problems", MODE_PRIVATE).getString("list", "")!!
        if (list == shown) return
        shown = list
        val lines = list.lines().filter { it.isNotBlank() }
        problemsTab.text = tr("Problems", "Problèmes", "المشاكل") + if (lines.isEmpty()) "" else " (${lines.size})"
        problems.removeAllViews()
        if (lines.isEmpty()) add(problems, note(tr("No problem the last time the game was opened.",
            "Aucun problème à la dernière ouverture du jeu.", "لا توجد مشاكل في آخر فتح للعبة.")))
        for (line in lines) {
            val p = line.split("|")
            if (p.size < 4) continue
            add(problems, note(tr(p[1], p[2], p[3])).apply {
                background = round(if (p[0] == "O") "#C2610C" else "#B91C1C")
            })
        }
    }

    private fun openAppInfo() = startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        android.net.Uri.parse("package:$packageName")))

    // Xiaomi has its own battery page; other phones get App info
    private fun openBattery() {
        try {
            startActivity(Intent()
                .setClassName("com.miui.powerkeeper", "com.miui.powerkeeper.ui.HiddenAppsConfigActivity")
                .putExtra("package_name", packageName)
                .putExtra("package_label", "AutoShield"))
        } catch (e: Exception) {
            openAppInfo()
        }
    }

    private lateinit var battery: LinearLayout

    // System pop-up: the user only has to press Allow
    private fun askBattery() {
        try {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                android.net.Uri.parse("package:$packageName")))
        } catch (e: Exception) {
            openBattery()
        }
    }

    private fun checkBattery(accessibilityOn: Boolean) {
        val prefs = getSharedPreferences("app", MODE_PRIVATE)
        val free = getSystemService(android.os.PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
        val done = free || prefs.getBoolean("battery_done", false)
        battery.visibility = if (done) View.GONE else View.VISIBLE
        if (accessibilityOn && !done && !prefs.getBoolean("battery_asked", false)) {
            prefs.edit().putBoolean("battery_asked", true).apply()
            askBattery()
        }
    }

    private val locked = mutableListOf<Button>()

    private val tick = object : Runnable {
        override fun run() {
            val s = (Alarm.shieldEnd(this@MainActivity) - System.currentTimeMillis()) / 1000
            time.text = if (s <= 0) "--:--:--" else
                (if (s >= 86400) "${s / 86400}${tr("d", "j", "ي")} " else "") +
                "%02d:%02d:%02d".format(s % 86400 / 3600, s % 3600 / 60, s % 60)
            val on = serviceAllowed()
            guide.visibility = if (on) View.GONE else View.VISIBLE
            status.text = when {
                !on -> tr("Accessibility is off", "L’accessibilité est désactivée", "إمكانية الوصول متوقفة")
                BotService.instance == null -> tr("Phone stopped the service: turn it off and on",
                    "Le téléphone a arrêté le service : désactivez-le puis réactivez-le",
                    "أوقف الهاتف الخدمة: أطفئها ثم شغّلها")
                else -> tr("Service running", "Service en marche", "الخدمة تعمل")
            }
            locked.forEach { it.isEnabled = on; it.alpha = if (on) 1f else 0.4f }
            showProblems()
            checkBattery(on)
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        Updater.check(this)
        getSystemService(android.app.ActivityManager::class.java).appTasks
            .forEach { it.setExcludeFromRecents(true) }
        window.decorView.layoutDirection =
            if (tr("en", "fr", "ar") == "ar") View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val top = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        val menu = button("☰", "#1E2A44") {}
        menu.setOnClickListener { showMenu() }
        top.addView(menu, LinearLayout.LayoutParams(150, -2))
        top.addView(label("🛡️ AutoShield", 30f, Color.WHITE), LinearLayout.LayoutParams(0, -2, 1f))
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(56, 80, 56, 56) }
        root.addView(top)
        problems = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        shown = null
        val tabs = LinearLayout(this)
        val homeTab = button(tr("Home", "Accueil", "الرئيسية"), "#2563EB") {}
        problemsTab = button("", "#1E2A44") {}
        fun select(showList: Boolean) {
            box.visibility = if (showList) View.GONE else View.VISIBLE
            problems.visibility = if (showList) View.VISIBLE else View.GONE
            homeTab.background = round(if (showList) "#1E2A44" else "#2563EB")
            problemsTab.background = round(if (showList) "#2563EB" else "#1E2A44")
        }
        homeTab.setOnClickListener { select(false) }
        problemsTab.setOnClickListener { select(true) }
        tabs.addView(homeTab, LinearLayout.LayoutParams(0, -2, 1f))
        tabs.addView(problemsTab, LinearLayout.LayoutParams(0, -2, 1f))
        add(root, tabs)
        add(box, powerButton())
        status = label("", 13f, Color.parseColor("#9FB3D9"))
        add(box, status)

        guide = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        add(guide, note(tr(
            "Turn on accessibility:\n1. Press the button under this note.\n2. Open “Downloaded apps” or “Installed apps”.\n3. Choose AutoShield and turn it on.\n4. Press Allow or OK, then come back here.\n\nIf Android says “Restricted setting”: open App info (second button), press ⋮, choose “Allow restricted settings”, then try again.",
            "Activer l’accessibilité :\n1. Appuyez sur le bouton sous cette note.\n2. Ouvrez « Applications téléchargées » ou « Applications installées ».\n3. Choisissez AutoShield et activez-le.\n4. Appuyez sur Autoriser ou OK, puis revenez ici.\n\nSi Android affiche « Paramètre restreint » : ouvrez les infos de l’application (deuxième bouton), appuyez sur ⋮, choisissez « Autoriser les paramètres restreints », puis réessayez.",
            "تفعيل إمكانية الوصول:\n1. اضغط على الزر أسفل هذه الملاحظة.\n2. افتح «التطبيقات التي تم تنزيلها» أو «التطبيقات المثبتة».\n3. اختر AutoShield وشغّله.\n4. اضغط «سماح» أو «موافق» ثم عد إلى هنا.\n\nإذا ظهرت رسالة «إعداد مقيّد»: افتح معلومات التطبيق (الزر الثاني)، اضغط ⋮ ثم اختر «السماح بالإعدادات المقيّدة» وحاول من جديد.")))
        add(guide, button(tr("Open accessibility settings", "Ouvrir les réglages d’accessibilité", "فتح إعدادات إمكانية الوصول"), "#2563EB") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        })
        add(guide, button(tr("Open app info", "Ouvrir les infos de l’application", "فتح معلومات التطبيق"), "#334155") {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                android.net.Uri.parse("package:$packageName")))
        })
        add(box, guide)

        battery = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        add(battery, note(tr(
            "So the phone does not stop AutoShield:\n1. Press “Battery settings” and choose “No restrictions”.\n2. Press “App info” and turn on “Autostart”.\n3. AutoShield is hidden from recent apps. Do not use “Force stop”.",
            "Pour que le téléphone n’arrête pas AutoShield :\n1. Appuyez sur « Réglages batterie » et choisissez « Aucune restriction ».\n2. Appuyez sur « Infos de l’application » et activez « Démarrage automatique ».\n3. AutoShield n’apparaît pas dans les applications récentes. N’utilisez pas « Forcer l’arrêt ».",
            "حتى لا يوقف الهاتف AutoShield:\n1. اضغط «إعدادات البطارية» واختر «بلا قيود».\n2. اضغط «معلومات التطبيق» وفعّل «التشغيل التلقائي».\n3. لا يظهر AutoShield في التطبيقات الأخيرة. لا تستعمل «إيقاف إجباري».")))
        add(battery, button(tr("Battery settings", "Réglages batterie", "إعدادات البطارية"), "#2563EB") { openBattery() })
        add(battery, button(tr("App info", "Infos de l’application", "معلومات التطبيق"), "#334155") { openAppInfo() })
        add(battery, button(tr("Allow (no restriction)", "Autoriser (sans restriction)", "سماح (بلا قيود)"), "#16A34A") { askBattery() })
        add(battery, button(tr("I have done this", "C’est fait", "قمت بذلك"), "#334155") {
            getSharedPreferences("app", MODE_PRIVATE).edit().putBoolean("battery_done", true).apply()
            battery.visibility = View.GONE
        })
        add(box, battery)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 48, 32, 48)
            background = round("#1E2A44")
        }
        card.addView(label(tr("Shield time left", "Temps de bouclier restant", "الوقت المتبقي للدرع"), 15f, Color.parseColor("#9FB3D9")))
        time = label("--:--:--", 44f, Color.parseColor("#4ADE80"))
        card.addView(time)
        add(box, card)

        val row = LinearLayout(this)
        val hours = number(tr("Hours", "Heures", "ساعات"))
        val minutes = number(tr("Minutes", "Minutes", "دقائق"))
        row.addView(hours, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(minutes, LinearLayout.LayoutParams(0, -2, 1f))
        add(box, row)

        add(box, button(tr("Set shield time", "Régler le temps", "ضبط وقت الدرع"), "#2563EB") {
            val left = (hours.text.toString().toLongOrNull() ?: 0) * 60 +
                    (minutes.text.toString().toLongOrNull() ?: 0)
            if (left > 5) { turnOn(); Alarm.setShield(this, left * 60_000) }
            else Toast.makeText(this, tr("Enter more than 5 minutes", "Entrez plus de 5 minutes", "أدخل أكثر من 5 دقائق"), Toast.LENGTH_SHORT).show()
        }.also { locked.add(it) })
        val prefs = getSharedPreferences("app", MODE_PRIVATE)
        add(box, label(tr("Turn screen off after renewing (minutes, empty = never)",
            "Éteindre l’écran après le renouvellement (minutes, vide = jamais)",
            "إطفاء الشاشة بعد التجديد (بالدقائق، فارغ = أبدًا)"), 14f, Color.parseColor("#9FB3D9")))
        val off = number(tr("Minutes", "Minutes", "دقائق"))
        prefs.getInt("off_after", -1).let { if (it >= 0) off.setText(it.toString()) }
        add(box, off)
        add(box, button(tr("Save", "Enregistrer", "حفظ"), "#2563EB") {
            val minutes = off.text.toString().toIntOrNull()?.coerceIn(0, 60) ?: -1
            prefs.edit().putInt("off_after", minutes).apply()
            if (minutes >= 0) off.setText(minutes.toString())
            Toast.makeText(this, tr("Saved", "Enregistré", "تم الحفظ"), Toast.LENGTH_SHORT).show()
        })
        add(box, button(tr("Test now (uses a shield)", "Tester (utilise un bouclier)", "تجربة الآن (تستعمل درعًا)"), "#B45309") {
            turnOn()
            BotService.instance?.renew(true)
                ?: Toast.makeText(this, tr("Turn accessibility off and on again", "Désactivez puis réactivez l’accessibilité", "أطفئ إمكانية الوصول ثم شغّلها"), Toast.LENGTH_LONG).show()
        }.also { locked.add(it) })

        add(box, label(tr(
            "Important:\n1. The game can be in English, French or Arabic.\n2. Turn off the phone’s screen lock so the app can open the game while you are away.",
            "Important :\n1. Le jeu peut être en anglais, en français ou en arabe.\n2. Désactivez le verrouillage de l’écran pour que l’application puisse ouvrir le jeu en votre absence.",
            "مهم:\n1. يمكن أن تكون اللعبة بالإنجليزية أو الفرنسية أو العربية.\n2. أوقف قفل شاشة الهاتف حتى يستطيع التطبيق فتح اللعبة أثناء غيابك."
        ), 14f, Color.parseColor("#FBBF24")))

        add(box, note(tr(
            "How to use:\n1. Keep the big button ON.\n2. Enter the time left on your shield and press “Set shield time”.\n3. Leave the phone charged and connected to the internet.\n4. About 5 minutes before the end, the app opens the game and uses a shield.\n5. If you hear the alarm, check the game yourself.\n\nXiaomi phones: allow Autostart, set battery saver to “No restrictions”, and allow opening windows in the background.",
            "Mode d’emploi :\n1. Laissez le grand bouton sur ACTIVÉ.\n2. Entrez le temps restant de votre bouclier et appuyez sur « Régler le temps ».\n3. Gardez le téléphone chargé et connecté à Internet.\n4. Environ 5 minutes avant la fin, l’application ouvre le jeu et utilise un bouclier.\n5. Si vous entendez l’alarme, vérifiez le jeu vous-même.\n\nTéléphones Xiaomi : autorisez le démarrage automatique, mettez l’économiseur de batterie sur « Aucune restriction » et autorisez l’ouverture de fenêtres en arrière-plan.",
            "طريقة الاستعمال:\n1. اترك الزر الكبير على «تشغيل».\n2. أدخل الوقت المتبقي للدرع واضغط «ضبط وقت الدرع».\n3. أبقِ الهاتف مشحونًا ومتصلًا بالإنترنت.\n4. قبل النهاية بحوالي 5 دقائق يفتح التطبيق اللعبة ويستعمل درعًا.\n5. إذا سمعت المنبّه، تحقق من اللعبة بنفسك.\n\nهواتف شاومي: اسمح بالتشغيل التلقائي، واجعل موفّر البطارية «بلا قيود»، واسمح بفتح النوافذ في الخلفية.")))

        val home = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0F172A"))
            isFillViewport = true
            root.addView(box)
            root.addView(problems)
            addView(root)
        }
        setContentView(home)
    }

    override fun onResume() { super.onResume(); tick.run() }
    override fun onPause() { super.onPause(); handler.removeCallbacks(tick) }

    private fun round(color: String) = GradientDrawable().apply {
        setColor(Color.parseColor(color)); cornerRadius = 36f
    }

    private fun label(t: String, size: Float, color: Int) = TextView(this).apply {
        text = t; textSize = size; setTextColor(color); gravity = Gravity.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }

    private fun note(t: String) = TextView(this).apply {
        text = t; textSize = 15f; setTextColor(Color.WHITE)
        setPadding(32, 32, 32, 32); background = round("#1E2A44")
    }

    private fun number(h: String) = EditText(this).apply {
        hint = h; inputType = InputType.TYPE_CLASS_NUMBER; gravity = Gravity.CENTER
        setTextColor(Color.WHITE); setHintTextColor(Color.GRAY)
    }

    private fun button(t: String, color: String, action: () -> Unit) = Button(this).apply {
        text = t; isAllCaps = false; textSize = 16f
        setTextColor(Color.WHITE); background = round(color)
        setOnClickListener { action() }
    }

    private fun add(box: LinearLayout, v: View) =
        box.addView(v, LinearLayout.LayoutParams(-1, -2).apply { topMargin = 36 })
}
