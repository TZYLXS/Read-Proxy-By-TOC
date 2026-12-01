package fnparse

import io.legado.app.utils.EncodingDetect
import org.jsoup.nodes.Element
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.nio.charset.Charset
import java.util.zip.GZIPInputStream
import java.util.zip.InflaterInputStream

data class Page(val url: String, val html: String, val charset: String, val bytes: ByteArray)

data class Chapter(val title: String, val url: String)

/** 书名归一化：去掉书名号、空白，用于识别目录里混入的封面/详情页条目 */
fun normBookName(s: String): String =
    s.replace("《", "").replace("》", "")
        .replace("「", "").replace("」", "")
        .replace("\u3000", "")
        .replace(Regex("\\s+"), "")
        .trim()

/** URL 归一化：忽略协议与末尾斜杠，用于判断目录条目是否就是书籍页自身 */
fun normUrl(u: String): String =
    u.trim().removePrefix("https://").removePrefix("http://").removeSuffix("/").lowercase()

data class ContentResult(val title: String, val paragraphs: List<String>, val ruleHit: Boolean)

/**
 * Android 风格抓取：URL 选项解析 + meta/ICU 编码检测（与 yuedu-pro EncodingDetect 一致）。
 */
class Fetcher(private val log: Logger) {

    fun fetch(rawUrl: String, methodOverride: String? = null, bodyOverride: String? = null, charsetOverride: String? = null, depth: Int = 0, insecure: Boolean = false): Page {
        val (url, opts) = splitUrlOpts(rawUrl)
        // 书源里 method 常写成小写 post/get，HttpURLConnection 会抛 Invalid HTTP method
        val method = (methodOverride ?: opts["method"] ?: "GET").trim().uppercase()
        val body = bodyOverride ?: opts["body"]
        val charsetOpt = charsetOverride ?: opts["charset"]
        val headers = mutableMapOf<String, String>()
        headers["User-Agent"] = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36"
        headers["Accept"] = "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8"
        headers["Accept-Language"] = "zh-CN,zh;q=0.9"
        headers["Accept-Encoding"] = "gzip, deflate"
        // 不少站点（如茶马小说）对无 Referer 的请求直接 403，默认按站点根目录补上
        runCatching { URL(url) }.getOrNull()?.let { u ->
            runCatching { headers["Referer"] = "${u.protocol}://${u.host}/" }
        }
        if (method == "POST") headers["Content-Type"] = "application/x-www-form-urlencoded"
        var respBody = ""
        var finalUrl = url
        var bytes = ByteArray(0)
        var charset = charsetOpt ?: ""

        var conn: HttpURLConnection? = null
        var reuseConn = false
        try {
            conn = URL(url).openConnection() as HttpURLConnection
            if (insecure && conn is javax.net.ssl.HttpsURLConnection) {
                conn.sslSocketFactory = INSECURE_SSL
                conn.hostnameVerifier = javax.net.ssl.HostnameVerifier { _, _ -> true }
            }
            conn.instanceFollowRedirects = true
            conn.connectTimeout = 15000
            conn.readTimeout = 25000
            conn.requestMethod = method
            headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            if (method != "GET" && !body.isNullOrEmpty()) {
                conn.doOutput = true
                conn.outputStream.use { it.write(body.toByteArray(Charset.forName("UTF-8"))) }
            }
            val code = conn.responseCode
            // 403/429 多为站点短时风控（同一请求头隔几秒再打就 200），退避 320ms 重试一次
            if ((code == 403 || code == 429) && depth == 0) {
                runCatching { conn.disconnect() }
                runCatching { Thread.sleep(320L) }
                return fetch(url, methodOverride, bodyOverride, charsetOverride, depth + 1, insecure)
            }
            // HttpURLConnection 不跟 http→https 跨协议/跨主机跳转（大量老书源域名已换），手动跟最多 4 跳
            if (code in 300..399 && depth < 4) {
                val loc = conn.getHeaderField("Location") ?: conn.getHeaderField("location")
                if (!loc.isNullOrBlank()) {
                    val next = runCatching { URL(URL(url), loc.trim()).toString() }.getOrDefault(loc.trim())
                    return fetch(next, methodOverride, bodyOverride, charsetOverride, depth + 1, insecure)
                }
            }
            val stream: InputStream = if (code >= 400) conn.errorStream ?: ByteArray(0).inputStream() else conn.inputStream
            bytes = stream.readAllBytesCompat()
            finalUrl = conn.url.toString()
            if (code >= 400) {
                throw IllegalStateException("HTTP $code（$finalUrl）")
            }
            // 服务器若压缩了响应，先解压再探测编码（304KB 目录页 gzip 后通常只剩 40–70KB）
            val enc = (conn.contentEncoding ?: "").lowercase()
            if (bytes.isNotEmpty()) {
                if (enc.contains("gzip")) bytes = GZIPInputStream(ByteArrayInputStream(bytes)).readAllBytesCompat()
                else if (enc.contains("deflate")) bytes = InflaterInputStream(ByteArrayInputStream(bytes)).readAllBytesCompat()
            }
            if (charset.isEmpty()) {
                val ct = conn.contentType ?: ""
                val m = Regex("charset=([\\w\\-]+)", RegexOption.IGNORE_CASE).find(ct)?.groupValues?.get(1)
                if (m != null) charset = m
            }
            if (charset.isEmpty()) {
                // 先做廉价的 meta/XML 头探测（只扫前 64KB），命中就不跑 ICU，也不全文 parse 一遍
                val head = bytes.copyOf(minOf(bytes.size, 65536))
                charset = sniffCharset(head) ?: runCatching { EncodingDetect.getHtmlEncode(head) }.getOrNull() ?: ""
            }
            if (charset.isEmpty()) charset = "UTF-8"
            respBody = decode(bytes, charset)
            // 读尽响应体后不断开：让 HttpURLConnection 把它放回 keep-alive 池，
            // 同一站点连续抓取可省掉 DNS+TCP+TLS（实测约 0.5s/次）
            reuseConn = true
        } catch (e: Exception) {
            // 大量老书源用的是过期/自签证书，PKIX 校验必挂；按宽松模式重试一次（与 Legado 一致）
            val m = ((e.message ?: "") + " " + (e.cause?.message ?: ""))
            val certIssue = e is javax.net.ssl.SSLException || m.contains("PKIX") ||
                m.contains("certification path") || m.contains("certificate_unknown")
            if (certIssue && !insecure && url.startsWith("https", ignoreCase = true)) {
                log.warn("TLS 证书校验失败，宽松模式重试 ${url.take(80)}：${m.take(100)}")
                runCatching { conn?.disconnect() }
                reuseConn = false
                return fetch(url, methodOverride, bodyOverride, charsetOverride, depth + 1, insecure = true)
            }
            throw e
        } finally {
            if (!reuseConn) conn?.disconnect()
        }
        return Page(finalUrl, respBody, charset, bytes)
    }

    /** 从 HTML/XML 头部（前 64KB）嗅探 charset，避免为大页面做全文 DOM 解析 */
    fun sniffCharset(head: ByteArray): String? {
        val text = String(head, Charsets.UTF_8)
        val patterns = listOf(
            Regex("(?i)<meta[^>]+charset\\s*=\\s*[\"']?([\\w\\-]+)"),
            Regex("(?i)<meta[^>]+content\\s*=\\s*[\"'][^\"']*charset\\s*=\\s*([\\w\\-]+)"),
            Regex("(?i)<\\?xml[^>]+encoding\\s*=\\s*[\"']([\\w\\-]+)")
        )
        for (p in patterns) {
            p.find(text)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }?.let { return normalizeCharset(it) }
        }
        return null
    }

    fun decode(bytes: ByteArray, charset: String): String {
        val name = normalizeCharset(charset)
        return runCatching { String(bytes, Charset.forName(name)) }.getOrElse { String(bytes, Charsets.UTF_8) }
    }

    private fun normalizeCharset(c: String): String {
        val t = c.trim().trim('"', '\'', ';').lowercase()
        return when {
            t.isEmpty() -> "UTF-8"
            t.startsWith("gb") || t == "gb2312" -> "GB18030"
            t == "utf8" -> "UTF-8"
            t == "big5" -> "Big5"
            else -> t
        }
    }

    /** 解析 Legado 选项语法：url,{method:'POST',body:'k={{key}}',charset:'gbk'} */
    fun splitUrlOpts(raw: String): Pair<String, Map<String, String>> {
        val idx = raw.indexOf(",{")
        if (idx < 0) return raw.trim() to emptyMap()
        val url = raw.substring(0, idx).trim()
        val optText = raw.substring(idx + 1).trim()
        val opts = mutableMapOf<String, String>()
        runCatching {
            val o = com.google.gson.JsonParser.parseString(optText.replace('\'', '"')).asJsonObject
            o.keySet().forEach { k ->
                val v = o.get(k)
                if (v != null && v.isJsonPrimitive) opts[k] = v.asString
            }
        }
        return url to opts
    }
}

/** 宽松 TLS：只用于证书校验失败后的重试（老书源大量用过期/自签证书） */
private val INSECURE_SSL: javax.net.ssl.SSLSocketFactory by lazy {
    val tm = object : javax.net.ssl.X509TrustManager {
        override fun checkClientTrusted(chain: Array<out java.security.cert.X509Certificate>?, authType: String?) {}
        override fun checkServerTrusted(chain: Array<out java.security.cert.X509Certificate>?, authType: String?) {}
        override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> = arrayOf()
    }
    val ctx = javax.net.ssl.SSLContext.getInstance("TLS")
    ctx.init(null, arrayOf<javax.net.ssl.TrustManager>(tm), java.security.SecureRandom())
    ctx.socketFactory
}

fun InputStream.readAllBytesCompat(): ByteArray {
    val out = ByteArrayOutputStream()
    val buf = ByteArray(8192)
    while (true) {
        val n = read(buf)
        if (n < 0) break
        out.write(buf, 0, n)
    }
    return out.toByteArray()
}

class WebBook(private val engine: Engine) {

    private val fetcher = Fetcher(engine.log)

    /** 抓任意 URL 的文本（测试所有源时探测域名可达性 / 添加网络源时取 JSON） */
    fun fetchText(url: String): String = fetcher.fetch(url).html

    private fun buildSearchUrl(raw0: String, base: String): String {
        if (raw0.startsWith("http://") || raw0.startsWith("https://")) return raw0
        // base 常带 #尾巴 / 中文字符，URI() 会直接抛异常，先清理再解析，避免相对 searchUrl 漏补域名
        val cleanBase = base.substringBefore('#').trim()
        val u = runCatching { java.net.URI(cleanBase) }.getOrNull()
            ?: runCatching { java.net.URL(cleanBase).toURI() }.getOrNull()
        if (u == null) {
            val m = Regex("^(https?://[^/]+)").find(cleanBase)?.groupValues?.get(1)
            if (m != null) {
                return when {
                    raw0.startsWith("//") -> "${cleanBase.substringBefore(':')}:$raw0"
                    raw0.startsWith("/") -> m + raw0
                    else -> "$m/$raw0"
                }
            }
            return raw0
        }
        val scheme = u.scheme ?: return raw0
        if (raw0.startsWith("//")) return "$scheme:$raw0"
        val authority = u.authority
        if (raw0.startsWith("/") && authority != null) return "$scheme://$authority$raw0"
        return runCatching { u.resolve(raw0).toString() }.getOrElse { raw0 }
    }

    /**
     * Legado 的 `<js>...</js>` URL 规则：块内求值、块外原样拼接。
     * 宜搜、番茄等用 JS 现算签名 URL 的书源，searchUrl 整段就是 <js>…</js>，
     * 旧实现把它当字面量交给 URL() → "no protocol: <js>"。
     */
    private fun evalInlineJs(src: BookSource, rule: String, extras: Map<String, String> = emptyMap()): String {
        val trimmed = rule.trim()
        // 整段 @js: 形式的 URL 规则（只有前面没有其它规则时才整体求值）
        if (trimmed.startsWith("@js:", ignoreCase = true)) {
            val a = AnalyzeRuleLite(engine, src).setContent(null, src.bookSourceUrl)
            val vars = HashMap<String, String>(extras)
            vars["baseUrl"] = src.bookSourceUrl
            vars["source"] = src.bookSourceUrl
            vars["cookie"] = ""
            return a.evalJs(trimmed.substring(4), null, vars).trim()
        }
        if (rule.indexOf("<js>", 0, true) < 0) {
            // {{ 多行 JS }} 内嵌块（如 {{ ...source.getKey()... }}/novel/search?q={{java.encodeURI(key)}}）
            if (rule.contains("{{")) return evalBraces(src, rule, extras)
            return rule
        }
        val a = AnalyzeRuleLite(engine, src).setContent(null, src.bookSourceUrl)
        val vars = HashMap<String, String>(extras)
        vars["baseUrl"] = src.bookSourceUrl
        vars["source"] = src.bookSourceUrl
        vars["cookie"] = ""
        val sb = StringBuilder(rule.length)
        var i = 0
        while (i < rule.length) {
            val s = rule.indexOf("<js>", i, ignoreCase = true)
            if (s < 0) { sb.append(rule, i, rule.length); break }
            sb.append(rule, i, s)
            val e = rule.indexOf("</js>", s + 4, ignoreCase = true)
            if (e < 0) { sb.append(rule, s + 4, rule.length); break }
            sb.append(a.evalJs(rule.substring(s + 4, e), null, vars))
            i = e + 5
        }
        return sb.toString().trim()
    }

    /** 求值 URL 规则里的 {{ JS }} 内嵌块（块外原样保留） */
    private fun evalBraces(src: BookSource, rule: String, extras: Map<String, String> = emptyMap()): String {
        val a = AnalyzeRuleLite(engine, src).setContent(null, src.bookSourceUrl)
        val vars = HashMap<String, String>(extras)
        vars["baseUrl"] = src.bookSourceUrl
        vars["source"] = src.bookSourceUrl
        vars["cookie"] = ""
        val sb = StringBuilder(rule.length)
        var i = 0
        while (i < rule.length) {
            val s = rule.indexOf("{{", i)
            if (s < 0) { sb.append(rule, i, rule.length); break }
            sb.append(rule, i, s)
            val e = rule.indexOf("}}", s + 2)
            if (e < 0) { sb.append(rule, s, rule.length); break }
            val code = rule.substring(s + 2, e).trim().replace("%20", " ").replace("%09", "\t").replace("%0A", "\n")
            sb.append(a.evalJs(code, null, vars))
            i = e + 2
        }
        return sb.toString().trim()
    }

    /** 把 JS 拼出来的原始中文字符百分号编码（等价 OkHttp 的 URL 规范化），已转义的 %xx 不动 */
    private fun canonUrl(u: String): String {
        val t = u.trim()
        if (t.isEmpty()) return t
        var need = false
        for (c in t) if (c.code > 127 || c == ' ') { need = true; break }
        if (!need) return t
        val sb = StringBuilder(t.length + 16)
        for (c in t) {
            when {
                c.code > 127 -> sb.append(java.net.URLEncoder.encode(c.toString(), "UTF-8"))
                c == ' ' -> sb.append("%20")
                else -> sb.append(c)
            }
        }
        return sb.toString()
    }

    fun search(src: BookSource, key: String, page: Int = 1): List<Map<String, Any?>> {
        val rule = src.ruleSearch ?: throw IllegalStateException("书源未配置 ruleSearch")
        if (src.searchUrl.isBlank()) throw IllegalStateException("书源未配置 searchUrl")
        val raw0 = src.searchUrl
            .replace("{{key}}", enc(key))
            .replace("{{keyword}}", enc(key))
            .replace("{{searchKey}}", enc(key))
            .replace("{{page}}", page.toString())
        // <js> 形式的 searchUrl：带 key/page 求值出真实地址（Legado 行为）
        val rawJs = evalInlineJs(src, raw0, mapOf("key" to key, "page" to page.toString()))
        // Legado 的 URL 选项尾巴（url,{method:'POST',body:'…'}）不能参与 URI 解析，
        // 否则 "search.php,{…}" 解析失败，相对路径永远补不上域名 → "no protocol: search.php"
        val optAt = rawJs.indexOf(",{")
        val urlPart = if (optAt >= 0) rawJs.substring(0, optAt) else rawJs
        val optPart = if (optAt >= 0) rawJs.substring(optAt) else ""
        val raw = canonUrl(buildSearchUrl(urlPart, src.bookSourceUrl)) + optPart
        if (!raw.startsWith("http://") && !raw.startsWith("https://"))
            throw IllegalStateException("书源地址无法补全（bookSourceUrl=${src.bookSourceUrl}，searchUrl=$urlPart）")
        val pg = fetcher.fetch(raw)
        engine.log.debug("搜索页 ${pg.url} 编码=${pg.charset} 长度=${pg.html.length}")
        val listRule = rule.bookList
        if (listRule.isNullOrBlank()) throw IllegalStateException("ruleSearch.bookList 为空")
        val els = AnalyzeRuleLite(engine, src).setContent(pg.html, pg.url).getElements(listRule)
        if (els.isEmpty()) {
            // 兼容：搜索直接返回详情页
            if (rule.name != null && !rule.name.isNullOrBlank()) {
                return listOf(parseBookFromElement(src, pg, pg.html))
            }
            throw IllegalStateException("搜索无结果：规则未命中（${src.bookSourceName}）")
        }
        val out = ArrayList<Map<String, Any?>>(els.size)
        for (el in els) {
            out.add(parseSearchItem(src, pg.url, el, rule))
        }
        return out
    }

    private fun parseSearchItem(src: BookSource, pageUrl: String, el: Any, rule: io.legado.app.data.entities.rule.SearchRule): Map<String, Any?> {
        val a = AnalyzeRuleLite(engine, src).setContent(el, pageUrl)
        fun s(r: String?): String = if (r.isNullOrBlank()) "" else a.getString(r).trim()
        val name = s(rule.name)
        val bookUrl = if (rule.bookUrl.isNullOrBlank()) pageUrl else a.getString(rule.bookUrl, isUrl = true)
        return mapOf(
            "name" to name,
            "author" to s(rule.author),
            "bookUrl" to bookUrl,
            "coverUrl" to if (rule.coverUrl.isNullOrBlank()) "" else a.getString(rule.coverUrl, isUrl = true),
            "intro" to s(rule.intro),
            "kind" to s(rule.kind),
            "lastChapter" to s(rule.lastChapter),
            "wordCount" to s(rule.wordCount),
            "origin" to src.bookSourceUrl,
            "source" to src.bookSourceName
        )
    }

    private fun parseBookFromElement(src: BookSource, pg: Page, html: String): Map<String, Any?> {
        val info = bookInfo(src, pg.url)
        return info
    }

    fun bookInfo(src: BookSource, bookUrl: String): Map<String, Any?> {
        val pg = fetcher.fetch(bookUrl)
        val r = src.ruleBookInfo
        val a = AnalyzeRuleLite(engine, src).setContent(pg.html, pg.url)
        // Legado 语义：init 规则的结果作为后续字段的解析基准（宜搜这类源 init=$.coverInfo）
        if (r?.init != null && !r.init.isNullOrBlank()) {
            val sub = a.getString(r.init)
            if (sub.isNotBlank()) a.setContent(sub, pg.url)
        }
        fun s(x: String?): String = if (x.isNullOrBlank()) "" else a.getString(x).trim()
        val tocUrl = if (r?.tocUrl?.isNullOrBlank() != false) "" else a.getString(r.tocUrl, isUrl = true)
        return mapOf(
            "name" to s(r?.name),
            "author" to s(r?.author),
            "intro" to s(r?.intro),
            "kind" to s(r?.kind),
            "coverUrl" to if (r?.coverUrl?.isNullOrBlank() != false) "" else a.getString(r.coverUrl, isUrl = true),
            "wordCount" to s(r?.wordCount),
            "lastChapter" to s(r?.lastChapter),
            "updateTime" to s(r?.updateTime),
            "tocUrl" to tocUrl,
            "bookUrl" to pg.url
        )
    }

    /**
 * 目录页顶部「最新章节」通常是正文末尾若干章的倒序重复（唐三、笔趣阁一类站点常见），
 * 规则会把这两段一起抓进来，拼起来就成「前段倒序 + 后段正序」。
 * 这里识别「前 k 条 == 末尾 k 条的倒序」并砍掉前缀，恢复成单一正序目录。
 */
private fun stripReversedHead(list: List<Chapter>): List<Chapter> {
    if (list.size < 5) return list
    val maxK = minOf(list.size / 3, 300)
    var best = 0
    var k = 1
    while (k <= maxK) {
        var same = true
        var i = 0
        while (i < k) {
            if (list[i].url != list[list.size - 1 - i].url) { same = false; break }
            i++
        }
        if (same) { best = k; k++ } else if (best == 0 && k > 4) break else break
    }
    return if (best >= 3) list.subList(best, list.size) else list
}

/** 从「第5322章 / 第五千三百三十二章」里取出章节序号，取不到返回 0 */
private fun chapterNo(title: String): Int {
    val m = Regex("第\\s*([0-9一二三四五六七八九十百千两零]+)\\s*[章节回话]").find(title) ?: return 0
    val t = m.groupValues[1]
    if (t.length > 9) return 0
    if (t.all { it.isDigit() }) return t.toIntOrNull() ?: 0
    var res = 0
    var num = 0
    for (ch in t) {
        val d = when (ch) {
            '零' -> 0; '一' -> 1; '二', '两' -> 2; '三' -> 3; '四' -> 4
            '五' -> 5; '六' -> 6; '七' -> 7; '八' -> 8; '九' -> 9; else -> -1
        }
        if (d >= 0) { num = num * 10 + d; continue }
        val unit = when (ch) { '十' -> 10; '百' -> 100; '千' -> 1000; else -> 0 }
        if (unit == 0) return 0
        if (num == 0) num = 1
        res += num * unit
        num = 0
    }
    return res + num
}

/**
 * 目录顺序归一：站点常把「最新章节」（倒序）和「正文卷」（正序）一起抓进来，
 * 去重后就是「前段倒序 + 后段正序」。标题里能认出章节号时直接按序号升序稳定排序，
 * 认不出（纯标题目录）就退回「砍掉与末尾成反序的前缀」。
 */
private fun normalizeOrder(list: List<Chapter>, name: String = "", engine: Engine? = null): List<Chapter> {
    if (list.size < 5) return list
        val nos = list.map { chapterNo(it.title) }
        val valid = nos.count { it > 0 }
        var breaks = 0
        for (i in 1 until nos.size) if (nos[i] <= nos[i - 1]) breaks++
        if (valid < nos.size * 8 / 10) {
            val cut = stripReversedHead(list)
            if (cut.size != list.size) engine?.log?.info("[toc] 《$name》章号识别不足，前缀裁剪：${list.size} → ${cut.size} 条")
            return cut
        }
        // 整体倒序（首章号大于末章号）或逆序断点过多都重排；只看断点会漏掉
        // “头部 50 条最新章节倒序 + 正文卷正序”这种局部反序（断点占比不到 5%）
        val descendingOverall = nos.first() > nos.last()
        if (!descendingOverall && breaks <= nos.size / 20) return list
        val sorted = list.indices.sortedWith(compareBy({ nos[it] }, { it })).map { list[it] }
        engine?.log?.info("[toc] 《$name》已按章号重排：${list.size} 条，${list.first().title} → ${sorted.first().title}")
        return sorted
}

    fun toc(src: BookSource, bookUrl: String, tocUrl: String?, name: String): Pair<List<Chapter>, Boolean> {
        val r = src.ruleToc ?: throw IllegalStateException("书源未配置 ruleToc")
        val listRule = r.chapterList
        if (listRule.isNullOrBlank()) throw IllegalStateException("ruleToc.chapterList 为空")
        val target = if (!tocUrl.isNullOrBlank()) tocUrl else bookUrl
        val t0 = nowMs()
        val pg = fetcher.fetch(target)
        val fetchMs = nowMs() - t0
        val t1 = nowMs()
        val a = AnalyzeRuleLite(engine, src).setContent(pg.html, pg.url)
        val preJs = r.preUpdateJs
        if (!preJs.isNullOrBlank()) a.evalJs(preJs, pg.html)
        val reverse = listRule.trim().startsWith("-")
        val cleanRule = listRule.trim().removePrefix("-")
        val els = a.getElements(cleanRule)
        if (els.isEmpty()) throw IllegalStateException("目录规则未命中（${src.bookSourceName}）")
        val chapters = ArrayList<Chapter>(els.size)
        // 逐章解析：复用同一个 AnalyzeRuleLite（只 setContent），规则链已有缓存；
        // "a@href"/"a@text" 这类单步 CSS 直接走 jsoup 快路径，绕开规则引擎
        val ia = AnalyzeRuleLite(engine, src)
        val titleRule = r.chapterName
        val urlRule = r.chapterUrl
        val fastTitle = simpleRule(titleRule)
        val fastUrl = simpleRule(urlRule)
        for (el in els) {
            val e = el as? Element
            val title = (if (e != null && fastTitle != null) fastExtract(e, fastTitle, false, pg.url) else null)
                ?: if (titleRule.isNullOrBlank()) (e?.text()?.trim() ?: "")
                else ia.setContent(el, pg.url).getString(titleRule).trim()
            val url = (if (e != null && fastUrl != null) fastExtract(e, fastUrl, true, pg.url) else null)
                ?: if (urlRule.isNullOrBlank()) (e?.let { it.absUrl("href").ifEmpty { it.attr("href") } } ?: "")
                else ia.setContent(el, pg.url).getString(urlRule, isUrl = true)
            if (url.isBlank()) continue
            chapters.add(Chapter(title, url))
        }
        val parseMs = nowMs() - t1
        val total = fetchMs + parseMs
        if (total >= 800 || els.size >= 1000) {
            engine?.log?.info("[toc] 《$name》${els.size} 章：抓取 ${fetchMs}ms / 解析 ${parseMs}ms（总计 ${total}ms，快路径 ${fastTitle != null && fastUrl != null}）")
        }
        if (reverse) chapters.reverse()
        val dedup = LinkedHashMap<String, Chapter>()
        for (c in chapters) dedup.putIfAbsent(c.url, c)
        var list = normalizeOrder(dedup.values.toList(), name, engine)
        // 去噪：目录里常混入书籍详情页自身（标题为空、URL 就是 bookUrl），该页没有正文，
        // 会让整本抓取永远缺一章、断点无限续抓（faloo 的这条即如此）；其次是标题等于书名的封面条目
        if (list.size > 1) {
            val effName = name.ifBlank {
                runCatching {
                    val d = org.jsoup.Jsoup.parse(pg.html, pg.url)
                    val og = d.selectFirst("meta[property=og:title]")?.attr("content") ?: ""
                    if (og.isNotBlank()) og
                    else d.title().substringBefore('_').substringBefore('|').substringBefore('-').trim()
                }.getOrDefault("")
            }
            val bookNorm = normBookName(effName)
            val selfUrl = normUrl(bookUrl)
            val cleaned = list.filter { c ->
                val t = normBookName(c.title)
                if (normUrl(c.url) == selfUrl) return@filter false
                if (t.isEmpty()) return@filter false
                if (bookNorm.isNotEmpty() && t == bookNorm) return@filter false
                true
            }
            if (cleaned.isNotEmpty() && cleaned.size < list.size) {
                engine?.log?.info("[toc] 《$effName》剔除封面/详情页条目 ${list.size - cleaned.size} 条（${list.filter { it !in cleaned }.joinToString("; ") { "'${it.title}' ${it.url}" }}）")
                list = cleaned
            }
        }
        return list to true
    }

    // ---- 单步 CSS 规则快路径（仅用于 toc 逐章取标题/链接） ----
    data class SimpleRule(val sel: String, val attr: String)

    fun simpleRule(rule: String?): SimpleRule? {
        if (rule.isNullOrBlank()) return null
        val t = rule.trim()
        if (t.startsWith("-") || t.startsWith("/") || t.startsWith("$")) return null
        if (t.contains("@js") || t.contains("##") || t.contains("{{") || t.contains("||") ||
            t.contains("&&") || t.contains("@@") || t.contains("%%")) return null
        val at = t.lastIndexOf('@')
        val sel = if (at < 0) t else t.substring(0, at).trim()
        val attr = if (at < 0) "text" else t.substring(at + 1).trim().lowercase()
        if (attr.isEmpty()) return null
        if (!attr.matches(Regex("[a-z0-9:_-]+"))) return null
        if (sel.isNotEmpty()) {
            if (!sel.matches(Regex("[A-Za-z0-9*][A-Za-z0-9 ._#\\->:\\[\\]=\"'~^$|]*"))) return null
            if (Regex("\\.\\d+").containsMatchIn(sel)) return null // Legado 的 a.0 索引语法，交给规则引擎
        }
        return SimpleRule(sel, attr)
    }

    fun fastExtract(e: Element, r: SimpleRule, isUrl: Boolean, base: String): String? {
        val el = if (r.sel.isBlank()) e else runCatching { e.selectFirst(r.sel) }.getOrNull() ?: return null
        val v = when (r.attr) {
            "text" -> el.text()
            "owntext" -> el.ownText()
            "html", "outerhtml" -> el.html()
            "href" -> el.absUrl("href").ifEmpty { el.attr("href") }
            "src" -> el.absUrl("src").ifEmpty { el.attr("src") }
            else -> el.attr(r.attr)
        }
        if (isUrl && v.isNotBlank()) return resolveUrl(v, base)
        return v
    }

    private fun resolveUrl(u: String, base: String): String {
        if (u.startsWith("http://") || u.startsWith("https://")) return u
        return runCatching { java.net.URI(base).resolve(u).toString() }.getOrDefault(u)
    }

    fun content(src: BookSource, chapterUrl: String, bookUrl: String, title: String): ContentResult {
        val r = src.ruleContent
        val rule = r?.content
        if (rule.isNullOrBlank()) throw IllegalStateException("书源未配置 ruleContent.content")
        var pg = fetcher.fetch(chapterUrl)
        val paras = ArrayList<String>()
        var realTitle = title
        var hit = false
        var pageUrl = pg.url
        var loop = 0
        val seen = HashSet<String>()
        while (loop < 5 && seen.add(pageUrl)) {
            loop++
            val a = AnalyzeRuleLite(engine, src).setContent(pg.html, pageUrl)
            val text = a.getString(rule, unescape = true)
            if (text.isNotBlank()) hit = true
            paras.addAll(splitParagraphs(text))
            if (!r?.title.isNullOrBlank()) {
                val t = a.getString(r.title).trim()
                if (t.isNotEmpty() && realTitle.isBlank()) realTitle = t
            }
            val next = if (r?.nextContentUrl.isNullOrBlank() != false) "" else a.getString(r.nextContentUrl, isUrl = true)
            if (next.isBlank() || next == pageUrl) break
            pg = fetcher.fetch(next)
            pageUrl = pg.url
        }
        if (!hit || paras.isEmpty()) throw IllegalStateException("正文规则未命中（${src.bookSourceName}）")
        return ContentResult(realTitle, paras, hit)
    }

    private fun splitParagraphs(text: String): List<String> {
        val clean = cleanContent(text)
        if (clean.isBlank()) return emptyList()
        return clean.split(Regex("\\n+"))
            .map { it.trim().replace('\u00A0', ' ') }
            .filter { it.isNotEmpty() }
    }

    /** 安卓 HtmlUtils.text 等价：br/p/div 变换行，去标签，反转义实体 */
    private fun cleanContent(s: String): String {
        if (s.indexOf('<') < 0) return s
        var t = s.replace(Regex("(?i)<br\\s*/?>"), "\n")
            .replace(Regex("(?i)</?p\\s*>"), "\n")
            .replace(Regex("(?i)</?div\\s*>"), "\n")
            .replace(Regex("(?i)</?li\\s*>"), "\n")
        t = t.replace(Regex("<[^>]+>"), "")
        t = org.apache.commons.text.StringEscapeUtils.unescapeHtml4(t)
        return t.replace(Regex("[\\t ]+"), " ").replace(Regex("\\n\\s*\\n+"), "\n")
    }

    private fun enc(s: String): String = java.net.URLEncoder.encode(s, "UTF-8")
}
