package fnparse

import com.google.gson.JsonArray
import com.google.gson.JsonParser
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

// ---------------- 书源仓库：服务端同步 + 自定义（只出不被顶） ----------------

/** 站点主体：www.xtangsanshu.info 与 www.xtangsanshu.com 都归到 xtangsanshu */
private fun siteKey(host: String?): String {
    if (host.isNullOrBlank()) return ""
    val h = host.lowercase().removePrefix("www.").trim('.')
    val parts = h.split('.')
    return if (parts.size >= 2) parts[parts.size - 2] else h
}

class SourceStore(private val dir: File, private val log: Logger) {
    private val lock = Any()
    private val serverPath = File(dir, "sources.json")
    private val customPath = File(dir, "sources.custom.json")
    private var server: List<BookSource> = emptyList()
    private var custom: List<BookSource> = emptyList()
    private var customRaw: List<String> = emptyList()
    private var merged: List<BookSource> = emptyList()
    private var byUrl: Map<String, BookSource> = emptyMap()
    @Volatile var syncedAt: Long = 0
    @Volatile var lastError: String = ""
    @Volatile var shadowed: Int = 0

    init {
        dir.mkdirs()
        loadServer()
        loadCustom()
    }

    private fun loadServer() {
        if (!serverPath.exists()) return
        server = runCatching { parseSources(serverPath.readText()) }.getOrDefault(emptyList())
        syncedAt = serverPath.lastModified()
        merge()
    }

    private fun loadCustom() {
        if (!customPath.exists()) return
        val arr = runCatching { JsonParser.parseString(customPath.readText()).asJsonArray }.getOrNull() ?: return
        customRaw = arr.map { it.toString() }
        custom = customRaw.flatMap { r -> runCatching { parseSources(r) }.getOrDefault(emptyList()) }
            .onEach { it.isCustom = true }
        merge()
    }

    private fun merge() {
        synchronized(lock) {
            val keys = HashSet<String>()
            val out = ArrayList<BookSource>(custom.size + server.size)
            for (x in custom) {
                out.add(x)
                keys.add(normalizeSourceKey(x.bookSourceUrl))
            }
            var sh = 0
            for (x in server) {
                val k = normalizeSourceKey(x.bookSourceUrl)
                if (k in keys) { sh++; continue }
                out.add(x); keys.add(k)
            }
            merged = out
            byUrl = out.associateBy { normalizeSourceKey(it.bookSourceUrl) }
            shadowed = sh
        }
    }

    fun sync(client: ApiClient): Int {
        val text = client.fetchSources()
        val list = parseSources(text)
        if (list.isEmpty()) throw IllegalStateException("服务端返回书源为空或格式不识别")
        synchronized(lock) {
            server = list
            merge()
        }
        serverPath.writeText(text)
        syncedAt = nowMs()
        lastError = ""
        return list.size
    }

    fun addCustom(text: String): Int {
        val list = parseSources(text).onEach { it.isCustom = true }
        if (list.isEmpty()) throw IllegalStateException("没有可添加的有效书源（需要 bookSourceUrl）")
        synchronized(lock) {
            val map = LinkedHashMap<String, BookSource>()
            custom.forEach { map[normalizeSourceKey(it.bookSourceUrl)] = it }
            val rawMap = LinkedHashMap<String, String>()
            custom.forEachIndexed { i, s -> customRaw.getOrNull(i)?.let { rawMap[normalizeSourceKey(s.bookSourceUrl)] = it } }
            for (s in list) {
                map[normalizeSourceKey(s.bookSourceUrl)] = s
                rawMap[normalizeSourceKey(s.bookSourceUrl)] = s.rawJson
            }
            custom = map.values.toList()
            // 重新对齐 raw
            customRaw = custom.map { rawMap[normalizeSourceKey(it.bookSourceUrl)] ?: GSON.toJson(it) }
            merge()
            persistCustom()
        }
        return list.size
    }

    /** 添加网络源：把远端 JSON 地址拉下来再作为自建源导入（只出不进） */
    fun addByUrl(text: String, fetch: (String) -> String): Int {
        val url = text.trim()
        if (url.isEmpty()) throw IllegalStateException("网络源地址为空")
        if (!url.startsWith("http://") && !url.startsWith("https://"))
            throw IllegalStateException("网络源地址需以 http:// 或 https:// 开头")
        val body = fetch(url)
        if (body.isBlank()) throw IllegalStateException("网络源返回内容为空：$url")
        val n = addCustom(body)
        log.info("添加网络源 $n 条（$url）")
        return n
    }

    fun removeCustom(url: String): Int {
        val k = normalizeSourceKey(url)
        synchronized(lock) {
            val idx = custom.indexOfFirst { normalizeSourceKey(it.bookSourceUrl) == k }
            if (idx < 0) throw IllegalStateException("未找到自定义书源：$url")
            custom = custom.filterIndexed { i, _ -> i != idx }
            customRaw = customRaw.filterIndexed { i, _ -> i != idx }
            merge()
            persistCustom()
        }
        return 1
    }

    private fun persistCustom() {
        val arr = JsonArray()
        customRaw.forEach { runCatching { arr.add(JsonParser.parseString(it)) } }
        customPath.writeText(GSON.toJson(arr))
    }

    fun find(url: String): BookSource? {
        val k = normalizeSourceKey(url)
        if (k.isEmpty()) return null
        byUrl[k]?.let { return it }
        val u = runCatching { java.net.URI(k) }.getOrNull()
        if (u?.host != null) {
            byUrl.entries.firstOrNull { (key, _) -> key.contains(u.host) }?.let { return it.value }
            // 同一站点换过顶级域（xtangsanshu.info / xtangsanshu.com）时按站点主体再兜一层
            val hk = siteKey(u.host)
            if (hk.isNotEmpty() && hk.any { it.isLetter() }) {
                byUrl.entries.firstOrNull { (key, _) ->
                    siteKey(runCatching { java.net.URI(key).host }.getOrNull()) == hk
                }?.let { return it.value }
            }
        } else {
            // 只给了裸域名（www.xxx.com）时也按 host 匹配，避免报“未找到书源”
            val host = k.trim().removeSuffix("/")
            byUrl.entries.firstOrNull { (key, _) ->
                runCatching { java.net.URI(key).host }.getOrNull()?.equals(host, ignoreCase = true) == true
            }?.let { return it.value }
            byUrl.entries.firstOrNull { (key, _) -> key.contains(host, ignoreCase = true) }?.let { return it.value }
        }
        var best: BookSource? = null
        var bestLen = 0
        for ((key, src) in byUrl) {
            if (k.startsWith(key) && key.length > bestLen) { best = src; bestLen = key.length }
        }
        return best
    }

    fun count(): Int = merged.size
    fun customCount(): Int = custom.size
    fun list(): List<BookSource> = merged
    fun summary(limit: Int): List<Map<String, Any?>> = merged.take(limit).map {
        mapOf(
            "url" to it.bookSourceUrl, "name" to it.bookSourceName, "group" to it.bookSourceGroup,
            "rules" to listOfNotNull(
                "bookinfo".takeIf { _ -> it.ruleBookInfo != null },
                "toc".takeIf { _ -> !it.ruleToc?.chapterList.isNullOrBlank() },
                "content".takeIf { _ -> !it.ruleContent?.content.isNullOrBlank() },
                "search".takeIf { _ -> !it.ruleSearch?.bookList.isNullOrBlank() }
            ),
            "custom" to it.isCustom
        )
    }
}

// ---------------- .nb 整本缓存 + 32GB 配额 ----------------

data class NbChapter(val title: String, val url: String, val paras: List<String>, val runes: Int)
data class NbBook(
    val name: String = "", val source: String = "", val bookUrl: String = "",
    val createdAt: Long = 0, val chapters: List<NbChapter> = emptyList(), val runes: Int = 0,
    val integrity: IntegrityReport? = null, val sample: SampleReport? = null
)

data class NbStats(val count: Int = 0, val bytes: Long = 0, val quotaGB: Int = 32, val evicted: Long = 0,
                  val lastPath: String = "", val partCount: Int = 0, val partBytes: Long = 0)

class Cache(val root: File) {
    private val evict = AtomicLong(0)
    private val partLock = Any()
    private val nbDir = File(root, "nb")

    fun ensure() {
        listOf("books", "parsed", "tmp", "logs", "nb").forEach { File(root, it).mkdirs() }
    }

    fun nbPath(bookUrl: String): File = File(nbDir, sha1(bookUrl) + ".nb")

    /** 分批落盘用的增量文件：一行一章，崩溃后可按行恢复 */
    fun partPath(bookUrl: String): File = File(nbDir, sha1(bookUrl) + ".nb.part")

    fun partMetaPath(part: File): File = File(part.parentFile, part.name + ".json")

    fun listParts(): List<File> = nbDir.listFiles { f -> f.name.endsWith(".nb.part") }?.toList() ?: emptyList()

    /** 断点元数据：记录书源/书页/书名，供重启后自动续抓 */
    fun writePartMeta(part: File, source: String, bookUrl: String, name: String, tocUrl: String) {
        if (partMetaPath(part).exists()) return
        val m = mapOf("source" to source, "bookUrl" to bookUrl, "name" to name, "tocUrl" to tocUrl, "at" to nowMs().toString(), "tries" to "0")
        runCatching { partMetaPath(part).writeText(GSON.toJson(m)) }
    }

    fun readPartMeta(part: File): Map<String, String>? {
        val f = partMetaPath(part)
        if (!f.exists()) return null
        return runCatching {
            val o = JsonParser.parseString(f.readText()).asJsonObject
            mapOf(
                "source" to (o.get("source")?.asString ?: ""),
                "bookUrl" to (o.get("bookUrl")?.asString ?: ""),
                "name" to (o.get("name")?.asString ?: ""),
                "tocUrl" to (o.get("tocUrl")?.asString ?: ""),
                "tries" to (runCatching { o.get("tries")?.asString }.getOrNull() ?: "0")
            )
        }.getOrNull()
    }

    /** 断点连续失败计数 +1，返回累计次数（用于放弃阈值，防止无限自动续抓） */
    fun bumpPartTries(part: File): Int {
        val base = readPartMeta(part)
        val tries = (base?.get("tries")?.toIntOrNull() ?: 0) + 1
        val m = LinkedHashMap<String, String>()
        base?.forEach { (k, v) -> if (k != "at") m[k] = v }
        m["source"] = base?.get("source") ?: ""
        m["bookUrl"] = base?.get("bookUrl") ?: ""
        m["name"] = base?.get("name") ?: ""
        m["tocUrl"] = base?.get("tocUrl") ?: ""
        m["at"] = nowMs().toString()
        m["tries"] = tries.toString()
        runCatching { partMetaPath(part).writeText(GSON.toJson(m)) }
        return tries
    }

    fun dropPartMeta(part: File) {
        runCatching { partMetaPath(part).delete() }
    }

    fun appendPart(file: File, ch: NbChapter) {
        synchronized(partLock) {
            file.parentFile?.mkdirs()
            val line = GSON.toJson(ch) + "\n"
            java.io.FileOutputStream(file, true).use { out ->
                out.write(line.toByteArray(Charsets.UTF_8))
                out.flush()
                out.fd.sync()
            }
        }
    }

    fun loadPart(file: File): Map<String, NbChapter> {
        if (!file.exists()) return emptyMap()
        val map = LinkedHashMap<String, NbChapter>()
        file.forEachLine { line ->
            if (line.isBlank()) return@forEachLine
            runCatching { GSON.fromJson(line, NbChapter::class.java) }.getOrNull()?.let { ch ->
                if (ch.url.isNotBlank() && ch.paras.isNotEmpty()) map.putIfAbsent(ch.url, ch)
            }
        }
        return map
    }

    fun dropPart(file: File) {
        synchronized(partLock) { if (file.exists()) file.delete() }
    }

    fun saveNB(book: NbBook, quotaGB: Int): Pair<String, Long> {
        nbDir.mkdirs()
        val path = nbPath(book.bookUrl)
        val payload = GSON.toJson(book).toByteArray()
        val bos = ByteArrayOutputStream()
        bos.write("FNBK1\u0000\u0000\u0000".toByteArray())
        bos.write(byteArrayOf(1, 0, 0, 0, 1, 0, 0, 0)) // 版本 1 + gzip 标志
        bos.write(sha1(book.bookUrl).toByteArray())     // 40 字节书 ID
        GZIPOutputStream(bos).use { it.write(payload) }
        val tmp = File(path.parentFile, path.name + ".tmp")
        tmp.writeBytes(bos.toByteArray())
        tmp.renameTo(path)
        dropPart(partPath(book.bookUrl))
        dropPartMeta(partPath(book.bookUrl))
        val n = enforce(quotaGB.toLong() shl 30)
        if (n > 0) evict.addAndGet(n.toLong())
        return path.absolutePath to path.length()
    }

    fun loadNB(bookUrl: String): NbBook? = loadNBFile(nbPath(bookUrl))

    /** 直接读任意 .nb 文件（大屏「.nb 转 md」用） */
    fun loadNBFile(f: File): NbBook? {
        if (!f.exists()) return null
        val bytes = f.readBytes()
        if (bytes.size < 56 || String(bytes, 0, 8) != "FNBK1\u0000\u0000\u0000") return null
        val body = bytes.copyOfRange(56, bytes.size)
        val text = GZIPInputStream(ByteArrayInputStream(body)).readAllBytesCompat().toString(Charsets.UTF_8)
        return runCatching { GSON.fromJson(text, NbBook::class.java) }.getOrNull()
    }

    /** 列出 cache/nb 下的整本 .nb（名称、大小、章数、书 ID） */
    fun listNb(): List<Map<String, Any?>> {
        val files = nbDir.listFiles { f -> f.name.endsWith(".nb") } ?: return emptyList()
        return files.sortedByDescending { it.lastModified() }.map { f ->
            val book = runCatching { loadNBFile(f) }.getOrNull()
            mapOf(
                "file" to f.absolutePath, "name" to f.name,
                "book" to (book?.name ?: ""), "bookUrl" to (book?.bookUrl ?: ""),
                "chapters" to (book?.chapters?.size ?: 0), "runes" to (book?.runes ?: 0),
                "size" to f.length(), "mtime" to f.lastModified()
            )
        }
    }

    fun enforce(quotaBytes: Long): Int {
        if (!nbDir.exists()) return 0
        val files = nbDir.listFiles { f -> f.name.endsWith(".nb") } ?: return 0
        var total = files.sumOf { it.length() }
        if (total <= quotaBytes) return 0
        var n = 0
        files.sortedBy { it.lastModified() }.forEach { f ->
            if (total > quotaBytes) {
                total -= f.length()
                f.delete()
                n++
            }
        }
        return n
    }

    fun nbStats(quotaGB: Int): NbStats {
        val files = nbDir.listFiles { f -> f.name.endsWith(".nb") } ?: emptyArray()
        val parts = nbDir.listFiles { f -> f.name.endsWith(".nb.part") } ?: emptyArray()
        return NbStats(files.size, files.sumOf { it.length() }, quotaGB, evict.get(), "",
            parts.size, parts.sumOf { it.length() })
    }

    /** md 产物统计（大屏设置页展示）：数量 / 总大小 / 最近几本 */
    fun mdStats(limit: Int = 12): Map<String, Any?> {
        val dir = File(root, "md")
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".md") } ?: emptyArray()
        val total = files.sumOf { it.length() }
        val recent = files.sortedByDescending { it.lastModified() }.take(limit).map {
            mapOf("name" to it.nameWithoutExtension, "bytes" to it.length(), "mtime" to it.lastModified())
        }
        return mapOf("count" to files.size, "bytes" to total, "dir" to dir.absolutePath, "items" to recent)
    }

    fun usage(): Pair<Int, Int> {
        var used = 0L
        root.walkTopDown().filter { it.isFile }.forEach { used += it.length() }
        val free = root.usableSpace / (1L shl 20)
        return (used / (1L shl 20)).toInt() to free.toInt()
    }
}

// ---------------- 目录完整性 / 正文抽查 ----------------

data class IntegrityReport(
    val chapters: Int = 0, val dupTitles: Int = 0, val dupUrls: Int = 0,
    val orderBreaks: Int = 0, val gaps: Int = 0, val firstNum: Int = 0, val lastNum: Int = 0,
    val issues: List<String> = emptyList(), val ok: Boolean = true
)

data class SampleReport(
    val checked: Int = 0, val bad: Int = 0, val medianRunes: Int = 0, val shortest: Int = 0,
    val badTitles: List<String> = emptyList(), val ok: Boolean = true
)

private val chapterNumRe = Regex("第\\s*(\\d{1,5})\\s*[章节回话]")
private val truncatedRe = Regex("本章未完|正在加载|内容加载中|请稍候|验证码|访问过于频繁|页面不存在|章节内容获取失败")

fun checkTocIntegrity(chs: List<Chapter>): IntegrityReport {
    if (chs.isEmpty()) return IntegrityReport(issues = listOf("目录为空"), ok = false)
    val titles = HashMap<String, Int>()
    val urls = HashMap<String, Int>()
    val nums = ArrayList<Int>()
    for (c in chs) {
        titles.merge(c.title.trim(), 1, Int::plus)
        urls.merge(c.url.trim(), 1, Int::plus)
        chapterNumRe.find(c.title)?.groupValues?.get(1)?.toIntOrNull()?.let { nums.add(it) }
    }
    val dupT = titles.values.sumOf { (it - 1).coerceAtLeast(0) }
    val dupU = urls.values.sumOf { (it - 1).coerceAtLeast(0) }
    var gaps = 0
    var breaks = 0
    var first = 0
    var last = 0
    if (nums.size >= 3) {
        first = nums.first(); last = nums.last()
        for (i in 1 until nums.size) {
            val d = nums[i] - nums[i - 1]
            if (d != 1 && d != -1) {
                breaks++
                if (d > 1) gaps += d - 1
            }
        }
    }
    val issues = ArrayList<String>()
    if (dupT > 0) issues.add("重复标题 $dupT 条")
    if (dupU > 0) issues.add("重复链接 $dupU 条")
    if (gaps > 0) issues.add("章节号断号 $gaps 处（$first..$last）")
    val dupRatio = (dupT + dupU).toDouble() / (2.0 * chs.size)
    val gapRatio = gaps.toDouble() / chs.size
    val ok = dupRatio <= 0.15 && gapRatio <= 0.10
    return IntegrityReport(chs.size, dupT, dupU, breaks, gaps, first, last, issues, ok)
}

fun sampleContent(engine: Engine, src: BookSource, bookUrl: String, chs: List<Chapter>): SampleReport {
    val k = minOf(6, chs.size)
    if (k == 0) return SampleReport(ok = false)
    data class One(val title: String, val runes: Int, val bad: String)
    val got = ArrayList<One>()
    for (i in 0 until k) {
        val idx = (i.toDouble() / k * chs.size).toInt().coerceIn(0, chs.size - 1)
        val c = chs[idx]
        val r = runCatching { engine.web.content(src, c.url, bookUrl, c.title) }.getOrNull()
        if (r == null) { got.add(One(c.title, 0, "抓取失败")); continue }
        val body = r.paragraphs.joinToString("\n")
        val n = body.length
        val bad = when {
            n < 200 -> "正文过短（$n 字）"
            truncatedRe.containsMatchIn(body) -> "含截断/加载中标记"
            else -> ""
        }
        got.add(One(c.title, n, bad))
    }
    val lens = got.map { it.runes }.sorted()
    val median = if (lens.isEmpty()) 0 else lens[lens.size / 2]
    val bad = got.count { it.bad.isNotEmpty() || (median > 0 && it.runes < median * 4 / 10) }
    return SampleReport(got.size, bad, median, lens.minOrNull() ?: 0,
        got.filter { it.bad.isNotEmpty() }.take(3).map { it.title }, bad * 3 <= got.size)
}

// ---------------- CoreMark 式基准 ----------------

data class BenchResult(
    val cpu: String, val cores: Int, val single: Double, val multi: Double, val speedup: Double,
    val gomaxprocs: Int, val workers: Int, val maxProcs: Int, val ms: Long, val iterPerRun: Long
)

fun benchCore(n: Long): Long {
    var a = 0x1234L
    var b = 0x5678L
    var crc = 0xFFFFL
    var st = 0x9e3779b9L
    var i = 0L
    while (i < n) {
        a = (a * 31 + (i and 0xff)) xor b
        b = ((a shl 1) or (a ushr 15)) and 0xFFFF
        crc = crc xor a
        var k = 0
        while (k < 4) {
            crc = if (crc and 1L != 0L) (crc ushr 1) xor 0xA001 else crc ushr 1
            k++
        }
        st = (st * 1664525 + 1013904223) and 0xFFFFFFFFL
        when ((st and 3).toInt()) {
            0 -> st = st xor a
            1 -> st += b
            2 -> st -= crc
            else -> st = ((st ushr 3) or (st shl 29)) and 0xFFFFFFFFL
        }
        i++
    }
    return (crc xor st xor a) and 0xFFFFFFFFL
}

fun tuneFromBench(single: Double, speedup: Double, cores: Int): Pair<Int, Int> {
    var procs = cores
    if (speedup < 1.15 && cores > 2) procs = maxOf(2, cores / 2)
    var workers = when {
        single >= 6e6 -> 4
        single >= 3e6 -> 6
        single >= 1.2e6 -> 8
        else -> 8
    }
    workers = minOf(workers, procs * 2).coerceIn(2, 16)
    return procs to workers
}

fun runBench(budgetMs: Int, log: Logger? = null): BenchResult {
    val cores = Runtime.getRuntime().availableProcessors()
    val t0 = nowMs()
    val calIter = 200_000L
    val t1 = System.nanoTime()
    benchCore(calIter)
    val perIter = (System.nanoTime() - t1) / 1e9 / calIter.toDouble()
    val n = ((budgetMs / 2 / 1000.0) / maxOf(perIter, 1e-9)).toLong().coerceIn(200_000L, 6_000_000L)

    val t2 = System.nanoTime()
    benchCore(n)
    val singleSec = (System.nanoTime() - t2) / 1e9
    val single = n / maxOf(singleSec, 1e-6)

    val threads = ArrayList<Thread>()
    val results = LongArray(cores)
    val t3 = System.nanoTime()
    for (c in 0 until cores) {
        val th = Thread {
            results[c] = benchCore(n)
        }
        threads.add(th); th.start()
    }
    threads.forEach { it.join() }
    val multiSec = (System.nanoTime() - t3) / 1e9
    val multi = (n * cores) / maxOf(multiSec, 1e-6)
    val speedup = multi / single
    val (procs, workers) = tuneFromBench(single, speedup, cores)
    val res = BenchResult(
        cpu = System.getenv("PROCESSOR_IDENTIFIER") ?: (System.getProperty("os.arch") ?: "unknown"),
        cores = cores, single = single, multi = multi, speedup = speedup,
        gomaxprocs = procs, workers = workers, maxProcs = procs,
        ms = nowMs() - t0, iterPerRun = n
    )
    log?.info("基准完成：${res.cpu} 单核 %.2fM/s 多核 %.2fM/s 加速 %.2fx → 线程=%d workers=%d（%dms）"
        .format(single / 1e6, multi / 1e6, speedup, procs, workers, res.ms))
    return res
}
