package fnparse

import io.legado.app.model.analyzeRule.AnalyzeByJSonPath
import io.legado.app.model.analyzeRule.AnalyzeByJSoup
import io.legado.app.model.analyzeRule.AnalyzeByXPath
import io.legado.app.model.analyzeRule.RuleAnalyzer
import org.mozilla.javascript.Context
import org.mozilla.javascript.Scriptable
import org.mozilla.javascript.ScriptableObject
import java.util.concurrent.ConcurrentHashMap

/**
 * 安卓同款规则解析：直接复用 yuedu-pro 的 AnalyzeByJSoup / AnalyzeByXPath /
 * AnalyzeByJSonPath / RuleAnalyzer，按 Legado AnalyzeRule 的链式语义执行。
 * 支持 @css: / @XPath: / @Json: / @js: / ##正则##替换 / {{内嵌}} / @get:变量。
 */
class AnalyzeRuleLite(private val engine: Engine?, private val source: BookSource? = null) {

    enum class Mode { Default, Json, XPath, Js }

    data class Step(
        val mode: Mode,
        val rule: String,
        val replaceRegex: String = "",
        val replacement: String = "",
        val replaceFirst: Boolean = false,
        val getVar: String = ""
    )

    var content: Any? = null
        private set
    var baseUrl: String? = null
        private set

    private var jsoup: AnalyzeByJSoup? = null
    private var xpath: AnalyzeByXPath? = null
    private var jsonPath: AnalyzeByJSonPath? = null

    companion object {
        val vars = ConcurrentHashMap<String, String>()

        /** 规则串 → 步骤链缓存：toc 逐章取标题/链接时避免重复解析同一规则 */
        private val stepCache = ConcurrentHashMap<String, List<Step>>()

        /** 失败 JS 的去重时间戳（毫秒），用于日志限流 */
        private val jsFailAt = ConcurrentHashMap<String, Long>()

        fun stepsOf(rule: String): List<Step> {
            stepCache[rule]?.let { return it }
            val steps = AnalyzeRuleLite(null).parseChain(rule)
            if (stepCache.size > 2000) stepCache.clear()
            stepCache[rule] = steps
            return steps
        }
    }

    fun setContent(c: Any?, base: String? = null): AnalyzeRuleLite {
        content = c
        baseUrl = base
        jsoup = null; xpath = null; jsonPath = null
        return this
    }

    private fun jsoupOf(c: Any): AnalyzeByJSoup {
        jsoup?.let { return it }
        val j = AnalyzeByJSoup(c)
        jsoup = j
        return j
    }

    private fun xpathOf(c: Any): AnalyzeByXPath {
        xpath?.let { return it }
        val x = AnalyzeByXPath(c)
        xpath = x
        return x
    }

    private fun jsonOf(c: Any): AnalyzeByJSonPath {
        jsonPath?.let { return it }
        val j = AnalyzeByJSonPath(c)
        jsonPath = j
        return j
    }

    // ---- 链式规则解析 ----

    fun parseChain(ruleStr: String): List<Step> {
        val out = ArrayList<Step>()
        var i = 0
        var buf = StringBuilder()
        var mode = Mode.Default
        fun flush() {
            val seg = buf.toString().trim()
            buf = StringBuilder()
            if (seg.isEmpty()) return
            out.add(parseSegment(seg, mode))
        }
        while (i < ruleStr.length) {
            val c = ruleStr[i]
            // Legado 的 <js>…</js> 内联块：位置任意（class.book_list@tag.li<js>…</js> 这种也常见）
            if (ruleStr.regionMatches(i, "<js>", 0, 4, true)) {
                flush()
                val end = ruleStr.indexOf("</js>", i + 4, ignoreCase = true)
                if (end < 0) {
                    out.add(Step(Mode.Js, ruleStr.substring(i + 4).trim()))
                    return out
                }
                out.add(Step(Mode.Js, ruleStr.substring(i + 4, end).trim()))
                i = end + 5
                continue
            }
            if (c == '@' && i + 1 < ruleStr.length) {
                val rest = ruleStr.substring(i + 1).lowercase()
                when {
                    rest.startsWith("js:") -> {
                        flush()
                        // @js: 之后整段都是 JS
                        out.add(Step(Mode.Js, ruleStr.substring(i + 4).trim()))
                        return out
                    }
                    rest.startsWith("xpath:") -> {
                        flush(); mode = Mode.XPath; i += 7; continue
                    }
                    rest.startsWith("json:") -> {
                        flush(); mode = Mode.Json; i += 6; continue
                    }
                    rest.startsWith("css:") -> {
                        flush(); mode = Mode.Default; i += 5; continue
                    }
                    rest.startsWith("get:") -> {
                        flush()
                        var end = i + 5
                        while (end < ruleStr.length && "@".indexOf(ruleStr[end]) < 0) end++
                        out.add(Step(Mode.Default, "", getVar = ruleStr.substring(i + 5, end).trim()))
                        i = end
                        continue
                    }
                }
            }
            buf.append(c)
            i++
        }
        flush()
        return out
    }

    private fun parseSegment(seg0: String, mode0: Mode): Step {
        var seg = seg0
        var regex = ""
        var repl = ""
        var first = false
        val parts = seg.split("##")
        if (parts.size >= 2) {
            seg = parts[0].trim()
            regex = parts[1]
            if (parts.size >= 3) repl = parts[2]
            first = parts.size >= 4
        }
        var mode = mode0
        if (seg.startsWith("@CSS:", true)) seg = seg.substring(5)
        else if (seg.startsWith("@@")) seg = seg.substring(2)
        if (mode == Mode.Default) {
            when {
                seg.startsWith("/") -> mode = Mode.XPath
                seg.startsWith("$") -> mode = Mode.Json
            }
        }
        return Step(mode, seg, regex, repl, first)
    }

    private fun apply(step: Step, input: Any?, listMode: Boolean, isUrl: Boolean): Any {
        if (step.getVar.isNotEmpty()) {
            return vars[step.getVar] ?: ""
        }
        if (step.rule.isEmpty()) return input ?: ""
        return when (step.mode) {
            Mode.Js -> evalJs(prepareJs(step.rule, input), input)
            Mode.Json -> if (listMode) runCatching { jsonOf(input ?: "").getStringList(step.rule) }
                .getOrNull() ?: emptyList<String>()
            else runCatching { jsonOf(input ?: "").getString(step.rule) }.getOrNull() ?: ""
            Mode.XPath -> if (listMode) runCatching { xpathOf(input ?: "").getStringList(step.rule) }
                .getOrNull() ?: emptyList<String>()
            else runCatching { xpathOf(input ?: "").getString(step.rule) }.getOrNull() ?: ""
            Mode.Default -> {
                if (listMode) runCatching { jsoupOf(input ?: "").getStringList(step.rule) }
                    .getOrNull() ?: emptyList<String>()
                else if (isUrl) runCatching { jsoupOf(input ?: "").getString0(step.rule) }.getOrNull() ?: ""
                else runCatching { jsoupOf(input ?: "").getString(step.rule) }.getOrNull() ?: ""
            }
        }
    }

    /** Legado 的 `@@规则` 语法：在 JS 里插入某条规则的求值结果（作为字符串字面量） */
    private fun prepareJs(raw: String, input: Any?): String {
        if (!raw.contains("@@")) return raw
        return Regex("@@([^@\\n]+)").replace(raw) { m ->
            val v = runCatching {
                AnalyzeRuleLite(engine, source).setContent(input?.toString() ?: "", baseUrl)
                    .getString(m.groupValues[1])
            }.getOrDefault("")
            "\"" + v.replace("\\", "\\\\").replace("\"", "\\\"").replace("\r", "").replace("\n", "\\n") + "\""
        }
    }

    private fun replaceRegex(s: String, step: Step): String {
        if (step.replaceRegex.isEmpty()) return s
        return runCatching {
            val re = Regex(step.replaceRegex)
            if (step.replaceFirst) re.findAll(s).firstOrNull()?.value?.replace(re, step.replacement) ?: ""
            else s.replace(re, step.replacement)
        }.getOrElse { s }
    }

    fun getString(rule: String?, unescape: Boolean = false, isUrl: Boolean = false): String {
        if (rule.isNullOrBlank()) return ""
        // Legado 的 <js>…</js> 混写：块内求值、块外按普通规则解析，逐段串联
        if (rule.indexOf("<js>", 0, true) >= 0) return getStringScripts(rule, unescape, isUrl)
        val expanded = expandInner(rule)
        var result: Any? = content ?: return ""
        for (step in stepsOf(expanded)) {
            result = apply(step, result, false, isUrl)
            if (step.replaceRegex.isNotEmpty()) result = replaceRegex(result.toString(), step)
        }
        // JSONPath 命中对象/数组时给 JSON 文本，而不是 Java 的 {k=v} 形式（否则 init 基准无法继续解析）
        var str = when (val v = result) {
            is Map<*, *> -> com.google.gson.Gson().toJson(v)
            is List<*> -> com.google.gson.Gson().toJson(v)
            else -> v?.toString() ?: ""
        }
        if (unescape) str = org.apache.commons.text.StringEscapeUtils.unescapeHtml4(str)
        if (isUrl) {
            if (str.isBlank()) return baseUrl ?: ""
            return resolveUrl(str)
        }
        return str
    }

    /** 处理 `规则\n<js>代码</js>` 这类混写：逐段执行，上段结果作为下段 content */
    private fun getStringScripts(rule: String, unescape: Boolean, isUrl: Boolean): String {
        var text = content?.toString() ?: ""
        var i = 0
        while (i < rule.length) {
            val s = rule.indexOf("<js>", i, true)
            val segEnd = if (s < 0) rule.length else s
            val seg = rule.substring(i, segEnd).trim()
            if (seg.isNotEmpty() && text.isNotEmpty()) {
                text = runCatching {
                    AnalyzeRuleLite(engine, source).setContent(text, baseUrl).getString(seg)
                }.getOrDefault(text)
            }
            if (s < 0) break
            val e = rule.indexOf("</js>", s + 4, true)
            val code = if (e < 0) rule.substring(s + 4) else rule.substring(s + 4, e)
            val v = evalJs(code, text, emptyMap())
            if (v.isNotBlank()) text = v
            i = if (e < 0) rule.length else e + 5
        }
        var out = text
        if (unescape) out = org.apache.commons.text.StringEscapeUtils.unescapeHtml4(out)
        return if (isUrl) resolveUrl(out) else out
    }

    fun getStringList(rule: String?): List<String> {
        if (rule.isNullOrBlank()) return emptyList()
        val expanded = expandInner(rule)
        var result: Any? = content ?: return emptyList()
        for (step in stepsOf(expanded)) {
            result = apply(step, result, true, false)
            if (step.replaceRegex.isNotEmpty()) result = replaceRegex(result.toString(), step)
        }
        return when (result) {
            is List<*> -> result.map { it?.toString() ?: "" }
            is String -> if (result.isEmpty()) emptyList() else result.split("\n")
            else -> emptyList()
        }
    }

    fun getElements(rule: String?): List<Any> {
        if (rule.isNullOrBlank()) return emptyList()
        val steps = parseChain(expandInner(rule))
        var result: Any? = content ?: return emptyList()
        for (step in steps) {
            result = when (step.mode) {
                Mode.Js -> evalJs(step.rule, result)
                Mode.Json -> runCatching { jsonOf(result ?: "").getList(step.rule) }.getOrNull() ?: emptyList<Any>()
                Mode.XPath -> runCatching { xpathOf(result ?: "").getElements(step.rule) }.getOrNull() ?: emptyList<Any>()
                Mode.Default -> runCatching { jsoupOf(result ?: "").getElements(step.rule) }.getOrNull()
                    ?: emptyList<Any>()
            }
        }
        return when (val r = result) {
            is List<*> -> r.filterNotNull()
            else -> emptyList()
        }
    }

    // ---- 内嵌规则与 JS ----

    private fun expandInner(rule: String): String {
        if (!rule.contains("{{")) return rule
        return RuleAnalyzer(rule).innerRule("{{", 2, 2) { inner ->
            val v = runCatching { evalJs(inner, content) }.getOrNull()
            if (v != null && v.isNotBlank()) v else runCatching { getString(inner) }.getOrNull()
        }
    }

    fun evalJs(js: String, input: Any?, extra: Map<String, String> = emptyMap()): String {
        val ctx = Context.enter()
        try {
            ctx.optimizationLevel = -1
            ctx.languageVersion = Context.VERSION_ES6
            val scope = ctx.initStandardObjects()
            ScriptableObject.putProperty(scope, "result", Context.javaToJS(input?.toString() ?: "", scope))
            ScriptableObject.putProperty(scope, "baseUrl", Context.javaToJS(baseUrl ?: "", scope))
            ScriptableObject.putProperty(scope, "content", Context.javaToJS(content?.toString() ?: "", scope))
            ScriptableObject.putProperty(scope, "source",
                if (source != null) Context.javaToJS(JsBridge.JsSource(this, source), scope)
                else Context.javaToJS("", scope))
            ScriptableObject.putProperty(scope, "cookie", Context.javaToJS(JsBridge.CookieBridge, scope))
            // Legado 的搜索态变量：key / page 等，供 <js> 形式的 URL 规则直接引用；
            // 保留名（source/cookie/java/result/content/baseUrl/$）不允许被覆盖
            for ((k, v) in extra) if (k !in setOf("source", "cookie", "java", "result", "content", "baseUrl", "$"))
                ScriptableObject.putProperty(scope, k, Context.javaToJS(v, scope))
            // JSONPath 简写：书源里常见的 $.nid / $.lastTime 等
            ScriptableObject.putProperty(scope, "$", DollarScope(this))
            ScriptableObject.putProperty(scope, "java", Context.javaToJS(JsBridge(this), scope))
            val r = ctx.evaluateString(scope, js, "rule", 1, null)
            return if (r == null || r == Context.getUndefinedValue()) "" else Context.toString(r)
        } catch (e: Exception) {
            // 同一段错误 JS 在 toc 逐章解析时会被反复触发，60 秒内只记一次，避免刷屏
            val key = js.take(60)
            val now = System.currentTimeMillis()
            val last = jsFailAt[key]
            if (last == null || now - last > 60_000L) {
                if (jsFailAt.size > 500) jsFailAt.clear()
                jsFailAt[key] = now
                engine?.log?.debug("[js] 规则执行失败：${e.message}（${js.take(80).replace('\n', ' ')}）")
            }
            return ""
        } finally {
            Context.exit()
        }
    }

    /**
     * 与 Legado AnalyzeRule 的 `java` 桥对齐：md5/base64/时间格式化/HMac/ajax。
     * 之前缺失 md5Encode，宜搜这类用签名拼 URL 的书源会直接报 "no protocol: <js>"。
     */
    /** JS 里的 `$`：把 `$.xxx` 当成对当前 content 的 JSONPath 取值 */
    private class DollarScope(private val owner: AnalyzeRuleLite) : org.mozilla.javascript.NativeObject() {
        override fun get(name: String, start: Scriptable): Any {
            val c = owner.content?.toString() ?: return NOT_FOUND
            if (c.isBlank()) return NOT_FOUND
            return runCatching { AnalyzeByJSonPath(c).getString("$." + name) }.getOrNull() ?: NOT_FOUND
        }
    }

    class JsBridge(private val rule: AnalyzeRuleLite) {

        fun getString(r: String): String = rule.getString(r)
        fun getStringList(r: String): String = rule.getStringList(r).joinToString("\n")
        fun getElement(r: String): String = rule.getString(r)
        fun baseUrl(): String = rule.baseUrl ?: ""
        fun put(key: String, value: String) { vars[key] = value }
        fun get(key: String): String = vars[key] ?: ""
        fun log(msg: Any?) { rule.engine?.log?.info("[js] ${msg ?: ""}") }
        fun toast(msg: Any?) { rule.engine?.log?.info("[js:toast] ${msg ?: ""}") }

        /** 繁体 → 简体（部分书源写 t2s，个别写 tzs） */
        fun t2s(s: String): String = runCatching { com.github.liuyueyi.quick.transfer.ChineseUtils.t2s(s) }.getOrDefault(s)

        fun tzs(s: String): String = t2s(s)

        fun s2t(s: String): String = runCatching { com.github.liuyueyi.quick.transfer.ChineseUtils.s2t(s) }.getOrDefault(s)

        fun md5Encode(s: String): String = md5Hex(s)

        fun md5Encode16(s: String): String = md5Hex(s).substring(8, 24)

        /** 书籍源对象（Legado 的 source：getKey/getName/getVariable/setVariable） */
        fun connect(url: String): JsResponse = httpPage(url, null, 12000).let { JsResponse(it.first, it.second) }

        fun connect(url: String, body: String): JsResponse = httpPage(url, body, 12000).let { JsResponse(it.first, it.second) }

        class JsSource(private val rule: AnalyzeRuleLite, private val src: BookSource?) {
            fun getKey(): String = src?.bookSourceUrl ?: ""
            fun getName(): String = src?.bookSourceName ?: ""
            fun getGroup(): String = src?.bookSourceGroup ?: ""
            fun getVariable(): String = vars["sourceVariable"] ?: ""
            fun setVariable(v: String) { vars["sourceVariable"] = v }
            override fun toString(): String = getKey()
        }

        /** 最小 ajax 响应包装：body()/string()/raw().request().url() */
        class JsResponse(private val url: String, private val text: String) {
            fun body(): String = text
            fun string(): String = text
            fun raw(): JsRaw = JsRaw(url)
            class JsRaw(private val url: String) {
                fun request(): JsReq = JsReq(url)
                class JsReq(private val url: String) { fun url(): String = url }
            }
        }

        /** cookie 最小实现：按域记录，供 JS 侧 setCookie/removeCookie 不报错 */
        object CookieBridge {
            private val jar = java.util.concurrent.ConcurrentHashMap<String, String>()
            fun setCookie(domain: String, cookie: String) { jar[domain] = cookie }
            fun removeCookie(domain: String) { jar.remove(domain) }
            fun getCookie(url: String): String = jar.entries.firstOrNull { url.contains(it.key) }?.value ?: ""
            fun getCookieKey(url: String): String = getCookie(url)
        }

        fun base64Encode(s: String): String =
            java.util.Base64.getEncoder().encodeToString(s.toByteArray(Charsets.UTF_8))

        fun base64Decode(s: String): String =
            runCatching { String(java.util.Base64.getDecoder().decode(s.trim()), Charsets.UTF_8) }.getOrDefault("")

        fun hexEncodeToString(s: String): String =
            s.toByteArray(Charsets.UTF_8).joinToString("") { "%02x".format(it) }

        fun hexDecodeToString(s: String): String = runCatching {
            val t = s.trim()
            String(t.chunked(2).map { it.toInt(16).toByte() }.toByteArray(), Charsets.UTF_8)
        }.getOrDefault("")

        @JvmOverloads
        fun timeFormat(time: Any?, pattern: String = "yyyy-MM-dd HH:mm:ss"): String =
            fmtTime(time, pattern, 0L)

        @JvmOverloads
        fun timeFormatUTC(time: Any?, pattern: String = "yyyy-MM-dd HH:mm:ss", offset: Double = 0.0): String =
            fmtTime(time, pattern, offset.toLong())

        fun HMacHex(str: String, alg: String, key: String): String = runCatching {
            val mac = javax.crypto.Mac.getInstance(if (alg.startsWith("Hmac")) alg else "Hmac$alg")
            mac.init(javax.crypto.spec.SecretKeySpec(key.toByteArray(Charsets.UTF_8), mac.algorithm))
            mac.doFinal(str.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        }.getOrDefault("")

        fun encodeURI(s: String): String = try {
            java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20")
                .replace("%2F", "/").replace("%3A", ":").replace("%3F", "?")
                .replace("%26", "&").replace("%3D", "=").replace("%25", "%")
        } catch (e: Exception) { s }

        /** 同步 GET，等价 Legado 的 java.ajax(url)：返回响应文本 */
        fun ajax(url: String): String = httpText(url, null, 12000)

        /** 同步 POST */
        fun post(url: String, body: String, contentType: String = "application/x-www-form-urlencoded"): String =
            httpText(url, body, 12000, contentType)

        private fun httpText(url: String, body: String?, timeoutMs: Int, contentType: String? = null): String =
            httpPage(url, body, timeoutMs, contentType).second

        private data class HttpOut(val url: String, val text: String, val location: String?)

        /** 返回（最终 URL 即跟随重定向后的地址, 响应文本）；HttpURLConnection 不跟 http→https 跨协议跳转，这里手动跟最多 5 跳 */
        private fun httpPage(url: String, body: String?, timeoutMs: Int, contentType: String? = null): Pair<String, String> {
            var cur = url
            var hop = 0
            while (hop < 5) {
                val out = httpOnce(cur, body, timeoutMs, contentType) ?: return cur to ""
                val loc = out.location ?: return out.url to out.text
                cur = resolveUrl(cur, loc); hop++
            }
            return cur to ""
        }

        private fun resolveUrl(base: String, loc: String): String = runCatching {
            java.net.URL(java.net.URL(base), loc.trim()).toString()
        }.getOrDefault(loc.trim())

        /** 单跳请求；3xx 时 location 非空，由调用方继续跟 */
        private fun httpOnce(url: String, body: String?, timeoutMs: Int, contentType: String?): HttpOut? {
            var conn: java.net.HttpURLConnection? = null
            var ok = false
            try {
                conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                conn.instanceFollowRedirects = true
                conn.connectTimeout = timeoutMs
                conn.readTimeout = timeoutMs
                conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36")
                conn.setRequestProperty("Accept-Encoding", "gzip, deflate")
                if (body != null) {
                    conn.requestMethod = "POST"
                    conn.doOutput = true
                    contentType?.let { conn.setRequestProperty("Content-Type", it) }
                    conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                }
                val code = conn.responseCode
                if (code in 300..399) {
                    val loc = conn.getHeaderField("Location") ?: conn.getHeaderField("location")
                    if (!loc.isNullOrBlank()) return HttpOut(conn.url?.toString() ?: url, "", loc)
                }
                val bytes = (if (code >= 400) conn.errorStream else conn.inputStream)
                    ?.readAllBytesCompat() ?: ByteArray(0)
                val enc = (conn.contentEncoding ?: "").lowercase()
                val raw = when {
                    bytes.isEmpty() -> bytes
                    enc.contains("gzip") -> java.util.zip.GZIPInputStream(java.io.ByteArrayInputStream(bytes)).readAllBytesCompat()
                    enc.contains("deflate") -> java.util.zip.InflaterInputStream(java.io.ByteArrayInputStream(bytes)).readAllBytesCompat()
                    else -> bytes
                }
                val ct = conn.contentType ?: ""
                val cs = Regex("charset=([\\w\\-]+)", RegexOption.IGNORE_CASE).find(ct)?.groupValues?.get(1) ?: "UTF-8"
                ok = true
                val finalUrl = conn.url?.toString() ?: url
                val txt = runCatching { String(raw, java.nio.charset.Charset.forName(cs)) }.getOrElse { String(raw, Charsets.UTF_8) }
                return HttpOut(finalUrl, txt, null)
            } catch (e: Exception) {
                // 空地址/无协议的 ajax 是书源自身的写法问题，不必每轮刷一条 warn
                val u2 = url.trim()
                if (u2.isNotEmpty() && (u2.startsWith("http://") || u2.startsWith("https://") || u2.startsWith("//")))
                    rule.engine?.log?.debug("[js] ajax 失败：${e.message}（$u2）")
                return null
            } finally {
                if (!ok) conn?.disconnect()
            }
        }

        private fun md5Hex(s: String): String =
            java.security.MessageDigest.getInstance("MD5")
                .digest(s.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

        private fun toLong(v: Any?): Long? {
            if (v == null) return null
            if (v is Number) return v.toLong()
            val t = v.toString().trim()
            if (t.isEmpty()) return null
            t.toLongOrNull()?.let { return it }
            if (t.contains('.') && t.matches(Regex("-?\\d+\\.\\d+"))) return t.toDouble().toLong()
            // 兼容 ISO / "yyyy-MM-dd HH:mm:ss" 文本
            for (p in listOf("yyyy-MM-dd'T'HH:mm:ss", "yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd")) {
                val d = runCatching {
                    java.text.SimpleDateFormat(p, java.util.Locale.CHINA).apply { timeZone = java.util.TimeZone.getTimeZone("Asia/Shanghai") }.parse(t)
                }.getOrNull()
                if (d != null) return d.time
            }
            return null
        }

        private fun fmtTime(time: Any?, pattern: String, offsetMs: Long): String {
            val ms = toLong(time) ?: return ""
            val tz = if (offsetMs == 0L) java.util.TimeZone.getDefault()
                     else java.util.TimeZone.getTimeZone("UTC")
            val stamp = if (offsetMs == 0L) ms else ms + offsetMs
            return java.text.SimpleDateFormat(pattern, java.util.Locale.CHINA)
                .apply { timeZone = tz }.format(java.util.Date(stamp))
        }
    }

    fun resolveUrl(u: String): String {
        val t = u.trim()
        if (t.startsWith("http://") || t.startsWith("https://")) return t
        val base = baseUrl ?: return t
        return runCatching { java.net.URI(base).resolve(t).toString() }.getOrElse {
            if (t.startsWith("/")) {
                val root = runCatching { java.net.URI(base).let { "${it.scheme}://${it.authority}" } }.getOrNull() ?: ""
                root + t
            } else base.substringBeforeLast('/') + "/" + t
        }
    }
}
