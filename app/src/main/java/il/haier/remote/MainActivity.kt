package il.haier.remote

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.text.InputFilter
import android.text.InputType
import android.view.GestureDetector
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var prefs: android.content.SharedPreferences
    private var vib: Vibrator? = null

    private var client: RemoteClient? = null
    private lateinit var ipEdit: EditText
    private lateinit var macEdit: EditText
    private lateinit var statusView: TextView
    private lateinit var keepAliveBtn: Button
    private lateinit var dpadBox: LinearLayout
    private lateinit var padView: View
    private lateinit var padToggleBtn: Button
    private var padMode = false
    private var pairingActive = false
    private var offUntil = 0L
    private val retryRunnable = Runnable {
        if (client?.ready != true && !pairingActive && currentIp().isNotEmpty() && System.currentTimeMillis() > offUntil) connect()
    }

    private fun scheduleRetry() {
        handler.removeCallbacks(retryRunnable)
        handler.postDelayed(retryRunnable, 10_000)
    }

    private var keepAliveOn = false

    private val cBg = 0xFF3B322E.toInt()
    private val cBtn = 0xFF1E1B19.toInt()
    private val cBrown = 0xFF7A4B3A.toInt()
    private val cRed = 0xFFC62828.toInt()

    private val keepAliveRunnable = object : Runnable {
        override fun run() {
            if (!keepAliveOn) return
            if (client?.ready == true) {
                client?.key(KeyEvent.KEYCODE_DPAD_UP)
            } else {
                connect()
            }
            handler.postDelayed(this, 60L * 60L * 1000L)
        }
    }

    // ───────────────────────── עזרים ─────────────────────────

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun shape(color: Int, r: Int = 12): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(r).toFloat()
        }

    @Suppress("DEPRECATION")
    private fun buzz() {
        try {
            vib?.vibrate(VibrationEffect.createOneShot(25, VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (_: Exception) {
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    private fun setStatus(s: String, ok: Boolean? = null) {
        statusView.text = s
        statusView.setTextColor(
            when (ok) {
                true -> 0xFF66BB6A.toInt()
                false -> 0xFFEF9A9A.toInt()
                null -> 0xFFDDDDDD.toInt()
            }
        )
    }

    private fun sendKey(code: Int): Boolean {
        val c = client
        if (c != null && c.ready) {
            c.key(code)
            return true
        }
        toast("לא מחובר לטלוויזיה – מנסה להתחבר…")
        reconnectNow()
        return false
    }

    private var lastReconnect = 0L

    private fun reconnectNow() {
        val now = System.currentTimeMillis()
        if (pairingActive || currentIp().isEmpty() || now - lastReconnect < 4000) return
        lastReconnect = now
        offUntil = 0L
        connect()
    }

    private fun launchLink(link: String) {
        val c = client
        if (c != null && c.ready) c.appLink(link) else { toast("לא מחובר לטלוויזיה – מנסה להתחבר…"); reconnectNow() }
    }

    private fun mkBtn(
        label: String,
        color: Int = cBtn,
        textColor: Int = Color.WHITE,
        size: Float = 15f,
        onClick: () -> Unit
    ): Button = Button(this).apply {
        text = label
        transformationMethod = null
        setTextColor(textColor)
        textSize = size
        typeface = android.graphics.Typeface.DEFAULT_BOLD
        minHeight = 0
        minimumHeight = 0
        minWidth = 0
        minimumWidth = 0
        setPadding(dp(2), 0, dp(2), 0)
        stateListAnimator = null
        background = RippleDrawable(ColorStateList.valueOf(0x66FFFFFF), shape(color), null)
        setOnClickListener {
            buzz()
            onClick()
        }
    }

    private fun keyBtn(label: String, code: Int, color: Int = cBtn, textColor: Int = Color.WHITE, size: Float = 15f) =
        mkBtn(label, color, textColor, size) { sendKey(code) }

    /** כפתור שממשיך לשלוח כשמחזיקים אותו לחוץ (ווליום, ערוצים, חצים). */
    @SuppressLint("ClickableViewAccessibility")
    private fun repKeyBtn(label: String, code: Int, color: Int = cBtn, size: Float = 15f): Button {
        val b = mkBtn(label, color, Color.WHITE, size) {}
        val r = object : Runnable {
            override fun run() {
                sendKey(code)
                buzz()
                handler.postDelayed(this, 130)
            }
        }
        b.setOnClickListener(null)
        b.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.isPressed = true
                    sendKey(code)
                    buzz()
                    handler.postDelayed(r, 450)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    handler.removeCallbacks(r)
                }
            }
            true
        }
        return b
    }

    private fun row(h: Int, vararg views: View): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            for (v in views) {
                addView(v, LinearLayout.LayoutParams(0, dp(h), 1f).apply {
                    setMargins(dp(4), dp(4), dp(4), dp(4))
                })
            }
        }

    private fun space() = View(this)

    // ───────────────────────── ממשק ─────────────────────────

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Tls.init(filesDir)
        prefs = getSharedPreferences("haier", Context.MODE_PRIVATE)
        vib = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            setBackgroundColor(cBg)
            setPadding(dp(10), dp(24), dp(10), dp(24))
        }

        // חיבור
        ipEdit = EditText(this).apply {
            hint = "כתובת IP של הטלוויזיה"
            setText(prefs.getString("ip", ""))
            setHintTextColor(0xFF999999.toInt())
            setTextColor(Color.WHITE)
            inputType = InputType.TYPE_CLASS_TEXT
            gravity = Gravity.CENTER
            background = shape(0xFF2B2420.toInt(), 10)
        }
        root.addView(ipEdit, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)).apply {
            setMargins(dp(4), 0, dp(4), dp(4))
        })
        macEdit = EditText(this).apply {
            hint = "כתובת MAC להדלקה (AA:BB:CC:DD:EE:FF)"
            setText(prefs.getString("mac", ""))
            setHintTextColor(0xFF999999.toInt())
            setTextColor(Color.WHITE)
            textSize = 14f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
            gravity = Gravity.CENTER
            background = shape(0xFF2B2420.toInt(), 10)
        }
        root.addView(macEdit, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40)).apply {
            setMargins(dp(4), 0, dp(4), dp(4))
        })
        root.addView(
            row(
                44,
                mkBtn("חפש", 0xFF455A64.toInt()) { discover() },
                mkBtn("צימוד", 0xFF6A1B9A.toInt()) { startPairing() },
                mkBtn("התחבר", 0xFF2E7D32.toInt()) { connect() }
            )
        )
        statusView = TextView(this).apply {
            gravity = Gravity.CENTER
            textSize = 13f
            text = "לא מחובר"
            setTextColor(0xFFDDDDDD.toInt())
        }
        root.addView(statusView)

        // תוספות
        keepAliveBtn = mkBtn("עדיין כאן ✗", 0xFF455A64.toInt(), size = 13f) { toggleKeepAlive() }
        padToggleBtn = mkBtn("מצב מגע", 0xFF455A64.toInt(), size = 13f) { togglePad() }
        root.addView(
            row(
                44,
                mkBtn("⌨ הקלדה", 0xFF455A64.toInt(), size = 13f) { showTextDialog() },
                keepAliveBtn,
                padToggleBtn
            )
        )

        root.addView(
            row(
                68,
                mkBtn("הדלק את הטלוויזיה (ברשת)", cRed, size = 20f) { wake() }
            )
        )

        // ── השלט ──
        root.addView(
            row(
                50,
                mkBtn("POWER", cRed, size = 14f) {
                    if (client?.ready == true) powerOff() else wake()
                },
                keyBtn("🎤", KeyEvent.KEYCODE_ASSIST, size = 20f),
                keyBtn("🔇", KeyEvent.KEYCODE_VOLUME_MUTE, size = 20f)
            )
        )
        root.addView(
            row(
                42,
                keyBtn("⏪", KeyEvent.KEYCODE_MEDIA_REWIND),
                keyBtn("▶", KeyEvent.KEYCODE_MEDIA_PLAY),
                keyBtn("⏩", KeyEvent.KEYCODE_MEDIA_FAST_FORWARD)
            )
        )
        root.addView(
            row(
                42,
                keyBtn("●", KeyEvent.KEYCODE_MEDIA_RECORD, textColor = 0xFFFF5252.toInt()),
                keyBtn("⏸", KeyEvent.KEYCODE_MEDIA_PAUSE),
                keyBtn("■", KeyEvent.KEYCODE_MEDIA_STOP)
            )
        )
        root.addView(
            row(
                38,
                keyBtn("TEXT", KeyEvent.KEYCODE_TV_TELETEXT, size = 12f),
                keyBtn("FAV", KeyEvent.KEYCODE_BOOKMARK, size = 12f),
                keyBtn("SUBTITLE", KeyEvent.KEYCODE_CAPTIONS, size = 11f),
                keyBtn("SOURCE", KeyEvent.KEYCODE_TV_INPUT, size = 11f)
            )
        )

        // אפליקציות
        root.addView(
            row(
                46,
                mkBtn("NETFLIX", Color.WHITE, 0xFFE50914.toInt(), 14f) { launchLink("https://www.netflix.com/") },
                mkBtn("YouTube", Color.WHITE, 0xFF222222.toInt(), 14f) { launchLink("https://www.youtube.com/") }
            )
        )

        // FreeTV: מקרו – בית ואז ניווט בחצים עד האריח (המסלול נשמר, לחיצה ארוכה לעריכה)
        val freeMacro = mkBtn("Free TV", 0xFFB5E61D.toInt(), 0xFF263238.toInt(), 28f) { runFreeMacro() }
        freeMacro.setOnLongClickListener {
            editFreeMacro()
            true
        }
        root.addView(row(72, freeMacro))

        // בית / תפריט
        root.addView(
            row(
                46,
                keyBtn("⌂", KeyEvent.KEYCODE_HOME, size = 22f),
                space(),
                keyBtn("MENU", KeyEvent.KEYCODE_MENU, size = 13f)
            )
        )

        // חצים
        dpadBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        dpadBox.addView(row(58, space(), repKeyBtn("▲", KeyEvent.KEYCODE_DPAD_UP, cBrown, 20f), space()))
        dpadBox.addView(
            row(
                58,
                repKeyBtn("◀", KeyEvent.KEYCODE_DPAD_LEFT, cBrown, 20f),
                keyBtn("OK", KeyEvent.KEYCODE_DPAD_CENTER, 0xFF5A362A.toInt(), size = 18f),
                repKeyBtn("▶", KeyEvent.KEYCODE_DPAD_RIGHT, cBrown, 20f)
            )
        )
        dpadBox.addView(row(58, space(), repKeyBtn("▼", KeyEvent.KEYCODE_DPAD_DOWN, cBrown, 20f), space()))
        root.addView(dpadBox)

        // משטח מגע
        padView = buildTouchPad()
        padView.visibility = View.GONE
        root.addView(padView)

        root.addView(
            row(
                46,
                keyBtn("⮌ BACK", KeyEvent.KEYCODE_BACK, size = 13f),
                space(),
                keyBtn("EXIT", KeyEvent.KEYCODE_ESCAPE, size = 13f)
            )
        )

        // ווליום / ערוצים
        root.addView(
            row(
                50,
                repKeyBtn("VOL +", KeyEvent.KEYCODE_VOLUME_UP, cBrown, 15f),
                keyBtn("INFO", KeyEvent.KEYCODE_INFO, size = 13f),
                repKeyBtn("CH ▲", KeyEvent.KEYCODE_CHANNEL_UP, cBrown, 15f)
            )
        )
        root.addView(
            row(
                50,
                repKeyBtn("VOL −", KeyEvent.KEYCODE_VOLUME_DOWN, cBrown, 15f),
                keyBtn("GUIDE", KeyEvent.KEYCODE_GUIDE, size = 13f),
                repKeyBtn("CH ▼", KeyEvent.KEYCODE_CHANNEL_DOWN, cBrown, 15f)
            )
        )

        // מקלדת מספרים
        for (r in 0 until 3) {
            root.addView(
                row(
                    46,
                    keyBtn("${r * 3 + 1}", KeyEvent.KEYCODE_1 + r * 3, size = 18f),
                    keyBtn("${r * 3 + 2}", KeyEvent.KEYCODE_1 + r * 3 + 1, size = 18f),
                    keyBtn("${r * 3 + 3}", KeyEvent.KEYCODE_1 + r * 3 + 2, size = 18f)
                )
            )
        }
        root.addView(
            row(
                46,
                keyBtn("CH.LIST", KeyEvent.KEYCODE_TV_CONTENTS_MENU, size = 12f),
                keyBtn("0", KeyEvent.KEYCODE_0, size = 18f),
                keyBtn("AUDIO", KeyEvent.KEYCODE_MEDIA_AUDIO_TRACK, size = 12f)
            )
        )

        // צבעים
        root.addView(
            row(
                30,
                keyBtn("", KeyEvent.KEYCODE_PROG_RED, 0xFFC62828.toInt()),
                keyBtn("", KeyEvent.KEYCODE_PROG_GREEN, 0xFF2E7D32.toInt()),
                keyBtn("", KeyEvent.KEYCODE_PROG_YELLOW, 0xFFF9A825.toInt()),
                keyBtn("", KeyEvent.KEYCODE_PROG_BLUE, 0xFF1565C0.toInt())
            )
        )

        setContentView(ScrollView(this).apply {
            setBackgroundColor(cBg)
            addView(root)
        })

        val ip = prefs.getString("ip", "") ?: ""
        if (ip.isNotEmpty()) connect()
    }

    override fun onResume() {
        super.onResume()
        if (client?.ready != true && !pairingActive && ::ipEdit.isInitialized && currentIp().isNotEmpty() && System.currentTimeMillis() > offUntil) connect()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        client?.close()
        super.onDestroy()
    }

    // ───────────────────────── משטח מגע ─────────────────────────

    @SuppressLint("ClickableViewAccessibility")
    private fun buildTouchPad(): View {
        var accX = 0f
        var accY = 0f
        val step = dp(42).toFloat()
        val v = TextView(this).apply {
            text = "החלק להזזה · הקשה = OK · לחיצה ארוכה = חזרה"
            setTextColor(0xFF9E8F88.toInt())
            textSize = 13f
            gravity = Gravity.CENTER
            background = shape(0xFF2B2420.toInt(), 20)
        }
        val gd = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onSingleTapUp(e: MotionEvent): Boolean {
                buzz()
                sendKey(KeyEvent.KEYCODE_DPAD_CENTER)
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                buzz()
                sendKey(KeyEvent.KEYCODE_BACK)
            }

            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
                accX += dx
                accY += dy
                while (accX >= step) {
                    sendKey(KeyEvent.KEYCODE_DPAD_LEFT); buzz(); accX -= step
                }
                while (accX <= -step) {
                    sendKey(KeyEvent.KEYCODE_DPAD_RIGHT); buzz(); accX += step
                }
                while (accY >= step) {
                    sendKey(KeyEvent.KEYCODE_DPAD_UP); buzz(); accY -= step
                }
                while (accY <= -step) {
                    sendKey(KeyEvent.KEYCODE_DPAD_DOWN); buzz(); accY += step
                }
                return true
            }
        })
        v.setOnTouchListener { view, e ->
            if (e.actionMasked == MotionEvent.ACTION_DOWN) {
                accX = 0f
                accY = 0f
                view.parent?.requestDisallowInterceptTouchEvent(true)
            }
            gd.onTouchEvent(e)
            true
        }
        v.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(230)).apply {
            setMargins(dp(8), dp(6), dp(8), dp(6))
        }
        return v
    }

    private fun togglePad() {
        padMode = !padMode
        dpadBox.visibility = if (padMode) View.GONE else View.VISIBLE
        padView.visibility = if (padMode) View.VISIBLE else View.GONE
        padToggleBtn.text = if (padMode) "מצב חצים" else "מצב מגע"
    }

    // ───────────────────────── עדיין כאן ─────────────────────────

    private fun toggleKeepAlive() {
        keepAliveOn = !keepAliveOn
        handler.removeCallbacks(keepAliveRunnable)
        if (keepAliveOn) {
            keepAliveBtn.text = "עדיין כאן ✓"
            keepAliveBtn.background =
                RippleDrawable(ColorStateList.valueOf(0x66FFFFFF), shape(0xFF2E7D32.toInt()), null)
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            handler.postDelayed(keepAliveRunnable, 60L * 60L * 1000L)
            toast("יישלח מקש חץ למעלה פעם בשעה. השאר את האפליקציה פתוחה")
        } else {
            keepAliveBtn.text = "עדיין כאן ✗"
            keepAliveBtn.background =
                RippleDrawable(ColorStateList.valueOf(0x66FFFFFF), shape(0xFF455A64.toInt()), null)
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    // ───────────────────────── הקלדה ─────────────────────────

    private fun showTextDialog() {
        if (client?.ready != true) {
            toast("לא מחובר לטלוויזיה")
            return
        }
        val et = EditText(this).apply {
            hint = "הקלד כאן"
            inputType = InputType.TYPE_CLASS_TEXT
        }
        AlertDialog.Builder(this)
            .setTitle("הקלדה בטלוויזיה")
            .setMessage("קודם פתח בטלוויזיה שדה חיפוש/הקלדה")
            .setView(et)
            .setPositiveButton("שלח") { _, _ -> typeText(et.text.toString(), false) }
            .setNeutralButton("שלח + Enter") { _, _ -> typeText(et.text.toString(), true) }
            .setNegativeButton("סגור", null)
            .show()
    }

    private fun typeText(t: String, enter: Boolean) {
        val c = client ?: return
        val ascii = t.all { it == ' ' || it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' }
        if (ascii) {
            for (ch in t) {
                val code = when (ch) {
                    ' ' -> KeyEvent.KEYCODE_SPACE
                    in 'a'..'z' -> KeyEvent.KEYCODE_A + (ch - 'a')
                    in 'A'..'Z' -> KeyEvent.KEYCODE_A + (ch - 'A')
                    else -> KeyEvent.KEYCODE_0 + (ch - '0')
                }
                c.key(code)
            }
        } else {
            c.text(t)
        }
        if (enter) c.key(KeyEvent.KEYCODE_ENTER)
    }

    // ───────────────────────── FreeTV מקרו ─────────────────────────

    private fun macroPath(): String = prefs.getString("free_macro", "DRO") ?: "DRO"

    private fun runFreeMacro() {
        val path = macroPath()
        if (path.isEmpty()) {
            toast("אין מסלול. לחיצה ארוכה על הכפתור להגדרה")
            editFreeMacro()
            return
        }
        if (client?.ready != true) {
            toast("לא מחובר לטלוויזיה")
            reconnectNow()
            return
        }
        sendKey(KeyEvent.KEYCODE_HOME)
        var t = 2000L
        for (ch in path.uppercase()) {
            val code = when (ch) {
                'U' -> KeyEvent.KEYCODE_DPAD_UP
                'D' -> KeyEvent.KEYCODE_DPAD_DOWN
                'L' -> KeyEvent.KEYCODE_DPAD_LEFT
                'R' -> KeyEvent.KEYCODE_DPAD_RIGHT
                'O' -> KeyEvent.KEYCODE_DPAD_CENTER
                else -> continue
            }
            handler.postDelayed({ client?.takeIf { it.ready }?.key(code) }, t)
            t += 450
        }
    }

    private fun editFreeMacro() {
        val et = EditText(this).apply {
            setText(macroPath())
            hint = "למשל DDRRO"
        }
        AlertDialog.Builder(this)
            .setTitle("מסלול בחצים מדף הבית: U למעלה, D למטה, L שמאלה, R ימינה, O אישור")
            .setView(et)
            .setPositiveButton("שמור") { _, _ ->
                prefs.edit().putString("free_macro", et.text.toString().trim()).apply()
            }
            .setNegativeButton("ביטול", null)
            .show()
    }

    // ───────────────────────── FreeTV ─────────────────────────

    private fun editFreeTvLink() {
        val et = EditText(this).apply {
            setText(prefs.getString("freetv_link", DEFAULT_FREETV_LINK))
            inputType = InputType.TYPE_TEXT_VARIATION_URI
        }
        AlertDialog.Builder(this)
            .setTitle("קישור שנפתח בכפתור FreeTV")
            .setView(et)
            .setPositiveButton("שמור") { _, _ ->
                prefs.edit().putString("freetv_link", et.text.toString().trim()).apply()
            }
            .setNegativeButton("ביטול", null)
            .show()
    }

    /** כיבוי: שולח כיבוי ואז מנתק, כך שהלחיצה הבאה על POWER תדליק ברשת (WoL). */
    private fun powerOff() {
        offUntil = System.currentTimeMillis() + 60_000
        sendKey(KeyEvent.KEYCODE_POWER)
        setStatus("הטלוויזיה כבתה. לחיצה על POWER תדליק אותה")
        handler.postDelayed({
            client?.close()
            client = null
        }, 2500)
    }

    // ───────────────────────── הדלקה (Wake-on-LAN) ─────────────────────────

    private var wakePending = false

    private fun wake() {
        wakePending = true
        offUntil = 0L
        val ip = currentIp()
        val mac = macEdit.text.toString().trim()
        val parts = mac.split(":", "-").filter { it.isNotEmpty() }
        val b = try {
            if (parts.size != 6) null else ByteArray(6) { parts[it].toInt(16).toByte() }
        } catch (_: Exception) {
            null
        }
        if (b == null) {
            toast("הטלוויזיה כבויה. הכנס כתובת MAC תקינה כדי להדליק")
            return
        }
        prefs.edit().putString("mac", mac).apply()
        setStatus("שולח פקודת הדלקה…")
        Thread {
            try {
                val pkt = ByteArray(6) { 0xFF.toByte() } + ByteArray(96) { b[it % 6] }
                val targets = mutableListOf("255.255.255.255")
                if (ip.count { it == '.' } == 3) {
                    targets.add(ip.substringBeforeLast('.') + ".255")
                    targets.add(ip)
                }
                java.net.DatagramSocket().use { sock ->
                    sock.broadcast = true
                    // שולח בסבבים במשך ~12 שניות, כי מיד אחרי כיבוי הטלוויזיה עדיין לא מקשיבה
                    for (round in 0 until 8) {
                        for (t in targets) for (port in intArrayOf(9, 7)) {
                            try {
                                sock.send(
                                    java.net.DatagramPacket(pkt, pkt.size, java.net.InetAddress.getByName(t), port)
                                )
                            } catch (_: Exception) {
                            }
                        }
                        Thread.sleep(1500)
                    }
                }
                runOnUiThread {
                    setStatus("נשלחה פקודת הדלקה. מתחבר בעוד 10 שניות…")
                    handler.postDelayed({ connect() }, 10000)
                }
            } catch (e: Exception) {
                runOnUiThread { setStatus("ההדלקה נכשלה: ${e.javaClass.simpleName}", false) }
            }
        }.start()
    }

    // ───────────────────────── חיבור וצימוד ─────────────────────────

    private fun currentIp(): String = ipEdit.text.toString().trim()

    private fun connect() {
        val ip = currentIp()
        if (ip.isEmpty()) {
            toast("הכנס כתובת IP או לחץ \"חפש\"")
            return
        }
        prefs.edit().putString("ip", ip).apply()
        client?.close()
        client = null
        setStatus("מתחבר…")
        lateinit var c: RemoteClient
        c = RemoteClient(ip) { ok, msg ->
            runOnUiThread {
                if (client === c) {
                    setStatus(msg, ok)
                    if (ok && wakePending) {
                        wakePending = false
                        Thread { try { c.key(KeyEvent.KEYCODE_WAKEUP) } catch (_: Exception) {} }.start()
                    }
                    if (!ok) scheduleRetry()
                }
            }
        }
        client = c
        c.connect()
    }

    private fun startPairing() {
        val ip = currentIp()
        if (ip.isEmpty()) {
            toast("הכנס כתובת IP או לחץ \"חפש\"")
            return
        }
        prefs.edit().putString("ip", ip).apply()
        client?.close()
        client = null
        pairingActive = true
        setStatus("מתחיל צימוד…")
        Thread {
            try {
                val p = Pairing(ip)
                p.begin()
                runOnUiThread { askCode(p, ip) }
            } catch (e: Exception) {
                runOnUiThread { pairingActive = false; setStatus(friendlyError(ip, e), false) }
            }
        }.start()
    }

    private fun friendlyError(ip: String, e: Exception): String =
        if (e is java.net.SocketTimeoutException || e is java.net.ConnectException || e is java.net.NoRouteToHostException)
            "אין תגובה מ-$ip בפורט הצימוד. ודא שהטלוויזיה דולקת (לא בהמתנה), ושהכתובת נכונה – לחץ \"חפש\""
        else "הצימוד נכשל: ${e.javaClass.simpleName}"

    private fun askCode(p: Pairing, ip: String) {
        setStatus("הקלד את הקוד שמוצג על המסך")
        val et = EditText(this).apply {
            hint = "קוד בן 6 תווים"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
            filters = arrayOf(InputFilter.LengthFilter(6))
            gravity = Gravity.CENTER
            textSize = 24f
        }
        AlertDialog.Builder(this)
            .setTitle("צימוד עם הטלוויזיה")
            .setMessage("הקוד מוצג עכשיו על מסך הטלוויזיה (אותיות A-F וספרות)")
            .setView(et)
            .setCancelable(false)
            .setPositiveButton("אשר") { _, _ ->
                val code = et.text.toString()
                Thread {
                    val ok = try {
                        p.finish(code)
                    } catch (e: Exception) {
                        false
                    }
                    runOnUiThread {
                        pairingActive = false
                        if (ok) {
                            prefs.edit().putString("paired", ip).apply()
                            toast("הצימוד הצליח")
                            connect()
                        } else {
                            p.close()
                            setStatus("הקוד שגוי או שהצימוד נכשל. נסה שוב", false)
                        }
                    }
                }.start()
            }
            .setNegativeButton("ביטול") { _, _ -> p.close(); pairingActive = false; setStatus("הצימוד בוטל") }
            .show()
    }

    // ───────────────────────── חיפוש בטלוויזיות ברשת ─────────────────────────

    private fun discover() {
        val nsd = getSystemService(Context.NSD_SERVICE) as NsdManager
        setStatus("מחפש טלוויזיות ברשת…")
        val found = mutableListOf<Pair<String, String>>()
        val queue = ArrayDeque<NsdServiceInfo>()
        var resolving = false

        fun next() {
            val s: NsdServiceInfo = synchronized(queue) {
                if (resolving) null else queue.removeFirstOrNull()?.also { resolving = true }
            } ?: return
            nsd.resolveService(s, object : NsdManager.ResolveListener {
                override fun onResolveFailed(i: NsdServiceInfo, e: Int) {
                    synchronized(queue) { resolving = false }
                    next()
                }

                override fun onServiceResolved(r: NsdServiceInfo) {
                    val ip = r.host?.hostAddress
                    if (ip != null) synchronized(found) { found.add(r.serviceName to ip) }
                    synchronized(queue) { resolving = false }
                    next()
                }
            })
        }

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(t: String) {}
            override fun onServiceFound(i: NsdServiceInfo) {
                synchronized(queue) { queue.addLast(i) }
                next()
            }

            override fun onServiceLost(i: NsdServiceInfo) {}
            override fun onDiscoveryStopped(t: String) {}
            override fun onStartDiscoveryFailed(t: String, e: Int) {
                runOnUiThread { setStatus("החיפוש נכשל – הקלד IP ידנית", false) }
            }

            override fun onStopDiscoveryFailed(t: String, e: Int) {}
        }
        try {
            nsd.discoverServices("_androidtvremote2._tcp", NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            setStatus("החיפוש נכשל – הקלד IP ידנית", false)
            return
        }
        handler.postDelayed({
            try {
                nsd.stopServiceDiscovery(listener)
            } catch (_: Exception) {
            }
            val list = synchronized(found) { found.toList() }
            if (list.isEmpty()) {
                setStatus("לא נמצאו מכשירים – הקלד IP ידנית", false)
            } else {
                setStatus("נמצאו ${list.size} מכשירים")
                AlertDialog.Builder(this)
                    .setTitle("בחר את הטלוויזיה של Haier")
                    .setItems(list.map { "${it.first}  (${it.second})" }.toTypedArray()) { _, which ->
                        ipEdit.setText(list[which].second)
                    }
                    .show()
            }
        }, 5000)
    }

    companion object {
        private const val DEFAULT_FREETV_LINK = "intent:#Intent;action=android.intent.action.MAIN;category=android.intent.category.LEANBACK_LAUNCHER;package=tv.freetv.androidtv;end"
    }
}
