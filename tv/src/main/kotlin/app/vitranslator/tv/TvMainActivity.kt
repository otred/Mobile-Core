package app.vitranslator.tv

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.Executors

class TvMainActivity : Activity() {
    private val pool = Executors.newCachedThreadPool()
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var pairCode: String = ""
    private lateinit var tvId: String

    private lateinit var statusText: TextView
    private lateinit var codeText: TextView
    private lateinit var ipText: TextView
    private lateinit var permBtn: Button
    private lateinit var unpairBtn: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("tv_pair", Context.MODE_PRIVATE)
        tvId = prefs.getString("tv_id", null) ?: SecureRandom().nextLong().toString(16).also {
            prefs.edit().putString("tv_id", it).apply()
        }
        generateNewCode()
        buildUi()
        startPairServer()
        checkOverlayAndStartService()
    }

    private fun generateNewCode() {
        pairCode = String.format(Locale.ROOT, "%06d", SecureRandom().nextInt(1_000_000))
    }

    private fun formattedCode(): String = "${pairCode.substring(0, 3)} ${pairCode.substring(3, 6)}"

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#0D0F14"))
            setPadding(64, 40, 64, 40)
        }

        val title = TextView(this).apply {
            text = "VI Translator TV — المترجم الفوري للشاشة"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        }

        val subtitle = TextView(this).apply {
            text = "افتح التطبيق على جوالك ← العرض على ← ربط تلفاز ← أدخل الرمز أدناه"
            setTextColor(Color.parseColor("#A0A8B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            gravity = Gravity.CENTER
            setPadding(0, 14, 0, 28)
        }

        val codeBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(72, 32, 72, 32)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#171B24"))
                cornerRadius = 28f
                setStroke(3, Color.parseColor("#FF5A36"))
            }
        }

        codeText = TextView(this).apply {
            text = formattedCode()
            setTextColor(Color.parseColor("#FF6B4A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 58f)
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.12f
            gravity = Gravity.CENTER
        }

        ipText = TextView(this).apply {
            text = "عنوان الشاشة: ${localIp()}:8792"
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            gravity = Gravity.CENTER
            setPadding(0, 10, 0, 0)
        }

        codeBox.addView(codeText)
        codeBox.addView(ipText)

        statusText = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(0, 26, 0, 20)
        }

        permBtn = Button(this).apply {
            text = "1. تفعيل الظهور فوق التطبيقات والألعاب (HDMI)"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            isFocusable = true
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#FF5A36"))
                cornerRadius = 18f
            }
            setPadding(40, 18, 40, 18)
            setOnClickListener {
                val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
                startActivity(intent)
            }
        }

        unpairBtn = Button(this).apply {
            text = "إلغاء ربط الهاتف الحالي"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            isFocusable = true
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#2A303C"))
                cornerRadius = 16f
            }
            setPadding(32, 14, 32, 14)
            setOnClickListener {
                getSharedPreferences("tv_pair", Context.MODE_PRIVATE).edit()
                    .remove("pc").remove("token").remove("pc_name").apply()
                refreshStatus()
            }
        }

        root.addView(title)
        root.addView(subtitle)
        root.addView(codeBox)
        root.addView(statusText)
        root.addView(permBtn)
        root.addView(unpairBtn)
        setContentView(root)
        refreshStatus()
    }

    private fun refreshStatus() {
        val prefs = getSharedPreferences("tv_pair", Context.MODE_PRIVATE)
        val pairedPc = prefs.getString("pc", "") ?: ""
        val pairedName = prefs.getString("pc_name", "") ?: ""
        if (pairedPc.isNotEmpty()) {
            val label = if (pairedName.isNotEmpty()) "$pairedName ($pairedPc)" else pairedPc
            statusText.text = "✅ مرتبط بنجاح مع $label — حوّل الشاشة لمدخل PS5 وابدأ اللعب"
            statusText.setTextColor(Color.parseColor("#4ADE80"))
            unpairBtn.visibility = View.VISIBLE
        } else {
            statusText.text = "⏳ في انتظار الربط من الهاتف (البحث التلقائي مفعل)..."
            statusText.setTextColor(Color.parseColor("#FBBF24"))
            unpairBtn.visibility = View.GONE
        }
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
        checkOverlayAndStartService()
    }

    private fun checkOverlayAndStartService() {
        if (Settings.canDrawOverlays(this)) {
            permBtn.visibility = View.GONE
            val svc = Intent(this, TvOverlayService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(svc)
            } else {
                startService(svc)
            }
        } else {
            permBtn.visibility = View.VISIBLE
            permBtn.requestFocus()
        }
    }

    private fun startPairServer() {
        pool.execute {
            try {
                val ss = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(8792))
                }
                serverSocket = ss
                while (!ss.isClosed) {
                    val client = ss.accept()
                    pool.execute { handlePairClient(client) }
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun handlePairClient(socket: Socket) {
        try {
            socket.use { s ->
                s.soTimeout = 4000
                val input = BufferedInputStream(s.getInputStream())
                val reqLine = readLine(input) ?: return
                var contentLength = 0
                while (true) {
                    val h = readLine(input) ?: break
                    if (h.isEmpty()) break
                    if (h.lowercase(Locale.ROOT).startsWith("content-length:")) {
                        contentLength = h.substringAfter(':').trim().toIntOrNull() ?: 0
                    }
                }
                val bodyBytes = if (contentLength > 0 && contentLength < 16384) {
                    val buf = ByteArray(contentLength)
                    var off = 0
                    while (off < contentLength) {
                        val r = input.read(buf, off, contentLength - off)
                        if (r <= 0) break
                        off += r
                    }
                    buf.copyOf(off)
                } else ByteArray(0)

                val bodyStr = String(bodyBytes, Charsets.UTF_8)
                val out = s.getOutputStream()
                val path = reqLine.split(" ").getOrNull(1)?.substringBefore('?') ?: "/"

                val tvName = Build.MODEL.ifBlank { "Android TV" }
                val infoJson = JSONObject()
                    .put("app", "vi-translator-tv")
                    .put("id", tvId)
                    .put("name", tvName)
                    .toString()

                if (path == "/vit-tv/pair") {
                    val j = try {
                        JSONObject(bodyStr)
                    } catch (_: Exception) {
                        sendHttp(out, 400, """{"error":"bad_json"}""")
                        return
                    }
                    val code = j.optString("code", "").replace(" ", "").trim()
                    val pc = j.optString("pc", "").trim()
                    val token = j.optString("token", "").trim()
                    val pcName = j.optString("pc_name", "").trim()

                    if (code != pairCode) {
                        sendHttp(out, 403, """{"error":"wrong_code"}""")
                        return
                    }
                    if (pc.isNotEmpty() && token.isNotEmpty()) {
                        getSharedPreferences("tv_pair", Context.MODE_PRIVATE).edit()
                            .putString("pc", pc)
                            .putString("token", token)
                            .putString("pc_name", pcName)
                            .apply()
                        generateNewCode()
                        runOnUiThread {
                            codeText.text = formattedCode()
                            refreshStatus()
                            checkOverlayAndStartService()
                        }
                    }
                    sendHttp(out, 200, infoJson)
                } else if (path == "/vit-tv") {
                    sendHttp(out, 200, infoJson)
                } else {
                    sendHttp(out, 404, """{"error":"not_found"}""")
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun readLine(input: BufferedInputStream): String? {
        val b = ByteArrayOutputStream()
        while (true) {
            val c = input.read()
            if (c < 0 || c == '\n'.code) break
            if (c != '\r'.code) b.write(c)
        }
        return if (b.size() == 0) "" else b.toString("ISO-8859-1")
    }

    private fun sendHttp(out: OutputStream, status: Int, json: String) {
        val bytes = json.toByteArray(Charsets.UTF_8)
        val reason = when (status) {
            200 -> "OK"
            403 -> "Forbidden"
            else -> "Not Found"
        }
        val header = "HTTP/1.1 $status $reason\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.ISO_8859_1))
        out.write(bytes)
        out.flush()
    }

    @Suppress("DEPRECATION")
    private fun localIp(): String {
        return try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val ip = wm.connectionInfo.ipAddress
            if (ip == 0) "192.168.x.x"
            else String.format(Locale.ROOT, "%d.%d.%d.%d", ip and 0xff, ip shr 8 and 0xff, ip shr 16 and 0xff, ip shr 24 and 0xff)
        } catch (_: Exception) {
            "192.168.x.x"
        }
    }

    override fun onDestroy() {
        serverSocket?.close()
        super.onDestroy()
    }
}
