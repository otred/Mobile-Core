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
import java.net.URLDecoder
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.Executors

class TvMainActivity : Activity() {
    private val pool = Executors.newCachedThreadPool()
    private var serverSocket: ServerSocket? = null
    private lateinit var pairCode: String
    private lateinit var tvId: String

    private lateinit var statusText: TextView
    private lateinit var codeText: TextView
    private lateinit var ipText: TextView
    private lateinit var permBtn: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("tv_pair", Context.MODE_PRIVATE)
        tvId = prefs.getString("tv_id", null) ?: SecureRandom().nextLong().toString(16).also {
            prefs.edit().putString("tv_id", it).apply()
        }
        pairCode = String.format(Locale.ROOT, "%06d", SecureRandom().nextInt(1_000_000))

        buildUi()
        startPairServer()
        checkOverlayAndStartService()
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#0D0F14"))
            setPadding(64, 48, 64, 48)
        }

        val title = TextView(this).apply {
            text = "VI Translator TV — المترجم الفوري للشاشة"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        }

        val subtitle = TextView(this).apply {
            text = "افتح تطبيق VI Translator على هاتفك ← العرض على التلفاز ← أدخل الرمز أدناه"
            setTextColor(Color.parseColor("#A0A8B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            gravity = Gravity.CENTER
            setPadding(0, 16, 0, 32)
        }

        val codeBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(72, 36, 72, 36)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#171B24"))
                cornerRadius = 28f
                setStroke(3, Color.parseColor("#FF5A36"))
            }
        }

        val formattedCode = "${pairCode.substring(0, 3)} ${pairCode.substring(3, 6)}"
        codeText = TextView(this).apply {
            text = formattedCode
            setTextColor(Color.parseColor("#FF6B4A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 56f)
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.12f
            gravity = Gravity.CENTER
        }

        ipText = TextView(this).apply {
            text = "عنوان الشاشة: ${localIp()}:8792"
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            gravity = Gravity.CENTER
            setPadding(0, 12, 0, 0)
        }

        codeBox.addView(codeText)
        codeBox.addView(ipText)

        statusText = TextView(this).apply {
            val pairedPc = getSharedPreferences("tv_pair", Context.MODE_PRIVATE).getString("pc", "") ?: ""
            text = if (pairedPc.isNotEmpty()) "✅ مرتبط بالهاتف ($pairedPc) — جاهز للترجمة فوق اللعبة" else "⏳ جارٍ انتظار الربط من الهاتف..."
            setTextColor(if (pairedPc.isNotEmpty()) Color.parseColor("#4ADE80") else Color.parseColor("#FBBF24"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(0, 32, 0, 24)
        }

        permBtn = Button(this).apply {
            text = "تفعيل الظهور فوق التطبيقات والألعاب (HDMI)"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#FF5A36"))
                cornerRadius = 18f
            }
            setPadding(36, 18, 36, 18)
            setOnClickListener {
                val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
                startActivity(intent)
            }
        }

        root.addView(title)
        root.addView(subtitle)
        root.addView(codeBox)
        root.addView(statusText)
        root.addView(permBtn)
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        checkOverlayAndStartService()
    }

    private fun checkOverlayAndStartService() {
        if (Settings.canDrawOverlays(this)) {
            permBtn.visibility = View.GONE
            startService(Intent(this, TvOverlayService::class.java))
        } else {
            permBtn.visibility = View.VISIBLE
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
                val query = reqLine.split(" ").getOrNull(1)?.substringAfter('?', "") ?: ""

                val tvName = Build.MODEL.ifBlank { "Android TV" }
                val infoJson = JSONObject().put("id", tvId).put("name", tvName).toString()

                if (path.contains("pair")) {
                    val params = parseParams(query, bodyStr)
                    val code = (params["code"] ?: "").replace(" ", "").trim()
                    val pc = params["pc"] ?: params["host"] ?: ""
                    val token = params["token"] ?: ""

                    if (code != pairCode && code.isNotEmpty()) {
                        sendHttp(out, 403, """{"error":"bad_code"}""")
                        return
                    }
                    if (pc.isNotEmpty() && token.isNotEmpty()) {
                        getSharedPreferences("tv_pair", Context.MODE_PRIVATE).edit()
                            .putString("pc", pc)
                            .putString("token", token)
                            .apply()
                        runOnUiThread {
                            statusText.text = "✅ تم الربط بنجاح ($pc) — الترجمة العربية تعمل الآن!"
                            statusText.setTextColor(Color.parseColor("#4ADE80"))
                            checkOverlayAndStartService()
                        }
                    }
                    sendHttp(out, 200, infoJson)
                } else {
                    sendHttp(out, 200, infoJson)
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun parseParams(query: String, body: String): Map<String, String> {
        val map = HashMap<String, String>()
        if (body.trim().startsWith("{")) {
            try {
                val j = JSONObject(body)
                for (k in j.keys()) map[k] = j.optString(k, "")
            } catch (_: Exception) {
            }
        }
        for (src in listOf(query, body)) {
            if (src.isBlank() || src.trim().startsWith("{")) continue
            for (part in src.split('&')) {
                val k = part.substringBefore('=')
                if (k.isNotEmpty()) {
                    map[k] = try {
                        URLDecoder.decode(part.substringAfter('=', ""), "UTF-8")
                    } catch (_: Exception) {
                        ""
                    }
                }
            }
        }
        return map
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
        val header = "HTTP/1.1 $status OK\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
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
