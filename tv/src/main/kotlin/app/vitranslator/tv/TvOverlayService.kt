package app.vitranslator.tv

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors

class TvOverlayService : Service() {
    private var wm: WindowManager? = null
    private var rootView: FrameLayout? = null
    private val viewsByArea = HashMap<String, TextView>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pool = Executors.newSingleThreadExecutor()

    @Volatile
    private var running = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForegroundNotif()
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        setupOverlay()
        running = true
        pool.execute(::pollLoop)
    }

    private fun startForegroundNotif() {
        val chId = "vitv_overlay"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(chId, "VI Translator TV Overlay", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, chId)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val notif = builder
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("VI Translator TV (عربي)")
            .setContentText("الترجمة العربية الفورية نشطة فوق الشاشة")
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(101, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(101, notif)
        }
    }

    private fun setupOverlay() {
        if (!Settings.canDrawOverlays(this)) return
        val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
        }

        val bands = listOf(
            "top" to Gravity.TOP,
            "upper" to (Gravity.TOP or Gravity.CENTER_HORIZONTAL),
            "lower" to (Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL),
            "bottom" to Gravity.BOTTOM
        )

        for ((id, grav) in bands) {
            val tv = TextView(this).apply {
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                textDirection = View.TEXT_DIRECTION_RTL
                setPadding(36, 18, 36, 18)
                setShadowLayer(6f, 0f, 2f, Color.BLACK)
                background = GradientDrawable().apply {
                    setColor(Color.argb(205, 10, 12, 18))
                    cornerRadius = 22f
                }
                visibility = View.GONE
            }
            val lp = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = grav or Gravity.CENTER_HORIZONTAL
                val margin = when (id) {
                    "top" -> 28
                    "upper" -> 220
                    "lower" -> 220
                    else -> 40
                }
                if (id == "top" || id == "upper") topMargin = margin else bottomMargin = margin
                leftMargin = 48
                rightMargin = 48
            }
            root.addView(tv, lp)
            viewsByArea[id] = tv
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            layoutType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )

        wm?.addView(root, params)
        rootView = root
    }

    private fun pollLoop() {
        var ver = ""
        val prefs = getSharedPreferences("tv_pair", Context.MODE_PRIVATE)
        while (running) {
            val pc = prefs.getString("pc", "") ?: ""
            val token = prefs.getString("token", "") ?: ""
            if (pc.isEmpty() || token.isEmpty()) {
                clearTexts()
                Thread.sleep(600)
                continue
            }
            try {
                val u = URL("http://$pc/tv.json?t=${URLEncoder.encode(token, "UTF-8")}&h=${URLEncoder.encode(ver, "UTF-8")}")
                val conn = (u.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 2500
                    readTimeout = 3500
                }
                val code = conn.responseCode
                if (code == 200) {
                    ver = conn.getHeaderField("X-State") ?: ""
                    val body = conn.inputStream.bufferedReader().readText()
                    val json = JSONObject(body)
                    val shown = json.optJSONObject("shown") ?: JSONObject()
                    updateTexts(shown)
                } else if (code == 204) {
                    Thread.sleep(100)
                } else if (code == 403) {
                    prefs.edit().remove("pc").remove("token").apply()
                    clearTexts()
                    ver = ""
                    Thread.sleep(800)
                } else {
                    clearTexts()
                    ver = ""
                    Thread.sleep(700)
                }
            } catch (_: Exception) {
                clearTexts()
                ver = ""
                Thread.sleep(700)
            }
        }
    }

    private fun updateTexts(shown: JSONObject) {
        mainHandler.post {
            for ((id, tv) in viewsByArea) {
                val txt = shown.optString(id, "").trim()
                if (txt.isEmpty()) {
                    tv.visibility = View.GONE
                } else {
                    tv.text = txt
                    tv.visibility = View.VISIBLE
                }
            }
        }
    }

    private fun clearTexts() {
        mainHandler.post {
            for (tv in viewsByArea.values) {
                tv.visibility = View.GONE
            }
        }
    }

    override fun onDestroy() {
        running = false
        rootView?.let { wm?.removeView(it) }
        rootView = null
        super.onDestroy()
    }
}
