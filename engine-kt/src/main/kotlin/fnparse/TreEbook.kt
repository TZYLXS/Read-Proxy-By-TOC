package fnparse

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import io.legado.app.utils.EncodingDetect
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.text.PDFTextStripper
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import java.io.File
import java.nio.charset.Charset
import java.util.zip.ZipFile

/** 带错误码的解析异常，code 会原样回传给服务端 */
class TreException(val code: String, message: String) : Exception(message)

data class TreBlock(val k: String, val t: String)

data class TreChapter(val title: String, val level: Int, val blocks: List<TreBlock>)

data class TreParsed(
    val meta: MutableMap<String, Any?>,
    val chapters: List<TreChapter>,
    val chars: Int
)

/**
 * 电子书解析端（从 TRE 服务端解绑后放进 FnParse）
 *
 * 支持 EPUB / MOBI(AZW/PRC) / PDF / TXT / MD，统一产出章节 Block，
 * 再由 [buildParts] / [buildWholeMd] 输出 MD 协议回传服务端。
 */
object TreEbook {

    private const val MAX_PARA = 4000
    private val headingRe = Regex("^h[1-6]$")
    private val blockTags = setOf(
        "p", "div", "section", "article", "li", "tr", "dd", "dt", "figcaption",
        "header", "footer", "aside", "main", "nav", "center", "table", "ul", "ol"
    )

    fun parse(file: File, format: String, name: String): TreParsed {
        return when (format.lowercase()) {
            "epub" -> parseEpub(file, name)
            "mobi", "azw", "azw3", "prc" -> parseMobi(file, name)
            "pdf" -> parsePdf(file, name)
            "txt" -> parseTxt(file, name)
            "md", "markdown" -> parseMarkdown(file, name)
            else -> throw TreException("unsupported", "不支持的格式 $format")
        }
    }

    // ---------------- 通用 ----------------

    private fun clean(s: String): String = s
        .replace('\u200b', ' ').replace("\uFEFF", "")
        .replace(Regex("[ \\t\\u00a0]+"), " ")
        .trim()

    private fun blocksFromHtml(html: String): List<TreBlock> {
        val doc = Jsoup.parse(html)
        doc.select("script,style,head,noscript,title").forEach { it.remove() }
        val out = ArrayList<TreBlock>()
        val buf = StringBuilder()
        var cur = "p"

        fun flush() {
            val t = clean(buf.toString())
            if (t.isNotEmpty()) {
                if (t.length <= MAX_PARA) {
                    out.add(TreBlock(cur, t))
                } else {
                    // 超长段按句号切开，单段不超 4000 字
                    var rest = t
                    while (rest.length > MAX_PARA) {
                        var cut = rest.lastIndexOf('。', MAX_PARA)
                        if (cut < MAX_PARA / 2) cut = rest.lastIndexOf('．', MAX_PARA)
                        if (cut < MAX_PARA / 2) cut = MAX_PARA
                        out.add(TreBlock(cur, rest.substring(0, cut + 1).trim()))
                        rest = rest.substring(cut + 1).trim()
                    }
                    if (rest.isNotEmpty()) out.add(TreBlock(cur, rest))
                }
            }
            buf.setLength(0)
            cur = "p"
        }

        fun walk(n: Node) {
            when (n) {
                is TextNode -> buf.append(n.text())
                is Element -> {
                    val tag = n.tagName().lowercase()
                    when {
                        tag == "br" -> buf.append(' ')
                        tag == "img" -> {
                            flush()
                            out.add(TreBlock("img", n.attr("alt")))
                        }
                        headingRe.matches(tag) -> {
                            flush(); cur = "h" + tag[1]
                            n.childNodes().forEach { walk(it) }
                            flush()
                        }
                        tag == "blockquote" -> {
                            flush(); cur = "quote"
                            n.childNodes().forEach { walk(it) }
                            flush()
                        }
                        tag == "pre" -> {
                            flush(); cur = "pre"
                            n.childNodes().forEach { walk(it) }
                            flush()
                        }
                        tag in blockTags -> {
                            flush()
                            n.childNodes().forEach { walk(it) }
                            flush()
                        }
                        else -> n.childNodes().forEach { walk(it) }
                    }
                }
            }
        }

        doc.body()?.childNodes()?.forEach { walk(it) }
        flush()
        return out.filter { it.t.isNotEmpty() || it.k == "hr" }
    }

    private fun stripTags(s: String): String = clean(s.replace(Regex("<[^>]+>"), ""))

    private fun resolveDir(opfPath: String): String {
        val i = opfPath.lastIndexOf('/')
        return if (i > 0) opfPath.substring(0, i + 1) else ""
    }

    private fun joinPath(base: String, href: String): String {
        var h = href.substringBefore('#')
        h = runCatching { java.net.URLDecoder.decode(h, "UTF-8") }.getOrDefault(h)
        if (h.startsWith("/")) return h.trimStart('/')
        val parts = (base + h).split('/')
        val res = ArrayList<String>()
        for (p in parts) {
            when (p) {
                "", "." -> {}
                ".." -> if (res.isNotEmpty()) res.removeAt(res.size - 1)
                else -> res.add(p)
            }
        }
        return res.joinToString("/")
    }

    private fun readEntry(zf: ZipFile, path: String): String? {
        val e = zf.getEntry(path) ?: return null
        return zf.getInputStream(e).use { String(it.readBytes(), Charsets.UTF_8) }
    }

    // ---------------- EPUB ----------------

    private fun parseEpub(file: File, name: String): TreParsed {
        val zf = try {
            ZipFile(file)
        } catch (e: Exception) {
            throw TreException("corrupt", "不是有效的 EPUB：${e.message}")
        }
        zf.use {
            val container = readEntry(zf, "META-INF/container.xml")
                ?: throw TreException("corrupt", "EPUB 缺少 container.xml")
            val opfPath = Regex("full-path=\"([^\"]+)\"").find(container)?.groupValues?.get(1)
                ?: throw TreException("corrupt", "container.xml 里没有 rootfile")
            val opf = readEntry(zf, opfPath) ?: throw TreException("corrupt", "读不到 OPF：$opfPath")
            val base = resolveDir(opfPath)

            val meta = mutableMapOf<String, Any?>("title" to name, "author" to "")
            Regex("<dc:title[^>]*>([^<]+)</dc:title>").find(opf)?.let {
                meta["title"] = stripTags(it.groupValues[1]).take(120)
            }
            Regex("<dc:creator[^>]*>([^<]+)</dc:creator>").find(opf)?.let {
                meta["author"] = stripTags(it.groupValues[1]).take(120)
            }

            // manifest：id -> (href, mediaType, properties)
            data class Item(val href: String, val type: String, val props: String)
            val manifest = HashMap<String, Item>()
            Regex("<item\\b[^>]*>").findAll(opf).forEach { m ->
                val tag = m.value
                val id = Regex("id=\"([^\"]+)\"").find(tag)?.groupValues?.get(1) ?: return@forEach
                val href = Regex("href=\"([^\"]+)\"").find(tag)?.groupValues?.get(1) ?: return@forEach
                val type = Regex("media-type=\"([^\"]+)\"").find(tag)?.groupValues?.get(1) ?: ""
                val props = Regex("properties=\"([^\"]+)\"").find(tag)?.groupValues?.get(1) ?: ""
                manifest[id] = Item(href, type, props)
            }

            val spine = ArrayList<String>()
            Regex("<itemref\\b[^>]*>").findAll(opf).forEach { m ->
                val id = Regex("idref=\"([^\"]+)\"").find(m.value)?.groupValues?.get(1) ?: return@forEach
                if (manifest.containsKey(id)) spine.add(id)
            }
            if (spine.isEmpty()) throw TreException("corrupt", "EPUB spine 为空")

            // 目录标题：nav 优先，NCX 兜底
            val titles = ArrayList<String>()
            val navId = manifest.entries.firstOrNull { it.value.props.split(' ').contains("nav") }?.key
            if (navId != null) {
                val navHtml = readEntry(zf, joinPath(base, manifest[navId]!!.href))
                if (navHtml != null) {
                    Regex("<a\\b[^>]*>(.*?)</a>", setOf(RegexOption.DOT_MATCHES_ALL)).findAll(navHtml).forEach {
                        val t = stripTags(it.groupValues[1])
                        if (t.isNotEmpty()) titles.add(t)
                    }
                }
            }
            if (titles.isEmpty()) {
                val ncx = manifest.entries.firstOrNull { it.value.type.contains("ncx") }?.value
                if (ncx != null) {
                    val ncxXml = readEntry(zf, joinPath(base, ncx.href))
                    if (ncxXml != null) {
                        Regex("<navLabel>(.*?)</navLabel>", setOf(RegexOption.DOT_MATCHES_ALL)).findAll(ncxXml).forEach {
                            val t = stripTags(it.groupValues[1])
                            if (t.isNotEmpty()) titles.add(t)
                        }
                    }
                }
            }

            val chapters = ArrayList<TreChapter>()
            for ((idx, id) in spine.withIndex()) {
                val item = manifest[id]!!
                val type = item.type
                if (type.isNotEmpty() && !type.contains("html") && !type.contains("xml")) continue
                val path = joinPath(base, item.href)
                val html = readEntry(zf, path) ?: continue
                val blocks = blocksFromHtml(html)
                if (blocks.isEmpty()) continue
                var title = titles.getOrNull(idx) ?: ""
                if (title.isBlank()) {
                    val h = blocks.firstOrNull { Regex("^h[1-3]$").matches(it.k) }
                    if (h != null) title = h.t
                }
                chapters.add(
                    TreChapter(
                        title.ifBlank { "第 ${chapters.size + 1} 章" },
                        1,
                        blocks
                    )
                )
            }
            if (chapters.isEmpty()) throw TreException("corrupt", "EPUB 正文为空")
            val chars = chapters.sumOf { ch -> ch.blocks.sumOf { it.t.length } }
            return TreParsed(meta, chapters, chars)
        }
    }

    // ---------------- MOBI / PRC ----------------

    private fun palmDocDecode(data: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream(data.size * 2)
        var i = 0
        while (i < data.size) {
            val c = data[i].toInt() and 0xFF
            i++
            when {
                c in 0x01..0x08 -> {
                    var n = 0
                    while (n < c && i < data.size) {
                        out.write(data[i].toInt()); i++; n++
                    }
                }
                c <= 0x7F -> out.write(c)
                c in 0xC0..0xFF -> {
                    out.write(0x20)
                    out.write(c xor 0x80)
                }
                else -> {
                    if (i >= data.size) break
                    val v = (c shl 8) or (data[i].toInt() and 0xFF)
                    i++
                    val distance = (v shr 5) and 0x7FF
                    val length = (v and 0x1F) + 3
                    val full = out.toByteArray()
                    if (distance <= 0 || distance > full.size) continue
                    val start = full.size - distance
                    for (k in 0 until length) {
                        val srcIdx = start + k
                        if (srcIdx < 0 || srcIdx >= full.size) break
                        out.write(full[srcIdx].toInt())
                    }
                }
            }
        }
        return out.toByteArray()
    }

    private fun parseMobi(file: File, name: String): TreParsed {
        val raw = file.readBytes()
        if (raw.size < 100) throw TreException("corrupt", "文件过短，不像 MOBI")
        val numRecords = ((raw[76].toInt() and 0xFF) shl 8) or (raw[77].toInt() and 0xFF)
        if (numRecords <= 0) throw TreException("corrupt", "MOBI 记录数为 0")

        val offsets = ArrayList<Int>()
        var at = 78
        for (i in 0 until numRecords) {
            if (at + 4 > raw.size) break
            val off = ((raw[at].toInt() and 0xFF) shl 24) or ((raw[at + 1].toInt() and 0xFF) shl 16) or
                ((raw[at + 2].toInt() and 0xFF) shl 8) or (raw[at + 3].toInt() and 0xFF)
            offsets.add(off)
            at += 8
        }
        if (offsets.isEmpty()) throw TreException("corrupt", "MOBI 记录偏移表为空")

        fun rec(i: Int): ByteArray {
            val start = offsets[i]
            val end = if (i + 1 < offsets.size) offsets[i + 1] else raw.size
            if (start < 0 || end > raw.size || start >= end) return ByteArray(0)
            return raw.copyOfRange(start, end)
        }

        val rec0 = rec(0)
        if (rec0.size < 24) throw TreException("corrupt", "MOBI 记录头过短")
        val compression = ((rec0[0].toInt() and 0xFF) shl 8) or (rec0[1].toInt() and 0xFF)
        val textLength = ((rec0[4].toInt() and 0xFF) shl 24) or ((rec0[5].toInt() and 0xFF) shl 16) or
            ((rec0[6].toInt() and 0xFF) shl 8) or (rec0[7].toInt() and 0xFF)
        val encoding = ((rec0[12].toInt() and 0xFF) shl 8) or (rec0[13].toInt() and 0xFF)

        val mobiStr = String(rec0, Charsets.ISO_8859_1).indexOf("MOBI")
        if (mobiStr < 0) throw TreException("unsupported", "缺少 MOBI 标识")
        val version = if (mobiStr + 24 <= rec0.size) {
            ((rec0[mobiStr + 20].toInt() and 0xFF) shl 24) or ((rec0[mobiStr + 21].toInt() and 0xFF) shl 16) or
                ((rec0[mobiStr + 22].toInt() and 0xFF) shl 8) or (rec0[mobiStr + 23].toInt() and 0xFF)
        } else 0
        if (version >= 8) throw TreException("kf8-unsupported", "KF8/AZW3 结构，转 EPUB 后再解析")

        val meta = mutableMapOf<String, Any?>("title" to name, "author" to "")
        val exthAt = String(rec0, Charsets.ISO_8859_1).indexOf("EXTH")
        if (exthAt > 0 && exthAt + 12 <= rec0.size) {
            runCatching {
                val count = readInt32(rec0, exthAt + 8)
                var p = exthAt + 12
                repeat(count) {
                    val type = readInt32(rec0, p)
                    val len = readInt32(rec0, p + 4)
                    if (len <= 8 || p + len > rec0.size) return@repeat
                    val payload = String(rec0, p + 8, len - 8, Charsets.UTF_8)
                    when (type) {
                        100 -> if (payload.isNotBlank()) meta["author"] = clean(payload).take(120)
                        503 -> if (payload.isNotBlank()) meta["title"] = clean(payload).take(120)
                    }
                    p += len
                }
            }
        }

        val records = ArrayList<ByteArray>()
        for (i in 1 until offsets.size) records.add(rec(i))
        val textBytes = when (compression) {
            2 -> {
                val out = java.io.ByteArrayOutputStream()
                records.forEach { out.write(palmDocDecode(it)) }
                out.toByteArray()
            }
            1 -> java.io.ByteArrayOutputStream().also { o -> records.forEach { o.write(it) } }.toByteArray()
            else -> throw TreException("unsupported", "未知 MOBI 压缩方式 $compression")
        }
        val clipped = if (textLength in 1..textBytes.size) textBytes.copyOfRange(0, textLength) else textBytes
        val charset = when (encoding) {
            65001, 0 -> Charsets.UTF_8
            936 -> runCatching { Charset.forName("GB18030") }.getOrDefault(Charsets.UTF_8)
            else -> runCatching { Charset.forName("windows-1252") }.getOrDefault(Charsets.UTF_8)
        }
        val html = String(clipped, charset)
        val blocks = blocksFromHtml(html)
        if (blocks.isEmpty()) throw TreException("corrupt", "MOBI 正文为空")
        val chapters = listOf(TreChapter((meta["title"] as? String).orEmpty().ifBlank { name }, 1, blocks))
        val chars = blocks.sumOf { it.t.length }
        return TreParsed(meta, chapters, chars)
    }

    private fun readInt32(b: ByteArray, at: Int): Int {
        if (at + 4 > b.size) return 0
        return ((b[at].toInt() and 0xFF) shl 24) or ((b[at + 1].toInt() and 0xFF) shl 16) or
            ((b[at + 2].toInt() and 0xFF) shl 8) or (b[at + 3].toInt() and 0xFF)
    }

    // ---------------- PDF --------------

    private fun parsePdf(file: File, name: String, pagesPerChapter: Int = 8): TreParsed {
        val doc = try {
            PDDocument.load(file)
        } catch (e: Throwable) {
            throw TreException("corrupt", "PDF 打不开：${e.message}")
        }
        doc.use {
            val pages = doc.numberOfPages
            if (pages <= 0) throw TreException("corrupt", "PDF 没有页面")
            val chapters = ArrayList<TreChapter>()
            val stripper = PDFTextStripper().apply { sortByPosition = true }
            var real = 0
            var p = 1
            while (p <= pages) {
                val end = minOf(pages, p + pagesPerChapter - 1)
                stripper.startPage = p
                stripper.endPage = end
                val text = runCatching { stripper.getText(doc) }.getOrDefault("")
                val blocks = textToBlocks(text)
                real += blocks.count { it.t.length > 20 }
                val title = if (pages <= pagesPerChapter) name else "第 $p–$end 页"
                chapters.add(
                    TreChapter(
                        title, 1,
                        if (blocks.isEmpty()) listOf(TreBlock("p", "（本页无文本层，可能是扫描件）")) else blocks
                    )
                )
                p = end + 1
            }
            if (real == 0) throw TreException("no-text-layer", "PDF 无文本层，请先 OCR")

            val meta = mutableMapOf<String, Any?>("title" to name, "author" to "")
            runCatching { doc.documentInformation }.getOrNull()?.let { info ->
                if (!info.title.isNullOrBlank()) meta["title"] = info.title
                if (!info.author.isNullOrBlank()) meta["author"] = info.author
            }
            val chars = chapters.sumOf { ch -> ch.blocks.sumOf { it.t.length } }
            return TreParsed(meta, chapters, chars)
        }
    }

    private fun textToBlocks(text: String): List<TreBlock> {
        if (text.isBlank()) return emptyList()
        val out = ArrayList<TreBlock>()
        text.replace("\r\n", "\n").split('\n').forEach { line ->
            val t = clean(line)
            if (t.isNotEmpty()) out.add(TreBlock("p", t))
        }
        return out
    }

    // ---------------- TXT --------------

    private val txtHeadingRe = Regex("^第[0-9一二三四五六七八九十百千零〇两]{1,8}[章回节卷篇][\\s:：、.．-]*.+$")

    private fun decode(bytes: ByteArray): String {
        val enc = runCatching { EncodingDetect.getEncode(bytes) }.getOrDefault("UTF-8")
        val charset = runCatching { Charset.forName(enc) }.getOrElse {
            runCatching { Charset.forName("UTF-8") }.getOrDefault(Charsets.UTF_8)
        }
        val text = runCatching { String(bytes, charset) }.getOrDefault(String(bytes, Charsets.UTF_8))
        return if (text.contains('\uFFFD') && charset == Charsets.UTF_8) {
            runCatching { String(bytes, Charset.forName("GB18030")) }.getOrDefault(text)
        } else text
    }

    private fun parseTxt(file: File, name: String): TreParsed {
        val text = decode(file.readBytes()).replace("\r\n", "\n").replace('\r', '\n')
        if (text.isBlank()) throw TreException("corrupt", "TXT 是空文件")
        val chapters = ArrayList<TreChapter>()
        var title = name.ifBlank { "正文" }
        val buf = ArrayList<TreBlock>()

        fun flush() {
            if (buf.isNotEmpty()) {
                chapters.add(TreChapter(title, 1, buf.toList()))
                buf.clear()
            }
        }
        text.split('\n').forEach { raw ->
            val line = raw.trim()
            if (line.isEmpty()) return@forEach
            if (line.length <= 40 && txtHeadingRe.matches(line)) {
                flush()
                title = line
            } else {
                buf.add(TreBlock("p", line))
            }
        }
        flush()
        if (chapters.isEmpty()) throw TreException("corrupt", "TXT 解析不出任何章节")
        val chars = chapters.sumOf { ch -> ch.blocks.sumOf { it.t.length } }
        return TreParsed(mutableMapOf("title" to name, "author" to ""), chapters, chars)
    }

    // ---------------- Markdown --------------

    private fun parseMarkdown(file: File, name: String): TreParsed {
        val text = decode(file.readBytes()).replace("\r\n", "\n")
        if (text.isBlank()) throw TreException("corrupt", "MD 是空文件")
        val chapters = ArrayList<TreChapter>()
        var title = name.ifBlank { "正文" }
        val buf = ArrayList<TreBlock>()
        var fence = false

        fun flush() {
            if (buf.isNotEmpty()) {
                chapters.add(TreChapter(title, 1, buf.toList()))
                buf.clear()
            }
        }
        text.split('\n').forEach { raw ->
            if (raw.trimStart().startsWith("```")) fence = !fence
            val h12 = if (!fence) Regex("^(#{1,2})\\s+(.*)$").find(raw) else null
            if (h12 != null) {
                flush()
                title = clean(h12.groupValues[2]).ifBlank { title }
                return@forEach
            }
            val t = clean(raw)
            if (t.isEmpty()) return@forEach
            when {
                t == "---" || t == "***" || t == "___" -> buf.add(TreBlock("hr", ""))
                t.startsWith(">") -> buf.add(TreBlock("quote", t.removePrefix(">").trim()))
                !fence && Regex("^(#{3,6})\\s+(.*)$").matches(t) -> {
                    val m = Regex("^(#{3,6})\\s+(.*)$").find(t)!!
                    buf.add(TreBlock("h" + m.groupValues[1].length, m.groupValues[2].trim()))
                }
                else -> buf.add(TreBlock("p", t))
            }
        }
        flush()
        if (chapters.isEmpty()) throw TreException("corrupt", "MD 解析不出任何章节")
        val chars = chapters.sumOf { ch -> ch.blocks.sumOf { it.t.length } }
        return TreParsed(mutableMapOf("title" to name, "author" to ""), chapters, chars)
    }

    // ---------------- MD 输出 --------------

    fun blocksToMd(blocks: List<TreBlock>): String {
        val out = ArrayList<String>()
        for (b in blocks) {
            when {
                b.k == "hr" -> out.add("---")
                b.k == "img" -> out.add(if (b.t.isBlank()) "![]()" else "![${b.t.replace("]", "")}]()")
                b.k == "quote" -> out.add("> ${b.t}")
                b.k == "pre" -> out.add("```\n${b.t}\n```")
                headingRe.matches(b.k) -> out.add("### ${b.t}")
                b.t.isNotBlank() -> out.add(b.t)
            }
        }
        return out.joinToString("\n\n")
    }

    fun chapterToMd(ch: TreChapter): String = blocksToMd(ch.blocks)

    private fun part0(
        parsed: TreParsed, sha1: String, format: String, name: String, total: Int
    ): JsonObject {
        val toc = JsonArray()
        parsed.chapters.forEachIndexed { i, ch ->
            toc.add(JsonObject().apply {
                addProperty("id", "ch" + (i + 1).toString().padStart(4, '0'))
                addProperty("title", ch.title.ifBlank { "第 ${i + 1} 章" })
                addProperty("level", ch.level.coerceIn(1, 6))
                addProperty("index", i)
            })
        }
        return JsonObject().apply {
            addProperty("schema", TRE_SCHEMA)
            addProperty("sha1", sha1)
            addProperty("format", format)
            addProperty("name", name)
            add("meta", GSON.toJsonTree(parsed.meta))
            add("toc", toc)
            addProperty("output", "md")
            add("stats", JsonObject().apply {
                addProperty("chapters", parsed.chapters.size)
                addProperty("chars", parsed.chars)
                addProperty("parts", total)
            })
        }
    }

    /**
     * 分片回传（md 模式）：每片顶层 `md` 字符串，章标题写成 `## 章名` 与 toc 对齐。
     * part0 = toc + meta + stats + 首片 md；其余片只带 seq/total/md。
     * 不使用 chapters[] 结构：服务端 md 分支对 seq>0 的 chapters 校验会拒收。
     */
    fun buildParts(
        parsed: TreParsed, sha1: String, format: String, name: String,
        partMaxBytes: Int = 3 * 1024 * 1024
    ): List<String> {
        val pieces = parsed.chapters.mapIndexed { i, ch ->
            val title = ch.title.ifBlank { "第 ${i + 1} 章" }.replace('\n', ' ')
            "## " + title + "\n\n" + chapterToMd(ch) + "\n\n"
        }

        val groups = ArrayList<String>()
        var buf = StringBuilder()
        for (p in pieces) {
            if (buf.isNotEmpty() && buf.length + p.length > partMaxBytes) {
                groups.add(buf.toString()); buf = StringBuilder()
            }
            buf.append(p)
        }
        if (buf.isNotEmpty()) groups.add(buf.toString())
        if (groups.isEmpty()) groups.add("")

        val total = groups.size
        val parts = ArrayList<String>(total)
        groups.forEachIndexed { seq, md ->
            val head = if (seq == 0) {
                part0(parsed, sha1, format, name, total).apply {
                    addProperty("seq", 0)
                    addProperty("total", total)
                    addProperty("md", md)
                }
            } else {
                JsonObject().apply {
                    addProperty("schema", TRE_SCHEMA)
                    addProperty("sha1", sha1)
                    addProperty("seq", seq)
                    addProperty("total", total)
                    addProperty("md", md)
                }
            }
            parts.add(head.toString())
        }
        return parts
    }

    /** 整本回传：服务端自己按 # / ## 切章 */
    fun buildWholeMd(parsed: TreParsed, sha1: String, format: String, name: String): String {
        val head = StringBuilder()
        head.append("# ").append((parsed.meta["title"] as? String) ?: name).append("\n\n")
        val author = (parsed.meta["author"] as? String).orEmpty()
        if (author.isNotBlank()) head.append("> 作者：").append(author).append("\n\n")
        val body = parsed.chapters.joinToString("\n\n") { ch ->
            "## " + ch.title.ifBlank { "正文" } + "\n\n" + chapterToMd(ch)
        }
        return JsonObject().apply {
            addProperty("schema", TRE_SCHEMA)
            addProperty("sha1", sha1)
            addProperty("format", format)
            addProperty("name", name)
            add("meta", GSON.toJsonTree(parsed.meta))
            addProperty("output", "md")
            addProperty("seq", 0)
            addProperty("total", 1)
            addProperty("md", head.toString() + body)
        }.toString()
    }

    fun extFor(format: String): String = when (format.lowercase()) {
        "epub" -> ".epub"
        "mobi" -> ".mobi"
        "azw", "azw3" -> ".azw3"
        "prc" -> ".prc"
        "pdf" -> ".pdf"
        "txt" -> ".txt"
        "md", "markdown" -> ".md"
        else -> ".bin"
    }
}

const val TRE_SCHEMA = "fnreader.ebook.v1"
