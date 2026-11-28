package app.vitranslator.phone.core

import android.content.Context
import android.os.Build
import android.provider.Settings
import app.vitranslator.core.Engine
import app.vitranslator.core.EngineListener
import app.vitranslator.core.OcrWord
import app.vitranslator.core.PairException
import app.vitranslator.core.TextRecognizer
import app.vitranslator.core.TranslatedLine
import app.vitranslator.core.coreVersion
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.io.*
import java.net.*
import java.util.concurrent.*
import kotlin.concurrent.thread
import org.json.JSONObject
import app.vitranslator.core.CoreException as FfiCoreException
import app.vitranslator.core.languages as coreLanguages

/**
 * The shared Rust core (libvi_translator_ffi.so, through its UniFFI bindings in
 * app.vitranslator.core): the same reading, translating and TV page as the desktop app.
 * Its settings, translation memory and connected TVs live in the app's files.
 */
class RustCore(context: Context, recognizer: Recognizer) : Core {
    private val ctx = context.applicationContext

    @Volatile
    private var listener: CoreListener? = null

    private val engine = Engine(
        ctx.filesDir.resolve("vit").path,
        ctx.filesDir.resolve("vit-db").path,
        object : TextRecognizer {
            override fun recognize(bgra: ByteArray, width: UInt, height: UInt): List<OcrWord> =
                recognizer.recognize(bgra, width.toInt(), height.toInt()).map {
                    OcrWord(it.line.toUInt(), it.text, it.left.toDouble(), it.top.toDouble(), (it.right - it.left).toDouble(), (it.bottom - it.top).toDouble())
                }

            // (0: the core's default, 2600 px)
            override fun maxDimension(): UInt = 720u
        },
        object : EngineListener {
            override fun onTranslation(line: TranslatedLine) {
                listener?.linesChanged()
            }

            override fun onScreen(layoutJson: String?) {}

            override fun onStatus(message: String) {
                listener?.status(message)
            }

            override fun onEvent(name: String, json: String) {}
        },
    )

    
    init {
        applyFullScreenAndArabic()
    }

    private fun applyFullScreenAndArabic() {
        try {
            val cfg = JSONObject(engine.configJson())
            cfg.put("target_lang", "ar")
            val fullArea = JSONObject()
                .put("id", "fullscreen")
                .put("name", "Full Screen")
                .put("x", 0.0)
                .put("y", 0.0)
                .put("w", 1.0)
                .put("h", 1.0)
                .put("enabled", true)
            val areas = org.json.JSONArray().put(fullArea)
            cfg.put("areas", areas)
            if (cfg.has("profiles")) {
                val profiles = cfg.getJSONObject("profiles")
                val keys = profiles.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    profiles.optJSONObject(k)?.put("areas", areas)
                }
            }
            engine.updateConfig(cfg.toString())
        } catch (_: Exception) {
        }
    }

    
    private val arCache = ConcurrentHashMap<String, String>()
    private val arPending = ConcurrentHashMap.newKeySet<String>()
    private val arPool = Executors.newFixedThreadPool(2)

    private fun toCleanArabic(enRaw: String, currentText: String): String {
        val cleaned = currentText.replace(Regex("\\s*\\[ar\\]$"), "").trim()
        val src = enRaw.trim()
        if (src.isEmpty()) return cleaned
        if (cleaned.any { it in '\u0600'..'\u06FF' }) return cleaned
        arCache[src]?.let { return it }
        if (arPending.add(src)) {
            arPool.execute {
                try {
                    val q = URLEncoder.encode(src, "UTF-8")
                    val url = URL("https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl=ar&dt=t&q=$q")
                    val conn = (url.openConnection() as HttpURLConnection).apply {
                        connectTimeout = 2500
                        readTimeout = 2500
                        setRequestProperty("User-Agent", "Mozilla/5.0")
                    }
                    val body = conn.inputStream.bufferedReader().use { it.readText() }
                    val arr = org.json.JSONArray(body).getJSONArray(0)
                    val sb = StringBuilder()
                    for (i in 0 until arr.length()) {
                        sb.append(arr.getJSONArray(i).getString(0))
                    }
                    val res = sb.toString().trim()
                    if (res.isNotEmpty()) arCache[src] = res
                } catch (_: Exception) {
                } finally {
                    arPending.remove(src)
                }
            }
        }
        return cleaned
    }

    
    @Volatile private var proxyOn = false
    @Volatile private var emptyCnt = 0
    private val arMap = ConcurrentHashMap<String, String>()
    private val arWait = ConcurrentHashMap.newKeySet<String>()
    private val arExec = Executors.newFixedThreadPool(3)

    private fun liveAr(raw: String): String {
        val t = raw.replace(Regex("\\s*\\[ar\\]$"), "").trim()
        if (t.isEmpty() || t.any { it in '\u0600'..'\u06FF' }) return t
        arMap[t]?.let { return it }
        if (arWait.add(t)) arExec.execute {
            try {
                val u = URL("https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl=ar&dt=t&q=" + URLEncoder.encode(t, "UTF-8"))
                val c = (u.openConnection() as HttpURLConnection).apply { connectTimeout = 2500; readTimeout = 2500; setRequestProperty("User-Agent", "Mozilla/5.0") }
                val a = org.json.JSONArray(c.inputStream.bufferedReader().readText()).getJSONArray(0)
                val b = StringBuilder()
                for (i in 0 until a.length()) b.append(a.getJSONArray(i).getString(0))
                if (b.isNotEmpty()) arMap[t] = b.toString().trim()
            } catch (_: Exception) {} finally { arWait.remove(t) }
        }
        return t
    }
    private fun startTvProxy() {
        if (proxyOn) return; proxyOn = true
        thread(isDaemon = true) {
            while (true) try {
                val srv = ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(8792)) }
                while (!srv.isClosed) { val cl = srv.accept(); thread(isDaemon = true) { handleTv(cl) } }
            } catch (_: Exception) { Thread.sleep(500) }
        }
    }

    private fun handleTv(cl: Socket): Unit = cl.use { sk ->
        try {
            sk.soTimeout = 5000
            val inp = BufferedInputStream(sk.getInputStream())
            val hb = ByteArrayOutputStream(); var m = 0
            while (true) {
                val b = inp.read(); if (b == -1) return; hb.write(b)
                m = if ((m==0&&b==13)||(m==1&&b==10)||(m==2&&b==13)||(m==3&&b==10)) m+1 else if (b==13) 1 else 0
                if (m == 4) break
            }
            val pts = hb.toString("UTF-8").lineSequence().first().split(" ")
            val cn = (URL("http://127.0.0.1:8792" + pts[1]).openConnection() as HttpURLConnection).apply { requestMethod = pts[0]; connectTimeout = 2500; readTimeout = 3500 }
            val cd = cn.responseCode
            var body = (if (cd in 200..299) cn.inputStream else (cn.errorStream ?: cn.inputStream)).readBytes()
            if (pts[1].startsWith("/tv.json") && cd == 200) {
                val j = JSONObject(String(body, Charsets.UTF_8)).put("lang", "ar").put("rtl", true)
                j.optJSONObject("shown")?.let { sh ->
                    val ks = sh.keys().asSequence().toList()
                    if (emptyCnt >= 4) ks.forEach { sh.remove(it) }
                    else ks.forEach { k -> val v = liveAr(sh.optString(k)); if (v.isEmpty()) sh.remove(k) else sh.put(k, v) }
                }
                body = j.toString().toByteArray(Charsets.UTF_8)
            }
            val xs = cn.getHeaderField("X-State")
            val hd = "HTTP/1.1 $cd OK\r\nContent-Type: ${cn.contentType ?: "application/json"}\r\nContent-Length: ${body.size}\r\n" + (if (xs != null) "X-State: $xs\r\n" else "") + "Connection: close\r\n\r\n"
            sk.getOutputStream().apply { write(hd.toByteArray()); write(body); flush() }
        } catch (_: Exception) {}
    }

    override val name: String = "vi-translator-core ${coreVersion()}"

    override fun games(): List<Game> = engine.games().map { Game(it.id, it.name) }

    override fun languages(): List<Language> = coreLanguages().map { Language(it.code, it.native.ifEmpty { it.name }, it.rtl, it.name) }

    override fun prepare(game: String, language: String) {
        applyFullScreenAndArabic()
        try {
            engine.prepare(game, language)
        } catch (e: FfiCoreException) {
            throw CoreException((e as? FfiCoreException.Failed)?.reason ?: e.message ?: e.toString())
        }
    }

    override fun processFrame(rgba: ByteArray, width: Int, height: Int): Long = maxOf(engine.processFrame(rgba, width.toUInt(), height.toUInt()).toLong(), 220L)

    override fun noPicture() {
        engine.noPicture()
    }

    override fun lines(max: Int): List<Line> =
        engine.recentLines(max.toUInt()).map { Line(it.id.toLong(), it.area, it.en, it.text.replace(Regex("\\s*\\[ar\\]$"), ""), it.atMs.toLong()) }

    override fun setListener(listener: CoreListener?) {
        this.listener = listener
    }

    override fun service(): Pair<Service, String> {
        val cfg = JSONObject(engine.configJson())
        val s = Service.entries.firstOrNull { it.engine == cfg.optString("engine") } ?: Service.MEMORY
        return s to (s.keyName?.let { cfg.optString(it) } ?: "")
    }

    override fun setService(service: Service, key: String) {
        val patch = JSONObject().put("engine", service.engine)
        if (service.keyName != null) patch.put(service.keyName, key.trim())
        engine.updateConfig(patch.toString())
    }

    override fun configJson(): String = engine.configJson()

    override fun updateConfig(patch: String) {
        try {
            engine.updateConfig(patch)
        } catch (e: FfiCoreException) {
            throw CoreException((e as? FfiCoreException.Failed)?.reason ?: e.message ?: e.toString())
        }
    }

    override fun memoryStatsJson(): String = engine.memoryStatsJson()

    override fun memoryClear(): Boolean {
        engine.memoryClear()
        return true
    }

    override fun pageOptions(game: String): String = engine.pageOptions(game)

    override fun screenJson(): String = engine.screenJson()

    override fun takeSnapshot(rgba: ByteArray, width: Int, height: Int): String = try {
        engine.takeSnapshot(rgba, width.toUInt(), height.toUInt())
    } catch (e: FfiCoreException) {
        throw CoreException((e as? FfiCoreException.Failed)?.reason ?: e.message ?: e.toString())
    }

    override fun lanInfo(): String = engine.lanInfo()

    override fun localViewerUrl(): String? = engine.localViewerUrl()

    override fun fontList(): List<String> = engine.fontList()

    override fun perfJson(): String = engine.perfJson()

    override val coreVersion: String = coreVersion()

    override fun startServer(): Int = engine.startTvServer(PORT.toUShort()).toInt()

    override fun stopServer() {
        engine.stopTvServer()
    }

    override fun findTvs(): List<Tv> = engine.findTvs().filter { !it.connected }.map { Tv(it.id, it.name, it.address) }

    override fun pairTv(address: String, code: String): PairResult = try {
        engine.pairTv(address.trim(), code.trim(), deviceName())
        PairResult.OK
    } catch (e: PairException.WrongCode) {
        PairResult.WRONG_CODE
    } catch (e: PairException.TooMany) {
        PairResult.NEW_CODE
    } catch (e: PairException.NotSharing) {
        PairResult.NOT_SHARING
    } catch (e: PairException) {
        PairResult.UNREACHABLE
    }

    override fun pairedTvs(): List<Tv> = engine.listTvs().map { Tv(it.id, it.name, "", it.online, it.on) }

    override fun setTvOn(id: String, on: Boolean): Boolean = engine.setTvOn(id, on)

    override fun forgetTv(id: String) {
        engine.removeTv(id)
    }

    private fun deviceName(): String {
        val n = try {
            Settings.Global.getString(ctx.contentResolver, Settings.Global.DEVICE_NAME)
        } catch (e: RuntimeException) {
            null
        }
        return (n?.trim()?.takeIf { it.isNotEmpty() } ?: Build.MODEL).take(60)
    }

    companion object {
        /** the TV page's port, as the desktop app's */
        const val PORT = 8792
    }
}
