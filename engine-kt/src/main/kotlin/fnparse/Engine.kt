package fnparse

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class ApiClient(private val cfg: () -> Config, val deviceId: String, private val log: Logger) {

    private fun conn(path: String, query: String = "", method: String = "GET", body: String? = null): HttpURLConnection {
        val c = cfg()
        val base = c.server.trimEnd('/')
        val url = URL(base + path + if (query.isEmpty()) "" else "?$query")
        val conn = url.openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 10000
        conn.readTimeout = 65000
        conn.instanceFollowRedirects = true
        if (c.token.isNotEmpty()) conn.setRequestProperty("X-Api-Token", c.token)
        conn.setRequestProperty("User-Agent", "fnparse-win64/$VERSION")
        conn.setRequestProperty("Accept", "application/json")
        if (body != null) {
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        }
        return conn
    }

    private fun getText(path: String, query: String = "", timeoutMs: Int = 65000): String {
        val conn = conn(path, query)
        conn.readTimeout = timeoutMs
        try {
            val code = conn.responseCode
            val text = (if (code >= 400) conn.errorStream else conn.inputStream)?.readAllBytesCompat()?.toString(Charsets.UTF_8) ?: ""
            if (code != 200) throw IllegalStateException("HTTP $code ${text.take(160)}")
            return text
        } finally {
            conn.disconnect()
        }
    }

    fun pending(waitSec: Int, inflight: Int, supports: String): String {
        val c = cfg()
        val q = listOf(
            "id" to deviceId,
            "name" to c.deviceName,
            "model" to treModel(c),
            "ver" to VERSION,
            "wait" to waitSec.toString(),
            "limit" to inflight.toString(),
            "cores" to Runtime.getRuntime().availableProcessors().toString(),
            "mem" to "0",
            "inflight" to inflight.toString(),
            "supports" to supports
        ).joinToString("&") { (k, v) -> "$k=${URLEncoder.encode(v, "UTF-8")}" }
        return getText("/api/m/remote/pending", q, timeoutMs = (waitSec + 50) * 1000)
    }

    fun fetchSources(): String = getText("/api/m/sources.json", timeoutMs = 60000)

    fun postResult(id: String, ok: Boolean, data: Any?, errorCode: String): String {
        val body = JsonObject()
        body.addProperty("id", id)
        body.addProperty("ok", ok)
        body.addProperty("deviceId", deviceId)
        if (ok) body.add("data", GSON.toJsonTree(data)) else body.addProperty("error", errorCode)
        val conn = conn("/api/m/remote/result", method = "POST", body = GSON.toJson(body))
        try {
            val code = conn.responseCode
            val text = (if (code >= 400) conn.errorStream else conn.inputStream)?.readAllBytesCompat()?.toString(Charsets.UTF_8) ?: ""
            if (code != 200) throw IllegalStateException("HTTP $code ${text.take(160)}")
            val o = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
            val accepted = o?.get("accepted")?.let { runCatching { it.asBoolean }.getOrDefault(false) } ?: false
            if (accepted) return "accepted"
            val okv = o?.get("ok")
            return when {
                okv == null -> ""
                okv.isJsonPrimitive && okv.asJsonPrimitive.isBoolean -> if (okv.asBoolean) "ok" else "rejected"
                else -> okv.asString.lowercase()
            }
        } finally {
            conn.disconnect()
        }
    }

    fun bus(): JsonObject {
        val text = getText("/api/bus", timeoutMs = 12000)
        return JsonParser.parseString(text).asJsonObject
    }
}

class Engine(val cfgPath: File, @Volatile var cfg: Config, val dataDir: File) {
    val log = Logger(File(dataDir, "logs/fnparse.log"), cfg.logLevel)
    val st = Stats()
    val cache = Cache(File(cfg.cacheDir.ifBlank { File(dataDir, "cache").absolutePath }))
    val src = SourceStore(dataDir, log)
    val web = WebBook(this)
    /** 大屏端内置墓碑：已删书黑名单 + 定时巡逻服务端书架 */
    val tombstone = Tombstone(this, dataDir)
    lateinit var cl: ApiClient
    @Volatile var bench: BenchResult? = null
    val deviceId: String = deriveDeviceId(dataDir)
    private val running = AtomicBoolean(true)
    private val pool = Executors.newFixedThreadPool(16)
    private val inFlight = ConcurrentHashMap<String, Boolean>()
    val rt = CacheRuntime()

    /** 单本进度（大屏逐本进度条）：kind = nb 整本抓取 / md 转换上传 */
    class BookProg(val kind: String, val name: String, val key: String, @Volatile var total: Int) {
        @Volatile var done: Int = 0
        @Volatile var status: String = "running"   // running / done / fail / skip
        @Volatile var note: String = ""
        @Volatile var sizeMB: Double = 0.0
        val started: Long = nowMs()
        @Volatile var updated: Long = nowMs()
        fun touch() { updated = nowMs() }
        fun map(): Map<String, Any?> = mapOf(
            "kind" to kind, "name" to name, "key" to key, "total" to total,
            "done" to done, "status" to status, "note" to note, "sizeMB" to sizeMB,
            "started" to started, "updated" to updated,
            "percent" to (if (total > 0) (done * 100 / total).coerceIn(0, 100) else if (status == "done") 100 else 0)
        )
    }
    private val progs = ConcurrentHashMap<String, BookProg>()

    fun progBegin(kind: String, name: String, key: String, total: Int): BookProg {
        val p = BookProg(kind, name, key, total)
        progs["$kind|$key"] = p
        return p
    }

    fun progEnd(p: BookProg, status: String, note: String = "") {
        if (status == "done" && p.total > 0) p.done = p.total
        p.status = status
        if (note.isNotEmpty()) p.note = note
        p.touch()
    }

    /** 已完成/失败条目保留 30 分钟，超时自动消失 */
    fun progSnapshot(): List<Map<String, Any?>> {
        val now = nowMs()
        // 终态条目只在大屏左栏留 2 分钟就自动退场，避免旧任务长期挂在那里看着像卡住
        progs.entries.removeIf { (_, p) -> p.status != "running" && now - p.updated > 2L * 60 * 1000 }
        return progs.values
            .sortedWith(compareBy<BookProg>({ if (it.status == "running") 0 else 1 }, { -it.updated }))
            .map { it.map() }
    }

    // ---------------- 本地净化（替换）规则：data/replace.json ----------------

    class ReplaceRule(
        val name: String, private val re: Regex?, private val literal: String?,
        private val replacement: String, val enabled: Boolean = true
    ) {
        fun apply(text: String): String = when {
            !enabled -> text
            re != null -> re.replace(text, replacement)
            literal != null && literal.isNotEmpty() -> text.replace(literal, replacement)
            else -> text
        }
    }

    @Volatile var replaceRules: List<ReplaceRule> = emptyList()

    /** 从 data/replace.json 重新加载规则（Legado exportReplaceRule.json 兼容，字段宽松） */
    fun reloadReplaceStats() {
        val f = File(dataDir, "replace.json")
        replaceRules = if (f.exists() && f.isFile) runCatching {
            val arr = JsonParser.parseString(f.readText(Charsets.UTF_8)).asJsonArray
            arr.mapNotNull { el ->
                val o = runCatching { el.asJsonObject }.getOrNull() ?: return@mapNotNull null
                val name = (o.get("name") ?: o.get("ruleName"))?.let { runCatching { it.asString }.getOrNull() }.orEmpty()
                val pattern = (o.get("pattern") ?: o.get("rule"))?.let { runCatching { it.asString }.getOrNull() }.orEmpty()
                val repl = (o.get("replacement") ?: o.get("replacementText") ?: o.get("replaceText"))
                    ?.let { runCatching { it.asString }.getOrNull() }.orEmpty()
                val isRegex = o.get("isRegex")?.let { runCatching { it.asBoolean }.getOrDefault(true) } ?: true
                val enabled = o.get("isEnabled")?.let { runCatching { it.asBoolean }.getOrDefault(true) } ?: true
                if (pattern.isEmpty()) return@mapNotNull null
                if (isRegex) {
                    val re = runCatching { Regex(pattern) }.getOrNull()
                    if (re == null) { log.warn("净化规则「$name」正则无效，已跳过：$pattern"); return@mapNotNull null }
                    ReplaceRule(name, re, null, repl, enabled)
                } else ReplaceRule(name, null, pattern, repl, enabled)
            }
        }.getOrElse { e ->
            log.warn("净化规则加载失败：${e.message}")
            emptyList()
        } else emptyList()
        log.info("本地净化规则：${replaceRules.count { it.enabled }} 条生效 / 共 ${replaceRules.size} 条")
    }

    fun applyReplace(text: String): String {
        if (replaceRules.isEmpty()) return text
        var t = text
        for (r in replaceRules) t = runCatching { r.apply(t) }.getOrDefault(t)
        return t
    }

    /** 转 md 用单线程队列：整本抓完自动转，避免多本同时转把 CPU 打满 */
    private val mdPool = Executors.newSingleThreadExecutor { r ->
        Thread(r, "nb2md").apply { isDaemon = true }
    }

    /** .nb → Markdown（默认转完即上传）。API 手动调用与「整本抓完自动转」共用这条流水线。 */
    fun nb2mdJob(
        f: File,
        uploadReq: Boolean? = null,
        baseOverride: String? = null,
        apiTokenOverride: String? = null,
        uploadTokenOverride: String? = null,
        limitChapters: Int? = null,
        taskId: String = ""
    ): Map<String, Any?> {
        if (!f.exists()) return mapOf("ok" to false, "error" to "文件不存在：${f.absolutePath}")
        val book = cache.loadNBFile(f) ?: return mapOf("ok" to false, "error" to "不是有效的 .nb：${f.name}")
        // 部分上传：只转前 N 章（complete=0），tocHash 仍按完整目录算，便于服务端按 index 绑定
        val useN = if (limitChapters != null && limitChapters in 1 until book.chapters.size) limitChapters else book.chapters.size
        val partial = useN < book.chapters.size
        val srcBook = if (partial) book.copy(chapters = book.chapters.take(useN), runes = book.chapters.take(useN).sumOf { it.runes }) else book
        val mp = progBegin("md", book.name, f.absolutePath, srcBook.chapters.size)
        val md = try {
            val raw = NbMd.toMarkdown(srcBook, f.nameWithoutExtension) { done, total ->
                mp.done = done; mp.total = total; mp.touch()
            }
            applyReplace(raw)
        } catch (e: Exception) {
            progEnd(mp, "fail", "转换异常：${e.message}")
            log.error("[转md]《${book.name}》异常：${e.message}")
            return mapOf("ok" to false, "book" to book.name, "error" to "转换异常：${e.message}")
        }
        val outDir = File(cache.root, "md")
        outDir.mkdirs()
        val localName = NbMd.safeName(book.name, f.nameWithoutExtension) + if (partial) ".part$useN" else ""
        val outFile = File(outDir, localName + ".md")
        outFile.writeText(md, Charsets.UTF_8)
        // 上传名始终用书名：部分上传也是同一本书的部分内容，服务端按 index 绑定
        val upName = NbMd.safeName(book.name, f.nameWithoutExtension) + ".md"

        val doUpload = uploadReq ?: cfg.autoMdUpload
        val base = (baseOverride?.takeIf { it.isNotBlank() } ?: cfg.server).trimEnd('/')
        var upload: Map<String, Any?>? = null
        var uploadError = ""
        var bind: JsonObject? = null
        if (doUpload && base.isBlank()) {
            uploadError = "未配置服务端地址"
            log.warn("[转md]《${book.name}》已落本地，$uploadError，跳过上传")
        } else if (doUpload) {
            mp.note = "上传中…"; mp.touch()
            val apiToken = apiTokenOverride?.takeIf { it.isNotBlank() } ?: cfg.token
            val token = uploadTokenOverride?.takeIf { it.isNotBlank() }
                ?: runCatching { NbMd.fetchUploadToken(base, apiToken) }
                    .onFailure {
                        uploadError = it.message.orEmpty()
                        log.warn("取上传令牌失败：$uploadError")
                    }
                    .getOrDefault("")
            if (token.isBlank()) {
                if (uploadError.isBlank()) uploadError = "上传令牌为空（服务端未返回 uploadToken）"
                log.warn("上传令牌为空，只转不上传：${outFile.name}")
            } else {
                val extra = mutableMapOf(
                    "bookUrl" to book.bookUrl,
                    "sourceUrl" to book.source,
                    "tocHash" to NbMd.tocHash(book.chapters),
                    "complete" to if (partial) "0" else "1"
                )
                if (taskId.isNotBlank()) extra["taskId"] = taskId
                upload = runCatching { NbMd.upload(base, token, upName, md, apiToken, extra) }
                    .onFailure {
                        uploadError = it.message.orEmpty()
                        log.warn("上传 .nb→md 失败：$uploadError")
                    }
                    .getOrNull()
                if (uploadError.isBlank() && upload?.get("ok") != true)
                    uploadError = (upload?.get("error") as? String).orEmpty()
                if (uploadError.isBlank() && upload?.get("ok") != true)
                    uploadError = "上传返回 HTTP ${upload?.get("status")}"
                bind = runCatching {
                    JsonParser.parseString(upload?.get("body") as String).asJsonObject.getAsJsonObject("bind")
                }.getOrNull()
            }
        }
        val uploaded = upload?.get("ok") == true
        val bound = bind?.get("bound")?.let { runCatching { it.asBoolean }.getOrDefault(false) } == true
        val bindReason = bind?.get("reason")?.let { runCatching { it.asString }.getOrNull() }.orEmpty()
        if (uploaded && bindReason == "toc-mismatch") {
            val cur = bind?.get("currentTocHash")?.let { runCatching { it.asString }.getOrNull() }.orEmpty()
            log.warn("[转md]《${book.name}》目录不匹配（toc-mismatch），服务端 currentTocHash=$cur；不重试，等下次 TOC 任务")
        }
        // 转换本身成功即算 done；上传失败只写进备注（不让整条标记成转换失败）
        val note = when {
            uploaded && bound -> "md ${md.length / 1024}KB · 已上传·已绑目录"
            uploaded && bindReason == "toc-mismatch" -> "md ${md.length / 1024}KB · 已上传·目录不匹配"
            uploaded -> "md ${md.length / 1024}KB · 已上传"
            doUpload && uploadError.isNotBlank() -> "md ${md.length / 1024}KB · 上传失败：$uploadError"
            else -> "md ${md.length / 1024}KB · 仅本地"
        }
        progEnd(mp, "done", note)
        if (uploaded) log.info("[转md]《${book.name}》${srcBook.chapters.size} 章 ${md.length / 1024}KB → $base 已上传${if (partial) "（部分 complete=0）" else ""}${if (bound) " 已绑目录" else ""}")
        else log.info("[转md]《${book.name}》${srcBook.chapters.size} 章 ${md.length / 1024}KB → 本地 ${outFile.name}${if (doUpload) "（$note）" else ""}")
        return mapOf(
            "ok" to true, "book" to book.name, "sha1" to f.nameWithoutExtension,
            "chapters" to srcBook.chapters.size, "chars" to srcBook.runes,
            "partial" to partial, "complete" to if (partial) 0 else 1,
            "tocHash" to NbMd.tocHash(book.chapters),
            "mdPath" to outFile.absolutePath, "mdKB" to md.length / 1024,
            "serviceBase" to base, "uploaded" to uploaded, "upload" to upload,
            "bind" to bind,
            "error" to uploadError
        )
    }

    /** 整本抓完后异步自动转 md（默认转完即传），失败只记日志不影响已完成状态 */
    fun autoMd(path: String, name: String) {
        mdPool.execute {
            val r = runCatching { nb2mdJob(File(path), true) }
            if (r.isFailure) log.warn("[自动转md]《$name》失败：${r.exceptionOrNull()?.message}")
        }
    }

    /** 测试所有源：后台并发跑每个源的 search（无 search 规则则探域名），进度进 state */
    class SourceTestRuntime {
        @Volatile var running = false
        @Volatile var total = 0
        val done = java.util.concurrent.atomic.AtomicInteger(0)
        val ok = java.util.concurrent.atomic.AtomicInteger(0)
        val fail = java.util.concurrent.atomic.AtomicInteger(0)
        val skip = java.util.concurrent.atomic.AtomicInteger(0)
        @Volatile var key = ""
        @Volatile var startedAt = 0L
        @Volatile var finishedAt = 0L
        val last = ArrayList<Map<String, Any?>>()

        fun snapshot(): Map<String, Any?> = synchronized(last) {
            mapOf(
                "running" to running, "total" to total, "done" to done.get(),
                "ok" to ok.get(), "fail" to fail.get(), "skip" to skip.get(),
                "key" to key, "startedAt" to startedAt, "finishedAt" to finishedAt,
                "last" to last.toList()
            )
        }
    }

    val testAll = SourceTestRuntime()

    fun startTestAll(key: String, concurrency: Int) {
        if (testAll.running) return
        val list = src.list()
        testAll.running = true
        testAll.total = list.size
        testAll.done.set(0); testAll.ok.set(0); testAll.fail.set(0); testAll.skip.set(0)
        testAll.key = key
        testAll.startedAt = nowMs(); testAll.finishedAt = 0
        synchronized(testAll.last) { testAll.last.clear() }
        val threads = concurrency.coerceIn(1, 12)
        log.info("测试所有源开始：${list.size} 个源，并发 $threads，关键词「$key」")
        val pool = Executors.newFixedThreadPool(threads)
        pool.submit {
            try {
                val tasks = list.map { s ->
                    java.util.concurrent.Callable {
                        val t0 = nowMs()
                        var ok = false
                        var skipped = false
                        var detail = ""
                        try {
                            if (!s.searchUrl.isNullOrBlank()) {
                                val su = s.searchUrl
                                if (su.contains("@js:") || su.contains("<js") || su.contains("<JS")) {
                                    skipped = true
                                    detail = "跳过：searchUrl 为 JS 规则（需完整 JS 引擎上下文）"
                                } else {
                                    val books = web.search(s, key, 1)
                                    ok = books.isNotEmpty()
                                    detail = if (ok) "搜索命中 ${books.size} 本" else "搜索 0 结果"
                                }
                            } else {
                                val body = web.fetchText(s.bookSourceUrl)
                                ok = body.isNotBlank()
                                detail = if (ok) "域名可达 ${body.length} 字节" else "返回空"
                            }
                        } catch (e: Exception) {
                            detail = e.message ?: e.toString()
                        }
                        val ms = nowMs() - t0
                        synchronized(testAll.last) {
                            testAll.last.add(mapOf(
                                "url" to s.bookSourceUrl, "name" to s.bookSourceName,
                                "ok" to ok, "skip" to skipped, "ms" to ms, "detail" to detail.take(120)
                            ))
                            while (testAll.last.size > 40) testAll.last.removeAt(0)
                        }
                        when {
                            skipped -> testAll.skip.incrementAndGet()
                            ok -> testAll.ok.incrementAndGet()
                            else -> testAll.fail.incrementAndGet()
                        }
                        testAll.done.incrementAndGet()
                        null
                    }
                }
                pool.invokeAll(tasks)
            } catch (e: Exception) {
                log.warn("测试所有源异常：${e.message}")
            } finally {
                pool.shutdown()
                testAll.running = false
                testAll.finishedAt = nowMs()
                log.info("测试所有源完成：${testAll.done.get()}/${testAll.total}，通过 ${testAll.ok.get()}，失败 ${testAll.fail.get()}，跳过 ${testAll.skip.get()}")
            }
        }
    }

    data class CacheRuntime(
        @Volatile var fullOk: Int = 0, @Volatile var fullSkip: Int = 0, @Volatile var fullFail: Int = 0,
        @Volatile var busy: Boolean = false, @Volatile var lastBook: String = "",
        @Volatile var lastNote: String = "", @Volatile var lastMs: Long = 0, @Volatile var lastCh: Int = 0,
        @Volatile var fullDone: Int = 0, @Volatile var fullTotal: Int = 0, @Volatile var resumed: Int = 0
    ) {
        fun toMap(): Map<String, Any?> = mapOf(
            "fullOk" to fullOk, "fullSkip" to fullSkip, "fullFail" to fullFail, "busy" to busy,
            "lastBook" to lastBook, "lastNote" to lastNote, "lastMs" to lastMs, "lastChapters" to lastCh,
            "fullDone" to fullDone, "fullTotal" to fullTotal, "resumed" to resumed
        )
    }

    fun start() {
        log.info("FnParse-Win64 $VERSION 启动：server=${cfg.server} device=$deviceId listener=${cfg.listener}")
        log.info("开关：TRE=${cfg.toggles.tre} TOC=${cfg.toggles.toc} 解析桥=${cfg.toggles.bridge} 自动同步书源=${cfg.toggles.autoSource}")
        cache.ensure()
        reloadReplaceStats()
        cl = ApiClient({ cfg }, deviceId, log)

        if (cfg.autoTune) {
            log.info("性能基准开始（预算 ${cfg.benchMs} ms，核数 ${Runtime.getRuntime().availableProcessors()}）…")
            val br = runBench(cfg.benchMs, log)
            bench = br
            if (br.workers != cfg.workers) {
                cfg.workers = br.workers
                saveConfig(cfgPath, cfg)
            }
            log.info("线程池：procs=${br.maxProcs} workers=${cfg.workers}")
        }
        val q = cache.nbStats(cfg.cacheQuotaGB)
        log.info("整本缓存池：${q.count} 本 / %.2f GB（上限 ${q.quotaGB} GB），整本抓取=${cfg.fullFetch}".format(q.bytes / 1073741824.0))
        if (cfg.token.isBlank()) log.warn("未配置访问令牌（Token）：领取任务会被服务端拒绝")

        if (cfg.toggles.autoSource) {
            Thread { syncSources() }.apply { isDaemon = true; start() }
        }
        val poller = Thread { pollLoop() }.apply { isDaemon = true; name = "poll"; start() }
        Thread { ticker() }.apply { isDaemon = true; name = "ticker"; start() }
        // 墓碑巡逻：默认每 60 秒拉一次服务端书架，命中黑名单就删
        log.info("墓碑：${tombstone.list().size} 条，巡逻=${if (tombstone.enabled) "开" else "关"}，间隔 ${tombstone.intervalSec}s")
        tombstone.start()
    }

    fun stop() {
        running.set(false)
        pool.shutdownNow()
        log.info("引擎已停止")
    }

    fun syncSources() {
        if (cfg.server.isBlank() || cfg.token.isBlank()) { log.debug("未配置服务端/令牌，跳过书源同步"); return }
        runCatching { src.sync(cl) }
            .onSuccess { log.info("书源已同步：$it 条（来自 ${cfg.server}/api/m/sources.json，自定义 ${src.customCount()} 条）") }
            .onFailure { warnThrottled("sources", "书源同步失败（沿用本地缓存 ${src.count()} 条）：${it.message}", 300_000) }
    }

    // 同类失败节流：短时间内反复失败只留一条，避免大屏日志被刷满
    private val warnGate = mutableMapOf<String, Long>()
    private fun warnThrottled(key: String, msg: String, winMs: Long = 120_000) {
        val now = System.currentTimeMillis()
        if (now - (warnGate[key] ?: 0L) >= winMs) {
            warnGate[key] = now
            log.warn(msg)
        }
    }

    // 同类型任务失败聚合：60 秒内同类只记一条，并带上累计次数
    private val errGate = mutableMapOf<String, Long>()
    private val errCount = mutableMapOf<String, Int>()

    /** 把长错误归成类别，用于聚合：HTTP 状态、超时、证书、规则不兼容、源配置 */
    private fun classifyErr(msg: String): String = when {
        msg.startsWith("HTTP ") -> "HTTP"
        msg.contains("timed out", true) || msg.contains("Connect ", true) -> "网络超时"
        msg.contains("certificate", true) || msg.contains("PKIX", true) -> "证书"
        msg.contains("Could not parse", true) || msg.contains("json string", true) -> "规则不兼容"
        msg.contains("未配置", true) || msg.contains("未找到", true) -> "源配置"
        msg.contains("Index ", true) -> "数据越界"
        else -> msg.substringBefore('（').take(14)
    }

    /** URL 里的 %E9%BB%99 之类还原成中文，日志按真实地址显示 */
    private fun decodePct(s: String): String =
        Regex("(?:%[0-9A-Fa-f]{2})+").replace(s) { m ->
            runCatching { java.net.URLDecoder.decode(m.value, "UTF-8") }.getOrDefault(m.value)
        }

    private fun errThrottled(key: String, msg: String, winMs: Long = 30_000) {
        val n = (errCount[key] ?: 0) + 1
        errCount[key] = n
        val now = System.currentTimeMillis()
        if (now - (errGate[key] ?: 0L) >= winMs) {
            errGate[key] = now
            val suffix = if (n > 1) "（同类累计 $n 次）" else ""
            log.error(msg + suffix)
            errCount[key] = 0
        }
        if (errGate.size > 500) errGate.clear()
        if (errCount.size > 500) errCount.clear()
    }

    private fun pollerBackoff(): Long {
        return 2000
    }

    private fun pollLoop() {
        var backoff = 0L
        while (running.get()) {
            if (cfg.server.isBlank() || cfg.token.isBlank()) { Thread.sleep(10000); continue }
            try {
                val wait = cfg.pollWait
                val text = cl.pending(wait, cfg.workers, cfg.supports())
                st.serverOK = true
                st.serverAuth = ""
                val o = JsonParser.parseString(text).asJsonObject
                st.serverPending = o.get("pending")?.let { runCatching { it.asInt }.getOrDefault(0) } ?: 0
                val jobs = o.getAsJsonArray("jobs")
                backoff = 0
                if (jobs != null && jobs.size() > 0) {
                    for (el in jobs) {
                        val j = el.asJsonObject
                        dispatch(j)
                    }
                    Thread.sleep(300)
                }
            } catch (e: Exception) {
                st.serverOK = false
                st.pollErrors++
                st.serverAuth = authStateOf(e)
                backoff = if (backoff == 0L) 2000 else (backoff * 2).coerceAtMost(60000)
                warnThrottled("claim", "领取任务失败：${e.message}", 120_000)
                Thread.sleep(backoff)
            }
        }
    }

    private fun dispatch(job: JsonObject) {
        val id = job.get("id")?.asString ?: return
        val type = job.get("type")?.asString ?: ""
        if (!cfg.allowed(type)) {
            log.info("开关关闭/不支持：拒绝任务 $id type=$type，回传 unsupported")
            st.skip(type, "unsupported")
            pool.execute { runCatching { cl.postResult(id, false, null, "unsupported") } }
            return
        }
        if (inFlight.putIfAbsent(id, true) != null) return
        st.inflight = inFlight.size
        pool.execute { handle(id, type, job) }
    }

    private fun handle(id: String, type: String, job: JsonObject) {
        val t0 = nowMs()
        val name0 = job.getAsJsonObject("payload")?.get("name")?.asString
            ?: job.getAsJsonObject("payload")?.get("key")?.asString ?: ""
        log.debug("开始任务 $id type=$type")
        var data: Any? = null
        var err: Exception? = null
        var name = name0
        try {
            val r = runJob(type, job.getAsJsonObject("payload"))
            data = r.first
            if (r.second.isNotBlank()) name = r.second
        } catch (e: Exception) {
            err = e
        }
        val status = try {
            if (err == null) cl.postResult(id, true, data, "")
            else {
                val code = errorCode(err!!)
                val em = decodePct((err.message ?: "").replace('\n', ' ')).take(200)
                val kw = if (name0.isBlank()) "" else "「$name0」"
                errThrottled("$type|" + classifyErr(em), "任务失败 type=$type$kw：$em（回传 $code）", 60_000)
                cl.postResult(id, false, null, code)
            }
        } catch (e: Exception) {
            log.warn("结果回传失败 $id：${e.message}")
            ""
        }
        val ms = nowMs() - t0
        st.finish(type, name, err == null, ms, if (err != null) errorCode(err) else status)
        inFlight.remove(id)
        st.inflight = inFlight.size
        log.info("任务结束 $id ok=${err == null} 用时 $ms ms")
    }

    fun runJob(type: String, p: JsonObject?): Pair<Any?, String> {
        if (p == null) throw IllegalStateException("payload 为空")
        val sourceUrl = p.get("source")?.asString ?: ""
        return when (type) {
            "cover", "intro", "bookinfo" -> {
                val bookUrl = p.get("bookUrl")?.asString ?: ""
                val name = p.get("name")?.asString ?: ""
                mediaOut(type, bookUrl, sourceUrl, name) to name
            }
            "toc" -> {
                val bookUrl = p.get("bookUrl")?.asString ?: ""
                val tocUrl = p.get("tocUrl")?.asString ?: ""
                val name = p.get("name")?.asString ?: ""
                var srcMain = runCatching { requireSource(sourceUrl) }.getOrNull()
                    ?: this.src.find(bookUrl)
                    ?: throw IllegalStateException("未找到书源：${sourceUrl.ifBlank { "payload.source 为空，bookUrl（$bookUrl）也匹配不到书源" }}")
                var chapters: List<Chapter> = emptyList()
                var hit = false
                var firstErr: Throwable? = null
                runCatching { web.toc(srcMain, bookUrl, tocUrl, name) }
                    .onSuccess { chapters = it.first; hit = it.second }
                    .onFailure { firstErr = it }
                // 换源/换域名后 book.source 与 bookUrl 可能不同源，主源规则必然不命中：
                // 按 bookUrl 的域名再找一次源兜底，别让 TOC 直接判失败
                if (chapters.isEmpty()) {
                    val alt = runCatching { this.src.find(bookUrl) }.getOrNull()
                    if (alt != null && alt.bookSourceUrl != srcMain.bookSourceUrl) {
                        val second = runCatching { web.toc(alt, bookUrl, tocUrl, name) }.getOrNull()
                        if (!second?.first.isNullOrEmpty()) {
                            log.info("[toc]《$name》主源「${srcMain.bookSourceName}」未命中，按 bookUrl 改用「${alt.bookSourceName}」成功")
                            chapters = second!!.first
                            hit = second.second
                            srcMain = alt
                        } else {
                            log.info("[toc]《$name》主源「${srcMain.bookSourceName}」与兜底源「${alt.bookSourceName}」都没命中")
                        }
                    }
                }
                if (chapters.isEmpty()) throw (firstErr ?: IllegalStateException("目录规则未命中（${srcMain.bookSourceName}）"))
                afterToc(srcMain, bookUrl, name, chapters, tocUrl)
                mapOf(
                    "chapters" to chapters.map { mapOf("title" to it.title, "url" to it.url) },
                    "normalized" to true, "ruleHit" to hit, "total" to chapters.size
                ) to name
            }
            "content" -> {
                val chapterUrl = p.get("chapterUrl")?.asString ?: ""
                val bookUrl = p.get("bookUrl")?.asString ?: ""
                val title = p.get("title")?.asString ?: ""
                val src = runCatching { requireSource(sourceUrl) }.getOrNull()
                    ?: this.src.find(chapterUrl) ?: this.src.find(bookUrl)
                    ?: throw IllegalStateException("未找到书源：${sourceUrl.ifBlank { "payload.source 为空，chapterUrl 也匹配不到书源" }}")
                val res = web.content(src, chapterUrl, bookUrl, title)
                mapOf(
                    "title" to res.title, "paragraphs" to res.paragraphs,
                    "normalized" to true, "ruleHit" to res.ruleHit, "pages" to 1
                ) to res.title
            }
            "search" -> {
                val key = p.get("key")?.asString ?: ""
                if (sourceUrl.isBlank()) throw IllegalStateException("任务缺少书源地址（payload.source 为空）")
                val src = requireSource(sourceUrl)
                val books = web.search(src, key)
                mapOf("books" to books, "normalized" to true, "total" to books.size) to key
            }
            "ebook-parse" -> {
                val r = TreClient.submit(this, p)
                if (r["ok"] == false) throw IllegalStateException(r["error"]?.toString() ?: "TRE 接单失败")
                r to (p.get("name")?.asString ?: "")
            }
            "ebook-chapter" -> ebookChapter(p)
            else -> throw IllegalStateException("不支持的任务类型：$type")
        }
    }

    private fun requireSource(url: String): BookSource =
        src.find(url) ?: throw IllegalStateException("未找到书源：$url")

    // ---------------- 电子书解析桥（软总线 ebook-parse / ebook-chapter） ----------------

    private val parsedCache = ConcurrentHashMap<String, TreParsed>()

    /** 下载服务端电子书源文件并缓存到 cacheDir/ebook-src，同一 sha1 只下一次 */
    private fun ebookSource(sha1: String, format: String, p: JsonObject): File {
        val base = (p.get("serviceBase")?.asString?.takeIf { it.isNotBlank() } ?: cfg.server).trimEnd('/')
        val token = p.get("token")?.asString?.takeIf { it.isNotBlank() } ?: cfg.token
        val ext = TreEbook.extFor(format)
        val dest = File(cfg.cacheDir, "ebook-src/$sha1$ext")
        if (dest.exists() && dest.length() > 0) return dest
        val rawUrl = p.get("fileUrl")?.asString?.takeIf { it.isNotBlank() } ?: "/api/m/ebook/file/$sha1"
        val url = if (rawUrl.startsWith("http")) rawUrl else base + rawUrl
        dest.parentFile?.mkdirs()
        log.info("ebook 源下载 $sha1（$format）← $url")
        val t0 = nowMs()
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15000
        c.readTimeout = 600000
        if (token.isNotBlank()) c.setRequestProperty("X-Api-Token", token)
        val code = c.responseCode
        if (code !in 200..299) throw IllegalStateException("下载失败 HTTP $code")
        val tmp = File(dest.parentFile, dest.name + ".tmp")
        c.inputStream.use { i -> java.io.FileOutputStream(tmp).use { o -> i.copyTo(o, 256 * 1024) } }
        c.disconnect()
        if (dest.exists()) dest.delete()
        if (!tmp.renameTo(dest)) throw IllegalStateException("源文件落盘失败 ${dest.absolutePath}")
        log.info("ebook 源就绪 ${dest.name} ${dest.length() / 1048576.0} MB，用时 ${nowMs() - t0} ms")
        return dest
    }

    private fun ebookParsed(sha1: String, format: String, name: String, p: JsonObject): TreParsed {
        parsedCache[sha1]?.let { return it }
        val f = ebookSource(sha1, format, p)
        val parsed = TreEbook.parse(f, format, name)
        if (parsed.chapters.isEmpty()) throw IllegalStateException("解析不出章节")
        if (parsedCache.size >= 3) parsedCache.clear()
        parsedCache[sha1] = parsed
        log.info("ebook 已解析 $sha1 章=${parsed.chapters.size} 字=${parsed.chars}")
        return parsed
    }

    /** ebook-chapter：服务端缺章时按 index 要这一章，回 {title, paragraphs[{k,t}]} */
    private fun ebookChapter(p: JsonObject): Pair<Any?, String> {
        val sha1 = p.get("sha1")?.asString?.lowercase().orEmpty()
        if (!Regex("^[0-9a-f]{40}$").matches(sha1)) throw IllegalStateException("sha1 不合法")
        val index = p.get("index")?.asInt ?: -1
        if (index < 0) throw IllegalStateException("index 不合法")
        val format = p.get("format")?.asString?.lowercase()?.takeIf { it.isNotBlank() } ?: "md"
        val name = p.get("name")?.asString?.takeIf { it.isNotBlank() } ?: sha1.take(8)
        val parsed = ebookParsed(sha1, format, name, p)
        val ch = parsed.chapters.getOrNull(index)
            ?: throw IllegalStateException("章节越界 index=$index / 共 ${parsed.chapters.size} 章")
        val data = mapOf(
            "index" to index,
            "title" to ch.title,
            "paragraphs" to ch.blocks.map { mapOf("k" to it.k, "t" to it.t) }
        )
        log.info("ebook-chapter $sha1[$index]《${ch.title}》段=${ch.blocks.size}")
        return data to ch.title
    }

    private fun mediaOut(type: String, bookUrl: String, sourceUrl: String, name: String): Map<String, Any?> {
        if (!bookUrl.startsWith("http://") && !bookUrl.startsWith("https://")) {
            throw IllegalStateException("bookUrl 必须是 http/https 地址")
        }
        val bs = if (sourceUrl.isNotBlank()) src.find(sourceUrl) else null
        var info = runCatching { web.bookInfo(bs ?: BookSource(), bookUrl) }.getOrNull() ?: emptyMap()
        if ((info["coverUrl"] as? String).isNullOrBlank() && (info["intro"] as? String).isNullOrBlank()) {
            info = fallbackMeta(bookUrl)
        }
        return when (type) {
            "cover" -> {
                val c = info["coverUrl"] as? String ?: ""
                if (c.isBlank()) throw IllegalStateException("详情页没有可用封面") else mapOf("coverUrl" to c)
            }
            "intro" -> {
                if ((info["intro"] as? String).isNullOrBlank() && (info["author"] as? String).isNullOrBlank())
                    throw IllegalStateException("详情页没有简介")
                info.filterValues { !it.toString().isBlank() }
            }
            else -> {
                if ((info["intro"] as? String).isNullOrBlank() && (info["coverUrl"] as? String).isNullOrBlank() &&
                    (info["author"] as? String).isNullOrBlank())
                    throw IllegalStateException("详情页没有可提取的书籍信息")
                info.filterValues { !it.toString().isBlank() }
            }
        }
    }

    private fun fallbackMeta(bookUrl: String): Map<String, Any?> {
        val pg = runCatching { Fetcher(log).fetch(bookUrl) }.getOrNull() ?: return emptyMap()
        val doc = org.jsoup.Jsoup.parse(pg.html, pg.url)
        fun m(sel: String, attr: String): String = doc.selectFirst(sel)?.attr(attr) ?: ""
        val intro = m("meta[name=description]", "content").ifBlank { m("meta[property=og:description]", "content") }
        val cover = m("meta[property=og:image]", "content")
        return mapOf(
            "name" to (m("meta[property=og:title]", "content").ifBlank { doc.title() }),
            "author" to m("meta[name=author]", "content"),
            "intro" to intro, "coverUrl" to cover
        )
    }

    // ---- 目录通过后的整本缓存（.nb，配额 32GB；分批落盘 + 断点续抓） ----
    fun afterToc(src: BookSource, bookUrl: String, name: String, chapters: List<Chapter>, tocUrl: String = "") {
        if (!cfg.fullFetch || !cfg.toggles.toc || chapters.isEmpty()) return
        // 同一本书只允许一个整本任务，重复 toc 直接跳过（避免重复抓取与断点文件并发写）
        if (fullRunning.putIfAbsent(bookUrl, true) != null) {
            log.debug("[整本] 《$name》已在抓取中，跳过重复触发")
            return
        }
        // 已有同章节数的 .nb 也跳过
        val existing = runCatching { cache.loadNB(bookUrl) }.getOrNull()
        if (existing != null && existing.chapters.size == chapters.size) {
            fullRunning.remove(bookUrl)
            log.info("[整本] 《$name》已有 .nb（${existing.chapters.size} 章），跳过重复抓取")
            return
        }
        pool.execute full@{
            rt.busy = true; rt.lastBook = name; rt.lastNote = "校验目录…"
            rt.fullDone = 0; rt.fullTotal = chapters.size; rt.resumed = 0
            val bp = progBegin("nb", name, bookUrl, chapters.size)
            val t0 = nowMs()
            try {
                val ir = checkTocIntegrity(chapters)
                log.info("[整本] 《$name》开始：目录 ${chapters.size} 章，完整性 ok=${ir.ok} ${ir.issues}")
                if (!ir.ok) { rt.fullSkip++; rt.lastNote = "目录不可信：${ir.issues}"; progEnd(bp, "skip", rt.lastNote); return@full }
                // 不再对章节数设硬上限：大部头（3000+ 章）照常整本抓取，靠断点分批落盘
                if (chapters.size > 3000) {
                    log.warn("[整本] 《$name》目录 ${chapters.size} 章（大部头），照常规流程抓取，不设上限")
                }
                rt.lastNote = "抽查正文…"
                bp.note = "抽查正文…"; bp.touch()
                log.info("[整本] 抽查正文完整性（6 章）…")
                val sr = sampleContent(this, src, bookUrl, chapters)
                log.info("[整本] 抽查：ok=${sr.ok} 异常=${sr.bad}/${sr.checked} 中位字数=${sr.medianRunes} 最短=${sr.shortest} ${sr.badTitles}")
                if (!sr.ok) { rt.fullSkip++; rt.lastNote = "正文抽查不合格（${sr.bad}/${sr.checked}）"; progEnd(bp, "skip", rt.lastNote); return@full }

                // 断点：读取上次分批落的章节，按 url 去重
                val partFile = cache.partPath(bookUrl)
                cache.writePartMeta(partFile, src.bookSourceUrl, bookUrl, name, tocUrl)
                val cached = cache.loadPart(partFile)
                if (cached.isNotEmpty()) {
                    log.info("[整本] 《$name》断点续抓：断点内已有 ${cached.size}/${chapters.size} 章（%.1f MB）"
                        .format(partFile.length() / 1048576.0))
                }
                rt.resumed = cached.size
                val got = ConcurrentHashMap<String, NbChapter>(chapters.size)
                chapters.forEach { c -> cached[c.url]?.let { got[c.url] = it } }
                val todo = chapters.filter { !got.containsKey(it.url) }
                rt.fullDone = got.size
                bp.done = got.size; bp.note = "抓取正文…"; bp.touch()
                if (todo.isEmpty()) log.info("[整本] 《$name》全部章节已在断点文件中，直接收尾")

                val failCount = AtomicInteger(0)
                val doneCount = AtomicInteger(got.size)
                val abort = AtomicBoolean(false)
                val workers = cfg.fullWorkers.coerceIn(1, 8)
                if (todo.isNotEmpty()) {
                    log.info("[整本] 《$name》抓取 ${todo.size} 章，并发 $workers，每 200 章落盘一次")
                    val latch = CountDownLatch(todo.size)
                    val ex = Executors.newFixedThreadPool(workers) { r ->
                        Thread(r, "full-fetch").apply { isDaemon = true }
                    }
                    for (c in todo) {
                        ex.execute {
                            try {
                                if (abort.get()) { failCount.incrementAndGet(); return@execute }
                                val r = runCatching { web.content(src, c.url, bookUrl, c.title) }.getOrNull()
                                if (r == null || r.paragraphs.isEmpty()) {
                                    failCount.incrementAndGet()
                                } else {
                                    val nb = NbChapter(c.title, c.url, r.paragraphs, r.paragraphs.sumOf { it.length })
                                    got[c.url] = nb
                                    cache.appendPart(partFile, nb)
                                }
                            } catch (e: Exception) {
                                failCount.incrementAndGet()
                            } finally {
                                val d = doneCount.incrementAndGet()
                                rt.fullDone = d
                                bp.done = d; bp.touch()
                                val f = failCount.get()
                                if (d % 200 == 0 || d == chapters.size) {
                                    rt.lastNote = "抓取 $d/${chapters.size} 失败 $f"
                                    log.info("[整本] 《$name》进度 $d/${chapters.size}（失败 $f，断点 %.1fMB）"
                                        .format(partFile.length() / 1048576.0))
                                }
                                // 早停：已试过 ≥100 章且失败超过 1/3，判定站点封禁/规则失效
                                if (d >= 100 && !abort.get() && f * 3 > d) {
                                    abort.set(true)
                                    log.error("[整本] 《$name》提前中止：$d 章内失败 $f 章（>1/3），保留断点稍后续抓")
                                }
                                latch.countDown()
                            }
                        }
                    }
                    latch.await()
                    ex.shutdown()
                    ex.awaitTermination(5, TimeUnit.SECONDS)
                }

                val chs = ArrayList<NbChapter>(chapters.size)
                var missing = 0
                for (c in chapters) {
                    val nb = got[c.url]
                    if (nb == null) missing++ else chs.add(nb)
                }
                if (missing * 20 > chapters.size) {
                    rt.fullFail++
                    rt.lastNote = "缺 $missing/${chapters.size} 章（>5%）"
                    failPart(partFile, name, rt.lastNote)
                    progEnd(bp, "fail", rt.lastNote)
                    log.error("[整本] 《$name》未完成：缺 $missing/${chapters.size} 章，断点 ${partFile.absolutePath}")
                    return@full
                }
                val runes = chs.sumOf { it.runes }
                val book = NbBook(name, src.bookSourceUrl, bookUrl, nowMs(), chs, runes, ir, sr)
                val (path, size) = cache.saveNB(book, cfg.cacheQuotaGB) // 成功后自动删断点
                val stt = cache.nbStats(cfg.cacheQuotaGB)
                val ms = nowMs() - t0
                rt.fullOk++
                rt.lastNote = "已缓存 ${chs.size} 章 %.1fMB".format(size / 1048576.0)
                rt.lastMs = ms; rt.lastCh = chs.size
                rt.fullDone = chapters.size
                bp.sizeMB = size / 1048576.0
                progEnd(bp, "done", "已缓存 ${chs.size} 章 %.1fMB".format(size / 1048576.0))
                st.finish("nb", name, true, ms, "整本缓存", "cache")
                log.info("[整本] 《$name》完成：${chs.size} 章 / $runes 字 / %.1f MB → $path（池 ${stt.count} 本 %.1fGB/${stt.quotaGB}GB 淘汰 ${stt.evicted}）"
                    .format(size / 1048576.0, stt.bytes / 1073741824.0))
                // 下完即转：自动转 md（默认转完即上传），排队执行不占抓取线程
                if (cfg.autoNb2Md) autoMd(path, name)
            } catch (e: Exception) {
                rt.fullFail++
                rt.lastNote = "整本异常：${e.message}"
                runCatching { failPart(cache.partPath(bookUrl), name, rt.lastNote) }
                progEnd(bp, "fail", rt.lastNote)
                log.error("[整本] 《$name》异常：${e.message}")
            } finally {
                rt.busy = false
                rt.fullDone = 0; rt.fullTotal = 0
                if (bp.status == "running") progEnd(bp, "done", rt.lastNote)
                fullRunning.remove(bookUrl)
            }
        }
    }

    private fun ticker() {
        var sec = 0
        var busAt = 0
        while (running.get()) {
            Thread.sleep(1000)
            sec++
            st.tick()
            if (sec % 5 == 0 && cl.deviceId != null) refreshBus()
            if (sec % 10 == 0 && cfg.toggles.autoSource && sec - busAt > 0) {
                if (nowMs() - src.syncedAt > 10L * 60 * 1000) { busAt = sec; syncSources() }
            }
            if (sec == 15 || sec % 60 == 0) runCatching { resumePending() }.onFailure { log.warn("自动续抓检查失败：${it.message}") }
        }
    }

    private val resumeAt = ConcurrentHashMap<String, Long>()
    private val fullRunning = ConcurrentHashMap<String, Boolean>()

    /** 同一断点连续失败多少次后放弃（删断点、不再自动续抓），防止一本抓不全的书把队列卡死 */
    private val PART_MAX_TRIES = 3

    /** 记录一次整本未完成；达到上限就删断点并放弃 */
    private fun failPart(part: File, name: String, why: String) {
        val n = cache.bumpPartTries(part)
        if (n >= PART_MAX_TRIES) {
            runCatching { part.delete() }
            cache.dropPartMeta(part)
            rt.lastNote = "$why；已连续失败 $n 次，放弃并删除断点"
            log.error("[整本] 《$name》放弃：连续 $n 次未完成（$why），断点已删除，不再自动续抓")
        } else {
            rt.lastNote = "$why；第 $n/$PART_MAX_TRIES 次，保留断点待续抓"
            log.warn("[整本] 《$name》保留断点待续抓（第 $n/$PART_MAX_TRIES 次）：$why")
        }
    }

    /** 启动后扫描 nb 下的 .nb.part：有元数据的断点自动重跑 toc 继续抓 */
    private fun resumePending() {
        if (!cfg.fullFetch || !cfg.toggles.toc || rt.busy) return
        val parts = cache.listParts()
        if (parts.isEmpty()) return
        for (p in parts) {
            val meta = cache.readPartMeta(p) ?: continue
            val source = meta["source"] ?: ""
            val bookUrl = meta["bookUrl"] ?: ""
            val name = meta["name"] ?: ""
            val tocUrl = meta["tocUrl"] ?: ""
            if (source.isBlank() || bookUrl.isBlank()) continue
            // 连续失败到上限的死断点直接清掉，避免每 5 分钟重试一次永远卡住
            val tries = meta["tries"]?.toIntOrNull() ?: 0
            if (tries >= PART_MAX_TRIES) {
                runCatching { p.delete() }
                cache.dropPartMeta(p)
                resumeAt.remove(p.name)
                log.error("[整本] 《$name》断点已连续失败 $tries 次，放弃并删除（${p.name}）")
                continue
            }
            // 最近 90 秒还在写的断点先放过（可能在别的实例里跑着）
            if (nowMs() - p.lastModified() < 15_000L) continue
            if (nowMs() - (resumeAt[p.name] ?: 0L) < 5L * 60 * 1000) continue
            val bs = src.find(source) ?: continue
            resumeAt[p.name] = nowMs()
            log.info("[整本] 发现未完成断点《$name》（%.1f MB），自动续抓".format(p.length() / 1048576.0))
            runCatching { web.toc(bs, bookUrl, tocUrl, name) }.onSuccess { (chs, _) ->
                if (chs.isNotEmpty()) afterToc(bs, bookUrl, name, chs, tocUrl)
            }.onFailure { log.warn("[整本] 续抓取目录失败《$name》：${it.message}") }
            return
        }
    }

    private fun refreshBus() {
        runCatching { cl.bus() }.onSuccess { b ->
            val devices = b.getAsJsonArray("devices")?.mapNotNull { el ->
                val d = el.asJsonObject
                mapOf(
                    "id" to (d.get("id")?.asString ?: ""), "name" to (d.get("name")?.asString ?: ""),
                    "online" to (d.get("online")?.let { runCatching { it.asBoolean }.getOrDefault(false) } ?: false),
                    "score" to d.get("score"), "handled" to d.get("handled"), "inflight" to d.get("inflight"),
                    "model" to (d.get("model")?.asString ?: ""), "ver" to (d.get("ver")?.asString ?: ""),
                    "class" to (d.get("class")?.asString ?: "")
                )
            } ?: emptyList()
            st.devices = devices
            st.serverPending = b.get("pending")?.let { runCatching { it.asInt }.getOrDefault(0) } ?: 0
            st.serverOK = true
            st.serverAuth = ""
        }.onFailure {
            st.serverOK = false
            val a = authStateOf(it)
            if (a.isNotEmpty()) st.serverAuth = a
        }
    }
}

/** 4.0.3 门禁失败归类：401 + 局域网 → lanOnly；401 其它 → needLogin */
fun authStateOf(err: Throwable): String {
    val msg = err.message ?: ""
    return when {
        msg.contains("仅允许局域网") -> "lanOnly"
        msg.contains("HTTP 401") -> "needLogin"
        else -> ""
    }
}

fun errorCode(err: Throwable): String {
    val msg = err.message ?: ""
    return when {
        msg.contains("HTTP") -> "fetch"
        msg.contains("下载") || msg.contains("404") -> "download"
        msg.contains("上传") -> "upload"
        msg.contains("为空") || msg.contains("未命中") || msg.contains("没有") -> "not-found"
        msg.contains("unsupported") || msg.contains("暂未实现") -> "unsupported"
        msg.contains("payload") -> "corrupt"
        else -> "io"
    }
}

/** 软总线设备标识里带上 TRE 解析端点，服务端 /api/bus 可据此识别这台设备提供网络解析能力。 */
fun treModel(c: Config): String {
    val port = c.listener.substringAfterLast(':', "8790")
    val ips = runCatching {
        java.net.NetworkInterface.getNetworkInterfaces().toList()
            .filter { nic -> nic.isUp && !nic.isLoopback }
            .flatMap { nic -> nic.inetAddresses.toList() }
            .filterIsInstance<java.net.Inet4Address>()
            .filter { !it.isLoopbackAddress && !it.isLinkLocalAddress }
            .mapNotNull { it.hostAddress }
    }.getOrDefault(emptyList())
    val serverHost = runCatching { java.net.URI(c.server).host }.getOrNull() ?: ""
    val preferred = if (serverHost.isEmpty()) null else ips.firstOrNull {
        it.substringBeforeLast('.') == serverHost.substringBeforeLast('.')
    }
    val ip = preferred ?: ips.firstOrNull() ?: "127.0.0.1"
    return "windows/tre@$ip:$port"
}

fun deriveDeviceId(dataDir: File): String {
    val existing = File(dataDir, "device.id")
    if (existing.exists()) {
        val t = existing.readText().trim()
        if (t.isNotEmpty()) return t
    }
    val host = runCatching { java.net.InetAddress.getLocalHost().hostName }.getOrNull() ?: "windows"
    var mac = ""
    runCatching {
        val nics = java.net.NetworkInterface.getNetworkInterfaces().toList()
        val nic = nics.firstOrNull { !it.isLoopback && it.hardwareAddress != null }
        mac = nic?.hardwareAddress?.joinToString("") { "%02x".format(it) } ?: ""
    }
    val seed = "$host|$mac"
    val osName = (System.getProperty("os.name") ?: "").lowercase()
    val prefix = when {
        osName.contains("linux") -> "lnx-"
        osName.contains("mac") -> "mac-"
        else -> "win-"
    }
    val id = prefix + sha1("fnparse-win:$seed").take(10)
    dataDir.mkdirs()
    existing.writeText(id)
    return id
}


