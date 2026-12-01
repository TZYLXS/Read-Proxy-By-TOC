package fnparse

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * TRE 解析客户端（跑在 FnParse 引擎里）
 *
 * 服务端 → 本引擎：POST /api/win/tre/parse {sha1, name, format, size, fileUrl, serviceBase, token}
 * 本引擎 → 服务端：POST <serviceBase>/api/m/ebook/part?sha1=&seq=&total=
 *
 * 解析器在 [TreEbook]，这里只管下载、调度、回传与状态。
 */
object TreClient {

    private val states = ConcurrentHashMap<String, MutableMap<String, Any?>>()
    private val pool = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "tre-parse").apply { isDaemon = true }
    }

    fun health(): Map<String, Any?> = mapOf(
        "ok" to true,
        "service" to "fnparse-tre",
        "version" to VERSION,
        "formats" to listOf("epub", "mobi", "azw", "azw3", "prc", "pdf", "txt", "md"),
        "output" to "md"
    )

    fun status(sha1: String): Map<String, Any?>? {
        val st = states[sha1.lowercase()] ?: return null
        synchronized(st) { return HashMap(st) }
    }

    /** 接单：只校验与入队，解析在后台线程做 */
    fun submit(engine: Engine, body: JsonObject): Map<String, Any?> {
        val sha1 = body.get("sha1")?.asString?.lowercase().orEmpty()
        if (!Regex("^[0-9a-f]{40}$").matches(sha1)) {
            return mapOf("ok" to false, "error" to "sha1 不合法", "code" to "sha1")
        }
        val format = body.get("format")?.asString.orEmpty().lowercase()
        if (format.isBlank()) return mapOf("ok" to false, "error" to "缺少 format", "code" to "format")
        val running = states[sha1]?.let { synchronized(it) { it["state"] } }
        if (running == "running" || running == "queued") {
            return mapOf("ok" to true, "accepted" to false, "reason" to "running", "sha1" to sha1)
        }
        if (running == "done") {
            return mapOf("ok" to true, "accepted" to false, "reason" to "parsed", "sha1" to sha1)
        }
        putState(sha1, "state" to "queued", "format" to format, "name" to (body.get("name")?.asString ?: ""), "error" to "")
        pool.execute {
            try {
                run(engine, body)
            } catch (e: Exception) {
                engine.log.warn("TRE 解析失败 ${sha1.take(8)}：${e.message}")
            }
        }
        return mapOf("ok" to true, "accepted" to true, "sha1" to sha1, "async" to true)
    }

    private fun putState(sha1: String, vararg kv: Pair<String, Any?>) {
        val st = states.getOrPut(sha1) { mutableMapOf() }
        synchronized(st) {
            kv.forEach { (k, v) -> st[k] = v }
            st["at"] = nowMs()
        }
    }

    private fun run(engine: Engine, body: JsonObject) {
        val sha1 = body.get("sha1").asString.lowercase()
        val format = body.get("format").asString.lowercase()
        val name = body.get("name")?.asString?.takeIf { it.isNotBlank() } ?: sha1.take(8)
        val serviceBase = (body.get("serviceBase")?.asString?.takeIf { it.isNotBlank() } ?: engine.cfg.server).trimEnd('/')
        val token = body.get("token")?.asString.orEmpty()
        if (serviceBase.isBlank()) throw TreException("service", "缺少 serviceBase，无法回传")

        val dest = File(engine.cfg.cacheDir, "tre-${sha1}${TreEbook.extFor(format)}")
        dest.parentFile?.mkdirs()
        try {
            putState(sha1, "state" to "running", "error" to "")
            download(serviceBase, body.get("fileUrl")?.asString ?: "/api/m/ebook/file/$sha1", token, dest)

            val parsed = TreEbook.parse(dest, format, name)
            if (parsed.chapters.isEmpty()) throw TreException("corrupt", "解析不出章节")

            val mdBytes = parsed.chapters.sumOf { TreEbook.chapterToMd(it).toByteArray(Charsets.UTF_8).size }
            val parts: Int
            if (mdBytes <= 4 * 1024 * 1024) {
                val whole = TreEbook.buildWholeMd(parsed, sha1, format, name)
                postPart(serviceBase, token, sha1, 0, 1, whole)
                parts = 1
            } else {
                val list = TreEbook.buildParts(parsed, sha1, format, name, 3 * 1024 * 1024)
                parts = list.size
                val received = fetchReceived(serviceBase, token, sha1)
                list.forEachIndexed { seq, json ->
                    // part0 始终重传（toc/首片 md 必须与本次解析一致），其余片断点续传
                    if (seq in received && seq > 0) return@forEachIndexed
                    postPart(serviceBase, token, sha1, seq, parts, json)
                }
            }
            putState(
                sha1, "state" to "done", "chapters" to parsed.chapters.size,
                "parts" to parts, "chars" to parsed.chars, "mdBytes" to mdBytes
            )
            engine.log.info("TRE 解析完成 ${name}（$format）章=${parsed.chapters.size} 片=$parts ${mdBytes}B")
        } catch (e: TreException) {
            putState(sha1, "state" to "failed", "error" to e.code, "message" to (e.message ?: ""))
            engine.log.warn("TRE 解析失败 ${name}（$format）：${e.code} ${e.message}")
            throw e
        } catch (e: Exception) {
            putState(sha1, "state" to "failed", "error" to "error", "message" to (e.message ?: ""))
            throw e
        } finally {
            runCatching { dest.delete() }
        }
    }

    private fun download(base: String, fileUrl: String, token: String, dest: File) {
        val url = if (fileUrl.startsWith("http")) fileUrl else base + fileUrl
        val offset = if (dest.exists()) dest.length() else 0
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15000
        c.readTimeout = 600000
        c.setRequestProperty("X-Api-Token", token)
        if (offset > 0) c.setRequestProperty("Range", "bytes=$offset-")
        val code = c.responseCode
        if (code !in 200..299 && code != 206) throw TreException("download", "下载失败 HTTP $code")
        val append = code == 206 && offset > 0
        c.inputStream.use { input ->
            java.io.FileOutputStream(dest, append).use { out ->
                input.copyTo(out, 256 * 1024)
            }
        }
        c.disconnect()
    }

    private fun fetchReceived(base: String, token: String, sha1: String): Set<Int> {
        return runCatching {
            val c = URL("$base/api/m/ebook/parts?sha1=$sha1").openConnection() as HttpURLConnection
            c.connectTimeout = 8000
            c.readTimeout = 15000
            c.setRequestProperty("X-Api-Token", token)
            if (c.responseCode != 200) return@runCatching emptySet<Int>()
            val text = c.inputStream.readBytes().toString(Charsets.UTF_8)
            c.disconnect()
            val o = JsonParser.parseString(text).asJsonObject
            val arr = o.getAsJsonArray("parts") ?: return@runCatching emptySet<Int>()
            arr.map { it.asInt }.toSet()
        }.getOrDefault(emptySet())
    }

    private fun postPart(base: String, token: String, sha1: String, seq: Int, total: Int, json: String) {
        val url = URL("$base/api/m/ebook/part?sha1=$sha1&seq=$seq&total=$total")
        val c = url.openConnection() as HttpURLConnection
        c.requestMethod = "POST"
        c.doOutput = true
        c.connectTimeout = 10000
        c.readTimeout = 120000
        c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
        c.setRequestProperty("X-Api-Token", token)
        val bytes = json.toByteArray(Charsets.UTF_8)
        c.setFixedLengthStreamingMode(bytes.size)
        c.outputStream.use { it.write(bytes) }
        val code = c.responseCode
        val text = runCatching {
            (if (code in 200..299) c.inputStream else c.errorStream)?.readBytes()?.toString(Charsets.UTF_8) ?: ""
        }.getOrDefault("")
        c.disconnect()
        if (code !in 200..299) throw TreException("part", "回传 part$seq 失败 HTTP $code ${text.take(160)}")
    }
}
