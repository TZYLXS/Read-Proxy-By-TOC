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
            "model" to "windows",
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
    lateinit var cl: ApiClient
    @Volatile var bench: BenchResult? = null
    val deviceId: String = deriveDeviceId(dataDir)
    private val running = AtomicBoolean(true)
    private val pool = Executors.newFixedThreadPool(16)
    private val inFlight = ConcurrentHashMap<String, Boolean>()
    val rt = CacheRuntime()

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
            .onFailure { log.warn("书源同步失败（沿用本地缓存 ${src.count()} 条）：${it.message}") }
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
                backoff = if (backoff == 0L) 2000 else (backoff * 2).coerceAtMost(60000)
                log.warn("领取任务失败：${e.message}")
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
        log.info("开始任务 $id type=$type")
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
                log.error("任务失败 $id type=$type：${err.message}（回传 $code）")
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
                val src = requireSource(sourceUrl)
                val (chapters, hit) = web.toc(src, bookUrl, tocUrl, name)
                afterToc(src, bookUrl, name, chapters, tocUrl)
                mapOf(
                    "chapters" to chapters.map { mapOf("title" to it.title, "url" to it.url) },
                    "normalized" to true, "ruleHit" to hit, "total" to chapters.size
                ) to name
            }
            "content" -> {
                val chapterUrl = p.get("chapterUrl")?.asString ?: ""
                val bookUrl = p.get("bookUrl")?.asString ?: ""
                val title = p.get("title")?.asString ?: ""
                val src = requireSource(sourceUrl)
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
            "ebook-parse", "ebook-chapter" ->
                throw IllegalStateException("Kotlin 引擎暂未实现 $type（解析桥分片），回传 unsupported")
            else -> throw IllegalStateException("不支持的任务类型：$type")
        }
    }

    private fun requireSource(url: String): BookSource =
        src.find(url) ?: throw IllegalStateException("未找到书源：$url")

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
        pool.execute {
            rt.busy = true; rt.lastBook = name; rt.lastNote = "校验目录…"
            rt.fullDone = 0; rt.fullTotal = chapters.size; rt.resumed = 0
            val t0 = nowMs()
            try {
                val ir = checkTocIntegrity(chapters)
                log.info("[整本] 《$name》开始：目录 ${chapters.size} 章，完整性 ok=${ir.ok} ${ir.issues}")
                if (!ir.ok) { rt.fullSkip++; rt.lastNote = "目录不可信：${ir.issues}"; return@execute }
                if (chapters.size > 3000) {
                    rt.fullSkip++; rt.lastNote = "章节数 ${chapters.size} 超上限 3000"; return@execute
                }
                rt.lastNote = "抽查正文…"
                log.info("[整本] 抽查正文完整性（6 章）…")
                val sr = sampleContent(this, src, bookUrl, chapters)
                log.info("[整本] 抽查：ok=${sr.ok} 异常=${sr.bad}/${sr.checked} 中位字数=${sr.medianRunes} 最短=${sr.shortest} ${sr.badTitles}")
                if (!sr.ok) { rt.fullSkip++; rt.lastNote = "正文抽查不合格（${sr.bad}/${sr.checked}）"; return@execute }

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
                    rt.lastNote = "缺 $missing/${chapters.size} 章（>5%），断点已保留可续抓"
                    log.error("[整本] 《$name》未完成：缺 $missing/${chapters.size} 章，断点 ${partFile.absolutePath}")
                    return@execute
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
                st.finish("nb", name, true, ms, "整本缓存", "cache")
                log.info("[整本] 《$name》完成：${chs.size} 章 / $runes 字 / %.1f MB → $path（池 ${stt.count} 本 %.1fGB/${stt.quotaGB}GB 淘汰 ${stt.evicted}）"
                    .format(size / 1048576.0, stt.bytes / 1073741824.0))
            } catch (e: Exception) {
                rt.fullFail++
                rt.lastNote = "整本异常：${e.message}"
                log.error("[整本] 《$name》异常：${e.message}")
            } finally {
                rt.busy = false
                rt.fullDone = 0; rt.fullTotal = 0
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
        }.onFailure { st.serverOK = false }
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
    val id = "win-" + sha1("fnparse-win:$seed").take(10)
    dataDir.mkdirs()
    existing.writeText(id)
    return id
}
