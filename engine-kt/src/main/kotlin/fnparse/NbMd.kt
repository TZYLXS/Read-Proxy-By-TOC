package fnparse

import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest

/**
 * .nb（整本缓存）→ Markdown → 上传服务端
 *
 * 服务端落库路径：`POST <serviceBase>/api/m/ebook/upload?name=<书名>.md&token=<上传令牌>`
 * 上传令牌取 `GET <serviceBase>/api/secrets`（4.0.3+，需 X-Api-Token）；老版本回落 `/api/ebook/upload`。
 * 注意：服务端 UPLOAD_FORMATS 需包含 .md，否则会回 400 {code:"format"}。
 */
object NbMd {

    /** 与 tools/nb2md.py 输出一致：# 书名 + > 元信息 + 每章 ## 标题 + 段落 */
    fun toMarkdown(book: NbBook, shaPrefix: String, onProgress: ((Int, Int) -> Unit)? = null): String {
        val sb = StringBuilder()
        sb.append("# ").append(book.name.ifBlank { "未命名" }).append("\n\n")
        val meta = ArrayList<String>()
        if (book.source.isNotBlank()) meta.add("书源：" + book.source)
        if (book.bookUrl.isNotBlank()) meta.add("地址：" + book.bookUrl)
        if (book.runes > 0) meta.add("字数：" + book.runes)
        meta.add("书 ID：" + shaPrefix)
        sb.append("> ").append(meta.joinToString(" · ")).append("\n\n")
        for ((i, ch) in book.chapters.withIndex()) {
            sb.append("## ").append(ch.title.ifBlank { "未命名章节" }).append("\n\n")
            for (p in ch.paras) {
                for (block in splitBlocks(p, ch.title)) {
                    sb.append(block).append("\n\n")
                }
            }
            if (onProgress != null && (i % 20 == 0 || i == book.chapters.size - 1))
                onProgress(i + 1, book.chapters.size)
        }
        return sb.toString().trimEnd() + "\n"
    }

    /**
     * 把 .nb 里「一整串」的章节正文拆成段，并清掉混在句子中间的重复章标题。
     *
     * 实证（蛊真人 .nb）：源抓取时每翻一页都会在页首重复章标题，拼接后标题落在句子中间
     * （如 `环第一节：纵身亡魔心仍不悔顾四周`），整章也因此变成一个巨大段落。
     * 这里按连续全角空格（`　　`，源文段落分隔符）切段，并把标题整串删除。
     */
    private fun splitBlocks(raw: String, title: String): List<String> {
        var t = raw.replace("\r\n", "\n").replace('\r', '\n')
        val clean = title.trim().trimEnd('。', '！', '!', '：', ':')
        if (clean.length >= 4) t = t.replace(clean, "")
        t = t.replace(Regex("[\\u3000\\u00A0]{2,}"), "\n")
        return t.split('\n')
            .map { it.trim().trim('\u3000', '\u00A0') }
            .filter { it.isNotEmpty() && it.replace("！", "").replace("!", "").isNotEmpty() }
    }

    fun safeName(name: String, fallback: String): String {
        val cleaned = (name.ifBlank { fallback })
            .replace(Regex("[\\\\/:*?\"<>|\\r\\n\\t]"), "_")
            .trim().trim('.', ' ').take(80)
        return cleaned.ifBlank { fallback }
    }

    /**
     * 取上传令牌。4.0.3 起 `/api` 统一门禁（wan 模式必须登录或带 X-Api-Token），
     * 上传令牌不再从 `/api/config` 下发，改走已鉴权的 `GET /api/secrets`；
     * 4.0.2 及更早没有 secrets、`/api/ebook/upload` 也无需鉴权，故保留回落。
     */
    fun fetchUploadToken(base: String, apiToken: String = ""): String {
        val secrets = getJson(base, "/api/secrets", apiToken, 12000)
        if (secrets.first in 200..299) {
            val t = runCatching {
                com.google.gson.JsonParser.parseString(secrets.second).asJsonObject.get("uploadToken")?.asString
            }.getOrNull().orEmpty()
            if (t.isNotBlank()) return t
        }
        if (secrets.first == 401) throw IllegalStateException(authHint(secrets.second))
        // 回落：4.0.2 的 GET /api/ebook/upload（服务端未设令牌时会自动生成并返回）
        val legacy = getJson(base, "/api/ebook/upload", apiToken, 12000)
        if (legacy.first !in 200..299) {
            throw IllegalStateException(
                if (legacy.first == 401) authHint(legacy.second)
                else "取上传令牌失败 HTTP ${legacy.first} ${legacy.second.take(120)}"
            )
        }
        return runCatching {
            com.google.gson.JsonParser.parseString(legacy.second).asJsonObject.get("token")?.asString
        }.getOrNull().orEmpty()
    }

    /** 401 时给可执行的提示，别只甩 HTTP 码 */
    private fun authHint(body: String): String {
        val lanOnly = body.contains("局域网")
        return if (lanOnly)
            "服务端处于 lan 模式且拒绝当前来源：401 ${body.take(120)}"
        else
            "服务端已开启访问门禁（HTTP 401）：请在「服务端接入」填访问令牌（apiToken），" +
                "或在网页端登录后再取令牌；服务端原文：${body.take(120)}"
    }

    private fun getJson(base: String, path: String, apiToken: String, timeoutMs: Int): Pair<Int, String> {
        val c = URL(base.trimEnd('/') + path).openConnection() as HttpURLConnection
        c.connectTimeout = 8000
        c.readTimeout = timeoutMs
        c.requestMethod = "GET"
        if (apiToken.isNotBlank()) c.setRequestProperty("X-Api-Token", apiToken)
        c.setRequestProperty("Accept", "application/json")
        val code = c.responseCode
        val text = (if (code in 200..299) c.inputStream else c.errorStream)
            ?.readBytes()?.toString(Charsets.UTF_8) ?: ""
        c.disconnect()
        return code to text
    }

    /** 上传 md；返回 ok/status/body 片段。extra 会拼成查询参数（bookUrl/sourceUrl/tocHash/taskId/complete） */
    fun upload(
        base: String, uploadToken: String, fileName: String, md: String, apiToken: String = "",
        extra: Map<String, String> = emptyMap()
    ): Map<String, Any?> {
        val b = base.trimEnd('/')
        val sb = StringBuilder()
        sb.append("$b/api/m/ebook/upload?name=").append(URLEncoder.encode(fileName, "UTF-8").replace("+", "%20"))
        for ((k, v) in extra) {
            if (v.isBlank()) continue
            sb.append('&').append(k).append('=')
                .append(URLEncoder.encode(v, "UTF-8").replace("+", "%20"))
        }
        sb.append("&token=").append(URLEncoder.encode(uploadToken, "UTF-8"))
        val url = URL(sb.toString())
        val c = url.openConnection() as HttpURLConnection
        c.requestMethod = "POST"
        c.doOutput = true
        c.connectTimeout = 10000
        c.readTimeout = 300000
        c.setRequestProperty("Content-Type", "application/octet-stream")
        c.setRequestProperty("X-Upload-Token", uploadToken)
        if (apiToken.isNotBlank()) c.setRequestProperty("X-Api-Token", apiToken)
        val bytes = md.toByteArray(Charsets.UTF_8)
        c.setFixedLengthStreamingMode(bytes.size)
        c.outputStream.use { it.write(bytes) }
        val code = c.responseCode
        val body = (if (code in 200..299) c.inputStream else c.errorStream)?.readBytes()
            ?.toString(Charsets.UTF_8)?.take(4000) ?: ""
        c.disconnect()
        val err = if (code in 200..299) "" else when (code) {
            401 -> authHint(body)
            403 -> "上传被拒绝（HTTP 403）：${body.take(120)}"
            else -> "HTTP $code ${body.take(120)}"
        }
        return mapOf(
            "ok" to (code in 200..299), "status" to code, "error" to err,
            "body" to body, "file" to fileName, "bytes" to bytes.size
        )
    }

    /**
     * 目录快照哈希（与服务端一致）：
     * sha1( chapters.map(c => c.url || c.title).join('|') ).hex.slice(0,16)
     */
    fun tocHash(chapters: List<NbChapter>): String {
        val joined = chapters.joinToString("|") { if (it.url.isNotBlank()) it.url else it.title }
        val d = MessageDigest.getInstance("SHA-1").digest(joined.toByteArray(Charsets.UTF_8))
        return d.joinToString("") { "%02x".format(it) }.take(16)
    }
}
