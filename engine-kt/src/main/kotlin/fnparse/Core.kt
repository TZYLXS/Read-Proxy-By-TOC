package fnparse

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.legado.app.data.entities.rule.BookInfoRule
import io.legado.app.data.entities.rule.ContentRule
import io.legado.app.data.entities.rule.SearchRule
import io.legado.app.data.entities.rule.TocRule
import java.io.File
import java.net.InetAddress
import java.security.MessageDigest
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

val VERSION = "1.1.7-win64-kt"
val GSON: Gson = GsonBuilder().disableHtmlEscaping().serializeNulls().create()

fun nowMs() = System.currentTimeMillis()

fun sha1(s: String): String {
    val md = MessageDigest.getInstance("SHA-1")
    return md.digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
}

// ---------------- Config ----------------

data class Toggles(
    var tre: Boolean = true,
    var toc: Boolean = true,
    var bridge: Boolean = true,
    var autoSource: Boolean = true
)

data class Config(
    var server: String = "",
    var token: String = "",
    var deviceName: String = "",
    var listener: String = "127.0.0.1:8790",
    var workers: Int = 3,
    var pollWait: Int = 20,
    var partMaxMB: Int = 2,
    var cacheDir: String = "",
    var logLevel: String = "info",
    var toggles: Toggles = Toggles(),
    var claimTypes: MutableList<String> = mutableListOf(
        "bookinfo", "cover", "intro", "toc", "content", "search", "ebook-parse", "ebook-chapter"
    ),
    var autoTune: Boolean = true,
    var benchMs: Int = 900,
    var fullFetch: Boolean = true,
    var fullWorkers: Int = 4,
    var cacheQuotaGB: Int = 32
) {
    fun normalize() {
        server = server.trim()
        if (server.isNotEmpty() && !server.startsWith("http://") && !server.startsWith("https://")) {
            server = "http://$server"
        }
        server = server.trimEnd('/')
        if (listener.isBlank()) listener = "127.0.0.1:8790"
        workers = workers.coerceIn(1, 16)
        pollWait = pollWait.coerceIn(1, 30)
        partMaxMB = partMaxMB.coerceIn(1, 8)
        benchMs = benchMs.coerceIn(300, 5000)
        fullWorkers = fullWorkers.coerceIn(1, 8)
        cacheQuotaGB = cacheQuotaGB.coerceIn(1, 512)
        if (claimTypes.isEmpty()) claimTypes = Config().claimTypes
        if (deviceName.isBlank()) deviceName = "Win-" + (runCatching { InetAddress.getLocalHost().hostName }.getOrNull() ?: "windows")
    }

    fun allowed(type: String): Boolean {
        if (type !in claimTypes) return false
        return when (type) {
            "toc" -> toggles.toc
            "ebook-parse", "ebook-chapter" -> toggles.bridge
            else -> true
        }
    }

    fun supports(): String = claimTypes.filter { allowed(it) }.joinToString(",")

    fun toJson(): String = GSON.toJson(this)

    fun publicMap(): Map<String, Any?> = mapOf(
        "server" to server,
        "tokenSet" to token.isNotEmpty(),
        "tokenMasked" to if (token.length <= 8) "****" else token.take(4) + "****" + token.takeLast(4),
        "deviceName" to deviceName,
        "listener" to listener,
        "workers" to workers,
        "pollWait" to pollWait,
        "partMaxMB" to partMaxMB,
        "cacheDir" to cacheDir,
        "logLevel" to logLevel,
        "toggles" to toggles,
        "claimTypes" to claimTypes,
        "supports" to supports(),
        "autoTune" to autoTune,
        "benchMs" to benchMs,
        "fullFetch" to fullFetch,
        "fullWorkers" to fullWorkers,
        "cacheQuotaGB" to cacheQuotaGB
    )
}

fun loadConfig(path: File): Config {
    val cfg = if (path.exists()) {
        runCatching { GSON.fromJson(path.readText(), Config::class.java) }.getOrNull() ?: Config()
    } else Config()
    cfg.normalize()
    if (!path.exists()) saveConfig(path, cfg)
    return cfg
}

fun saveConfig(path: File, cfg: Config) {
    path.parentFile?.mkdirs()
    val tmp = File(path.parentFile, path.name + ".tmp")
    tmp.writeText(GSON.toJson(cfg))
    tmp.renameTo(path)
}

// ---------------- Logger ----------------

class LogLine(val seq: Long, val at: Long, val level: String, val msg: String)

class Logger(private val file: File, @Volatile var level: String = "info") {
    private val seq = AtomicLong(0)
    private val ring = ArrayDeque<LogLine>()
    private val lock = Any()

    private val fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")

    init {
        file.parentFile?.mkdirs()
    }

    fun debug(msg: String) = write("debug", msg)
    fun info(msg: String) = write("info", msg)
    fun warn(msg: String) = write("warn", msg)
    fun error(msg: String) = write("error", msg)

    private fun write(level: String, msg: String) {
        if (level == "debug" && !this.level.startsWith("debug")) return
        val line = LogLine(seq.incrementAndGet(), nowMs(), level, msg)
        println("[${LocalDateTime.now().format(fmt)}] ${level.uppercase().padEnd(5)} $msg")
        synchronized(lock) {
            ring.addLast(line)
            while (ring.size > 2000) ring.removeFirst()
            runCatching { file.appendText("${GSON.toJson(line)}\n") }
        }
    }

    fun lines(since: Long, n: Int): List<LogLine> = synchronized(lock) {
        ring.filter { it.seq > since }.takeLast(n.coerceIn(1, 500))
    }

    fun setLogLevel(l: String) { level = l }
}

// ---------------- Stats ----------------

class Stats {
    val start = nowMs()
    @Volatile var done = 0
    @Volatile var failed = 0
    @Volatile var skipped = 0
    @Volatile var queue = 0
    @Volatile var inflight = 0
    @Volatile var serverOK = false
    @Volatile var serverPending = 0
    @Volatile var pollErrors = 0
    val byType = ConcurrentHashMap<String, Int>()
    private val latencies = ArrayDeque<Long>()
    private val events = ArrayDeque<Map<String, Any?>>()
    private val timeline = ArrayDeque<Map<String, Any?>>()
    private var tickDone = 0
    private var tickFail = 0
    @Volatile var devices: List<Map<String, Any?>> = emptyList()

    fun finish(type: String, name: String, ok: Boolean, ms: Long, note: String, via: String = "bus") {
        if (ok) done++ else failed++
        byType.merge(type, 1, Int::plus)
        synchronized(this) {
            latencies.addLast(ms)
            while (latencies.size > 500) latencies.removeFirst()
            events.addLast(mapOf(
                "at" to nowMs(), "type" to type, "name" to name, "ok" to ok,
                "ms" to ms, "note" to note, "via" to via
            ))
            while (events.size > 40) events.removeFirst()
        }
    }

    fun skip(type: String, note: String) { skipped++; byType.merge(type, 1, Int::plus) }

    fun tick() {
        synchronized(this) {
            val d = done; val f = failed
            val delta = (d - tickDone) + (f - tickFail)
            tickDone = d; tickFail = f
            timeline.addLast(mapOf("done" to d, "fail" to f, "q" to queue, "in" to inflight))
            while (timeline.size > 60) timeline.removeFirst()
            if (delta >= 0) {
                // 保留最近 30 个 tick 的速率
            }
        }
    }

    fun snapshot(): Map<String, Any?> {
        val lats: List<Long>
        val tl: List<Map<String, Any?>>
        val evs: List<Map<String, Any?>>
        synchronized(this) {
            lats = latencies.toList()
            tl = timeline.toList()
            evs = events.toList()
        }
        val avg = if (lats.isEmpty()) 0.0 else lats.average()
        val p95 = if (lats.isEmpty()) 0L else lats.sorted()[((lats.size - 1) * 0.95).toInt()]
        val total = done + failed
        val rate = successRate(done, failed)
        return mapOf(
            "done" to done, "failed" to failed, "skipped" to skipped,
            "queue" to queue, "inflight" to inflight,
            "byType" to byType.toMap(),
            "rate1m" to (tl.takeLast(30).map { (it["done"] as Int) }.let { ds ->
                if (ds.size < 2) 0.0 else (ds.last() - ds.first()) / 30.0
            }),
            "avgMS" to avg, "p95MS" to p95,
            "successRate" to rate,
            "timeline" to tl, "events" to evs,
            "devices" to devices,
            "serverOK" to serverOK, "serverPending" to serverPending,
            "pollErrors" to pollErrors,
            "uptimeSec" to ((nowMs() - start) / 1000)
        )
    }

    private fun successRate(done: Int, failed: Int): Double {
        val total = done + failed
        return if (total == 0) 1.0 else (done.toDouble() * 100.0 / total)
    }
}

// ---------------- BookSource ----------------

data class BookSource(
    var bookSourceUrl: String = "",
    var bookSourceName: String = "",
    var bookSourceGroup: String = "",
    var bookSourceType: Int = 0,
    var enabled: Boolean = true,
    var searchUrl: String = "",
    var ruleSearch: SearchRule? = null,
    var ruleBookInfo: BookInfoRule? = null,
    var ruleToc: TocRule? = null,
    var ruleContent: ContentRule? = null,
    var isCustom: Boolean = false,
    var rawJson: String = ""
) {
    override fun toString(): String = bookSourceName
}

fun flexInt(o: JsonObject, key: String): Int {
    val v = o.get(key) ?: return 0
    return runCatching { v.asString.toDouble().toInt() }.getOrElse { runCatching { v.asInt }.getOrDefault(0) }
}

fun parseOneSource(o: JsonObject): BookSource? {
    val url = runCatching { o.get("bookSourceUrl")?.asString }.getOrNull()?.trim() ?: return null
    if (url.isEmpty()) return null
    fun rule(name: String): String = runCatching { o.get(name)?.asString }.getOrNull() ?: ""
    fun ruleObj(name: String): JsonObject? = runCatching { o.getAsJsonObject(name) }.getOrNull()
    val src = BookSource(
        bookSourceUrl = url,
        bookSourceName = rule("bookSourceName"),
        bookSourceGroup = rule("bookSourceGroup"),
        bookSourceType = flexInt(o, "bookSourceType"),
        enabled = runCatching { o.get("enabled")?.asBoolean ?: true }.getOrDefault(true),
        searchUrl = rule("searchUrl"),
        rawJson = o.toString()
    )
    ruleObj("ruleSearch")?.let { src.ruleSearch = GSON.fromJson(it, SearchRule::class.java) }
    ruleObj("ruleBookInfo")?.let { src.ruleBookInfo = GSON.fromJson(it, BookInfoRule::class.java) }
    ruleObj("ruleToc")?.let { src.ruleToc = GSON.fromJson(it, TocRule::class.java) }
    ruleObj("ruleContent")?.let { src.ruleContent = GSON.fromJson(it, ContentRule::class.java) }
    return src
}

fun parseSources(text: String): List<BookSource> {
    val t = text.trim()
    if (t.isEmpty()) return emptyList()
    val root = runCatching { JsonParser.parseString(t) }.getOrNull() ?: return emptyList()
    val arr = com.google.gson.JsonArray()
    if (root.isJsonArray) {
        arr.addAll(root.asJsonArray)
    } else if (root.isJsonObject) {
        val o = root.asJsonObject
        var wrapped: com.google.gson.JsonArray? = null
        for (k in listOf("sources", "books", "data", "list")) {
            val v = o.get(k) ?: continue
            if (v.isJsonArray && v.asJsonArray.size() > 0) {
                wrapped = v.asJsonArray
                break
            }
        }
        if (wrapped != null) arr.addAll(wrapped) else arr.add(o)
    }
    val out = ArrayList<BookSource>(arr.size())
    for (el in arr) {
        val o = runCatching { el.asJsonObject }.getOrNull() ?: continue
        parseOneSource(o)?.let { out.add(it) }
    }
    return out
}

fun normalizeSourceKey(u: String): String = u.trim().trimEnd('/').lowercase()

