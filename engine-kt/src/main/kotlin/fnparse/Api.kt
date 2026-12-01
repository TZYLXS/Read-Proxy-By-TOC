package fnparse

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress

class Api(private val engine: Engine) {

    fun start() {
        val (host, port) = engine.cfg.listener.split(":").let {
            it[0] to (it.getOrNull(1)?.toIntOrNull() ?: 8790)
        }
        val srv = HttpServer.create(InetSocketAddress(host, port), 0)
        srv.createContext("/") { ex -> handle(ex) }
        srv.executor = java.util.concurrent.Executors.newFixedThreadPool(8)
        srv.start()
        engine.log.info("本地 API：http://${engine.cfg.listener}/api/win/state")
    }

    private fun send(ex: HttpExchange, code: Int, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        ex.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
        ex.sendResponseHeaders(code, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    private fun json(ex: HttpExchange, obj: Any?, code: Int = 200) = send(ex, code, GSON.toJson(obj))

    private fun readBody(ex: HttpExchange, limit: Long = 64L shl 20): String {
        val bytes = ex.requestBody.readNBytes(limit.toInt())
        return String(bytes, Charsets.UTF_8)
    }

    private fun handle(ex: HttpExchange) {
        try {
            val path = ex.requestURI.path
            when {
                path == "/healthz" -> json(ex, mapOf("ok" to true, "service" to "fnparse-win64", "version" to VERSION))
                path == "/api/win/state" -> json(ex, state())
                path == "/api/win/stats" -> json(ex, mapOf("ok" to true, "stats" to engine.st.snapshot()))
                path == "/api/win/config" -> {
                    if (ex.requestMethod == "POST") updateConfig(ex) else
                        json(ex, mapOf("ok" to true, "config" to engine.cfg.publicMap()))
                }
                path == "/api/win/sources" -> json(ex, sources())
                path == "/api/win/sources/sync" -> {
                    runCatching { engine.src.sync(engine.cl) }
                        .onSuccess { json(ex, mapOf("ok" to true, "count" to engine.src.count(), "syncedAt" to engine.src.syncedAt, "items" to engine.src.summary(60))) }
                        .onFailure { json(ex, mapOf("ok" to false, "error" to it.message, "count" to engine.src.count())) }
                }
                path == "/api/win/sources/import" || path == "/api/win/sources/add" -> {
                    val body = readBody(ex)
                    val raw = runCatching {
                        val o = JsonParser.parseString(body).asJsonObject
                        o.get("json")?.asString ?: body
                    }.getOrDefault(body)
                    runCatching { engine.src.addCustom(raw) }
                        .onSuccess { n ->
                            engine.log.info("添加自定义书源 $n 条（累计 ${engine.src.customCount()}，覆盖服务端 ${engine.src.shadowed}）")
                            json(ex, mapOf("ok" to true, "added" to n, "count" to engine.src.count(), "customCount" to engine.src.customCount(), "shadowed" to engine.src.shadowed))
                        }
                        .onFailure { json(ex, mapOf("ok" to false, "error" to it.message), 400) }
                }
                path == "/api/win/sources/test" -> testSource(ex)
                path == "/api/win/sources/addurl" -> {
                    val o = runCatching { JsonParser.parseString(readBody(ex)).asJsonObject }.getOrNull()
                    val url = o?.get("url")?.asString ?: ""
                    runCatching { engine.src.addByUrl(url, engine.web::fetchText) }
                        .onSuccess { n ->
                            engine.log.info("添加网络源 $n 条（$url）")
                            json(ex, mapOf("ok" to true, "added" to n, "count" to engine.src.count(), "customCount" to engine.src.customCount(), "shadowed" to engine.src.shadowed))
                        }
                        .onFailure { json(ex, mapOf("ok" to false, "error" to it.message), 400) }
                }
                path == "/api/win/sources/testall" -> {
                    if (ex.requestMethod == "POST") {
                        val o = runCatching { JsonParser.parseString(readBody(ex)).asJsonObject }.getOrNull()
                        val key = o?.get("key")?.asString?.trim().takeUnless { it.isNullOrBlank() } ?: "斗破"
                        val n = o?.get("concurrency")?.let { runCatching { it.asInt }.getOrDefault(6) } ?: 6
                        if (engine.testAll.running) {
                            json(ex, mapOf("ok" to true, "running" to true, "message" to "测试已在进行中", "sourceTest" to engine.testAll.snapshot()))
                        } else {
                            engine.startTestAll(key, n)
                            json(ex, mapOf("ok" to true, "running" to true, "key" to key, "total" to engine.testAll.total))
                        }
                    } else json(ex, mapOf("ok" to true, "sourceTest" to engine.testAll.snapshot()))
                }
                path == "/api/win/sources/custom" -> {
                    if (ex.requestMethod == "POST") {
                        val o = runCatching { JsonParser.parseString(readBody(ex)).asJsonObject }.getOrNull()
                        val url = o?.get("url")?.asString ?: ""
                        runCatching { engine.src.removeCustom(url) }
                            .onSuccess { n -> json(ex, mapOf("ok" to true, "removed" to n, "count" to engine.src.count(), "customCount" to engine.src.customCount())) }
                            .onFailure { json(ex, mapOf("ok" to false, "error" to it.message), 400) }
                    } else json(ex, mapOf("ok" to true, "customCount" to engine.src.customCount(), "items" to engine.src.summary(200).filter { (it["custom"] as Boolean) }))
                }
                path == "/api/win/local/import" -> localImport(ex)
                path == "/api/win/local/clear" -> localClear(ex)
                path == "/api/win/tombstone" -> tombstoneApi(ex)
                path == "/api/win/nb" -> json(ex, mapOf(
                    "ok" to true,
                    "dir" to File(engine.cfg.cacheDir, "nb").absolutePath,
                    "items" to engine.cache.listNb()
                ))
                path == "/api/win/nb2md" -> nb2md(ex)
                path == "/api/win/tre/health" -> json(ex, TreClient.health())
                path == "/api/win/tre/status" -> {
                    val q = parseQuery(ex.requestURI.query ?: "")
                    val sha = (q["sha1"] ?: "").lowercase()
                    val st = TreClient.status(sha)
                    if (st == null) json(ex, mapOf("ok" to false, "error" to "没有这个任务"), 404)
                    else json(ex, st)
                }
                path == "/api/win/tre/parse" -> {
                    if (ex.requestMethod != "POST") {
                        json(ex, mapOf("ok" to false, "error" to "需要 POST"), 405)
                    } else {
                        val o = runCatching { JsonParser.parseString(readBody(ex)).asJsonObject }.getOrNull()
                        if (o == null) json(ex, mapOf("ok" to false, "error" to "请求 JSON 错误"), 400)
                        else json(ex, TreClient.submit(engine, o))
                    }
                }
                path == "/api/win/probe" -> {
                    runCatching { engine.cl.bus() }
                        .onSuccess { json(ex, mapOf("ok" to true, "pending" to it.get("pending"), "devices" to it.get("devices"))) }
                        .onFailure { json(ex, mapOf("ok" to false, "error" to it.message)) }
                }
                path == "/api/win/bench" -> {
                    val br = runBench(engine.cfg.benchMs, engine.log)
                    engine.bench = br
                    engine.cfg.workers = br.workers
                    saveConfig(engine.cfgPath, engine.cfg)
                    json(ex, mapOf("ok" to true, "bench" to br))
                }
                path == "/api/win/test" -> testJob(ex)
                path == "/api/win/logs" -> {
                    val q = parseQuery(ex.requestURI.query ?: "")
                    val since = q["since"]?.toLongOrNull() ?: 0
                    val n = q["n"]?.toIntOrNull() ?: q["lines"]?.toIntOrNull() ?: 120
                    json(ex, mapOf("ok" to true, "lines" to engine.log.lines(since, n)))
                }
                path == "/api/bus" -> json(ex, engine.cl.bus())
                else -> json(ex, mapOf("ok" to false, "error" to "未知路径 $path"), 404)
            }
        } catch (e: Exception) {
            runCatching { json(ex, mapOf("ok" to false, "error" to (e.message ?: e.toString())), 500) }
        } finally {
            ex.close()
        }
    }

    private fun state(): Map<String, Any?> {
        val cfg = engine.cfg
        val (used, free) = runCatching { engine.cache.usage() }.getOrDefault(0 to 0)
        return mapOf(
            "ok" to true,
            "engine" to mapOf(
                "version" to VERSION, "deviceId" to engine.deviceId, "listener" to cfg.listener,
                "cacheDir" to cfg.cacheDir, "cacheUsedMB" to used, "cacheFreeMB" to free,
                "pid" to ProcessHandle.current().pid(), "startedAt" to engine.st.start
            ),
            "config" to cfg.publicMap(),
            "stats" to engine.st.snapshot(),
            "bench" to engine.bench,
            "cache" to mapOf(
                "nb" to engine.cache.nbStats(cfg.cacheQuotaGB),
                "md" to engine.cache.mdStats(),
                "runtime" to engine.rt.toMap()
            ),
            "progress" to engine.progSnapshot(),
            "local" to mapOf(
                "dataDir" to engine.dataDir.absolutePath,
                "sources" to localInfo(File(engine.dataDir, "sources.json"), "服务端书源本机副本"),
                "customSources" to localInfo(File(engine.dataDir, "sources.custom.json"), "自建书源"),
                "replace" to localInfo(File(engine.dataDir, "replace.json"), "本地替换（净化）规则"),
                "feeds" to localInfo(File(engine.dataDir, "subscriptions.json"), "本地订阅")
            ),
            "sources" to sources(),
            "sourceTest" to engine.testAll.snapshot(),
            "tombstone" to engine.tombstone.snapshot()
        )
    }

    /** 本地文件状态（设置页「规则 / 书源 / 订阅」全部指向本地）：路径 + 条目数 */
    private fun localInfo(f: File, label: String): Map<String, Any?> {
        var count = -1
        if (f.exists() && f.isFile) {
            count = runCatching {
                val el = JsonParser.parseString(f.readText(Charsets.UTF_8))
                when {
                    el.isJsonArray -> el.asJsonArray.size()
                    el.isJsonObject -> el.asJsonObject.getAsJsonArray("items")?.size() ?: -1
                    else -> -1
                }
            }.getOrDefault(-1)
        }
        return mapOf(
            "label" to label, "path" to f.absolutePath,
            "dir" to f.parentFile?.absolutePath.orEmpty(),
            "exists" to (f.exists() && f.isFile),
            "bytes" to (if (f.exists()) f.length() else 0L),
            "count" to count
        )
    }

    /** 本地导入净化规则 / 订阅：body {kind:"replace"|"feeds", json:"<数组 JSON>"} */
    private fun localImport(ex: HttpExchange) {
        if (ex.requestMethod != "POST") return json(ex, mapOf("ok" to false, "error" to "需要 POST"), 405)
        val o = runCatching { JsonParser.parseString(readBody(ex, 32L shl 20)).asJsonObject }.getOrNull()
            ?: return json(ex, mapOf("ok" to false, "error" to "请求 JSON 错误"), 400)
        val kind = o.get("kind")?.asString.orEmpty()
        val text = o.get("json")?.asString.orEmpty()
        if (text.isBlank()) return json(ex, mapOf("ok" to false, "error" to "内容为空"), 400)
        val f = when (kind) {
            "replace" -> File(engine.dataDir, "replace.json")
            "feeds" -> File(engine.dataDir, "subscriptions.json")
            else -> return json(ex, mapOf("ok" to false, "error" to "未知类型 $kind（只支持 replace / feeds）"), 400)
        }
        val arr = runCatching { JsonParser.parseString(text).asJsonArray }.getOrElse {
            return json(ex, mapOf("ok" to false, "error" to "不是 JSON 数组：${it.message}"), 400)
        }
        if (arr.size() == 0) return json(ex, mapOf("ok" to false, "error" to "数组为空，没有可导入的条目"), 400)
        val merged = runCatching {
            val old = if (f.exists()) JsonParser.parseString(f.readText(Charsets.UTF_8)).asJsonArray else null
            val out = com.google.gson.JsonArray()
            old?.forEach { out.add(it) }
            arr.forEach { out.add(it) }
            out
        }.getOrElse { arr }
        f.writeText(merged.toString(), Charsets.UTF_8)
        engine.log.info("本地导入 $kind：新增 ${arr.size()} 条，合计 ${merged.size()} 条 → ${f.absolutePath}")
        if (kind == "replace") engine.reloadReplaceStats()
        json(ex, mapOf("ok" to true, "kind" to kind, "added" to arr.size(),
                       "count" to merged.size(), "path" to f.absolutePath))
    }

    private fun localClear(ex: HttpExchange) {
        if (ex.requestMethod != "POST") return json(ex, mapOf("ok" to false, "error" to "需要 POST"), 405)
        val o = runCatching { JsonParser.parseString(readBody(ex, 1L shl 20)).asJsonObject }.getOrNull()
            ?: return json(ex, mapOf("ok" to false, "error" to "请求 JSON 错误"), 400)
        val kind = o.get("kind")?.asString.orEmpty()
        val f = when (kind) {
            "replace" -> File(engine.dataDir, "replace.json")
            "feeds" -> File(engine.dataDir, "subscriptions.json")
            else -> return json(ex, mapOf("ok" to false, "error" to "未知类型 $kind"), 400)
        }
        val n = if (f.exists()) runCatching { JsonParser.parseString(f.readText(Charsets.UTF_8)).asJsonArray.size() }.getOrDefault(0) else 0
        if (f.exists()) f.delete()
        if (kind == "replace") engine.reloadReplaceStats()
        engine.log.info("本地清空 $kind：删除 $n 条")
        json(ex, mapOf("ok" to true, "kind" to kind, "removed" to n))
    }

    /**
     * 墓碑：GET 读状态；POST 动作
     * {action:"add"|"remove"|"patrol"|"enable"|"disable"|"interval", bookUrl, name, intervalSec}
     */
    private fun tombstoneApi(ex: HttpExchange) {
        val ts = engine.tombstone
        if (ex.requestMethod != "POST") {
            return json(ex, mapOf("ok" to true, "tombstone" to ts.snapshot()))
        }
        val o = runCatching { JsonParser.parseString(readBody(ex, 1L shl 20)).asJsonObject }.getOrNull()
            ?: return json(ex, mapOf("ok" to false, "error" to "请求 JSON 错误"), 400)
        val action = o.get("action")?.asString.orEmpty().lowercase()
        val url = o.get("bookUrl")?.asString.orEmpty()
        val name = o.get("name")?.asString.orEmpty()
        val out = when (action) {
            "add" -> mapOf("ok" to ts.add(url, name), "message" to "已加入墓碑")
            "remove" -> mapOf("ok" to ts.remove(url), "message" to "已移出墓碑")
            "patrol" -> ts.patrol()
            "enable" -> { ts.applyEnabled(true); mapOf("ok" to true, "message" to "巡逻已开启") }
            "disable" -> { ts.applyEnabled(false); mapOf("ok" to true, "message" to "巡逻已关闭") }
            "interval" -> { ts.setInterval(o.get("intervalSec")?.asInt ?: 60); mapOf("ok" to true, "message" to "间隔已更新") }
            else -> mapOf("ok" to false, "error" to "未知 action：$action")
        }
        json(ex, out + mapOf("tombstone" to ts.snapshot()))
    }

    private fun sources(): Map<String, Any?> = mapOf(
        "count" to engine.src.count(),
        "customCount" to engine.src.customCount(),
        "shadowed" to engine.src.shadowed,
        "syncedAt" to engine.src.syncedAt,
        "lastError" to engine.src.lastError,
        "items" to engine.src.summary(60)
    )

    private fun updateConfig(ex: HttpExchange) {
        val body = readBody(ex, 1L shl 20)
        val o = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
            ?: return json(ex, mapOf("ok" to false, "error" to "配置 JSON 错误"), 400)
        val cfg = engine.cfg
        o.get("server")?.asString?.let { cfg.server = it }
        o.get("token")?.asString?.takeIf { it.isNotBlank() }?.let { cfg.token = it }
        o.get("deviceName")?.asString?.takeIf { it.isNotBlank() }?.let { cfg.deviceName = it }
        o.get("workers")?.asInt?.let { cfg.workers = it }
        o.get("pollWait")?.asInt?.let { cfg.pollWait = it }
        o.get("partMaxMB")?.asInt?.let { cfg.partMaxMB = it }
        o.get("logLevel")?.asString?.let { cfg.logLevel = it; engine.log.setLogLevel(it) }
        o.getAsJsonObject("toggles")?.let { t ->
            t.get("tre")?.let { cfg.toggles.tre = it.asBoolean }
            t.get("toc")?.let { cfg.toggles.toc = it.asBoolean }
            t.get("bridge")?.let { cfg.toggles.bridge = it.asBoolean }
            t.get("autoSource")?.let { cfg.toggles.autoSource = it.asBoolean }
        }
        o.get("autoTune")?.let { cfg.autoTune = it.asBoolean }
        o.get("autoMdUpload")?.let { cfg.autoMdUpload = it.asBoolean }
        o.get("autoNb2Md")?.let { cfg.autoNb2Md = it.asBoolean }
        o.get("benchMs")?.asInt?.let { cfg.benchMs = it }
        o.get("fullFetch")?.let { cfg.fullFetch = it.asBoolean }
        o.get("fullWorkers")?.asInt?.let { cfg.fullWorkers = it.coerceIn(1, 8) }
        o.get("cacheQuotaGB")?.asInt?.let { q ->
            val old = cfg.cacheQuotaGB
            cfg.cacheQuotaGB = q.coerceIn(1, 512)
            if (old != cfg.cacheQuotaGB) {
                val n = engine.cache.enforce(cfg.cacheQuotaGB.toLong() shl 30)
                engine.log.info("缓存池上限改为 ${cfg.cacheQuotaGB} GB，立即回收：淘汰 $n 个 .nb")
            }
        }
        cfg.normalize()
        saveConfig(engine.cfgPath, cfg)
        engine.log.info("配置已更新：server=${cfg.server} supports=${cfg.supports()} workers=${cfg.workers} 缓存池=${cfg.cacheQuotaGB}GB")
        json(ex, mapOf("ok" to true, "config" to cfg.publicMap()))
    }

    /** .nb → md，默认转完即上传：body {file|sha1, upload?} */
    private fun nb2md(ex: HttpExchange) {
        if (ex.requestMethod != "POST") return json(ex, mapOf("ok" to false, "error" to "需要 POST"), 405)
        val o = runCatching { JsonParser.parseString(readBody(ex, 1L shl 20)).asJsonObject }.getOrNull()
            ?: return json(ex, mapOf("ok" to false, "error" to "请求 JSON 错误"), 400)
        val nbDir = File(engine.cache.root, "nb")
        val given = o.get("file")?.asString?.trim().orEmpty()
        val sha = o.get("sha1")?.asString?.trim()?.lowercase().orEmpty()
        val f = when {
            given.isNotBlank() -> File(given)
            sha.isNotBlank() -> File(nbDir, "$sha.nb")
            else -> return json(ex, mapOf("ok" to false, "error" to "缺少 file 或 sha1"), 400)
        }
        val upload = o.get("upload")?.let { runCatching { it.asBoolean }.getOrNull() }
        json(ex, engine.nb2mdJob(
            f, upload,
            baseOverride = o.get("serviceBase")?.asString,
            apiTokenOverride = o.get("apiToken")?.asString,
            uploadTokenOverride = o.get("uploadToken")?.asString,
            limitChapters = o.get("limit")?.let { runCatching { it.asInt }.getOrNull() },
            taskId = o.get("taskId")?.asString.orEmpty()
        ))
    }

    private fun testSource(ex: HttpExchange) {
        val o = runCatching { JsonParser.parseString(readBody(ex, 2L shl 20)).asJsonObject }.getOrNull()
            ?: return json(ex, mapOf("ok" to false, "error" to "请求 JSON 错误"), 400)
        val jsonText = o.get("json")?.asString ?: ""
        val sourceUrl = o.get("source")?.asString ?: ""
        val src = if (jsonText.isNotBlank()) {
            parseSources(jsonText).firstOrNull() ?: return json(ex, mapOf("ok" to false, "error" to "JSON 里没有有效书源"))
        } else engine.src.find(sourceUrl) ?: return json(ex, mapOf("ok" to false, "error" to "未找到书源：$sourceUrl"))

        val steps = ArrayList<Map<String, Any?>>()
        fun add(step: String, ok: Boolean, ms: Long, detail: String, sample: Any? = null) {
            steps.add(mapOf("step" to step, "ok" to ok, "ms" to ms, "detail" to detail, "sample" to sample))
        }
        o.get("searchKey")?.asString?.takeIf { it.isNotBlank() }?.let { key ->
            val t = nowMs()
            runCatching { engine.web.search(src, key) }
                .onSuccess { books -> add("search", books.isNotEmpty(), nowMs() - t, "命中 ${books.size} 本", books.firstOrNull()) }
                .onFailure { add("search", false, nowMs() - t, it.message ?: "失败") }
        }
        o.get("bookUrl")?.asString?.takeIf { it.isNotBlank() }?.let { bookUrl ->
            var t = nowMs()
            runCatching { engine.web.bookInfo(src, bookUrl) }
                .onSuccess { add("bookinfo", true, nowMs() - t, "详情解析成功", it) }
                .onFailure { add("bookinfo", false, nowMs() - t, it.message ?: "未命中", null) }
            t = nowMs()
            runCatching { engine.web.toc(src, bookUrl, o.get("tocUrl")?.asString ?: "", "") }
                .onSuccess { (chs, hit) ->
                    val ir = checkTocIntegrity(chs)
                    add("toc", ir.ok && chs.isNotEmpty(), nowMs() - t,
                        "${chs.size} 章，规则命中=$hit，完整性 ok=${ir.ok} ${ir.issues}", chs.take(3))
                }
                .onFailure { add("toc", false, nowMs() - t, it.message ?: "失败") }
        }
        o.get("chapterUrl")?.asString?.takeIf { it.isNotBlank() }?.let { cu ->
            val t = nowMs()
            runCatching { engine.web.content(src, cu, o.get("bookUrl")?.asString ?: "", o.get("name")?.asString ?: "") }
                .onSuccess {
                    val body = it.paragraphs.joinToString("\n")
                    add("content", body.length >= 200, nowMs() - t, "${body.length} 字 / ${it.paragraphs.size} 段 / 命中=${it.ruleHit}", body.take(60))
                }
                .onFailure { add("content", false, nowMs() - t, it.message ?: "失败") }
        }
        if (steps.isEmpty()) {
            val ok = !src.ruleToc?.chapterList.isNullOrBlank() && !src.ruleContent?.content.isNullOrBlank()
            add("shape", ok, 0, "URL=${src.bookSourceUrl} 名称=${src.bookSourceName} 搜索=${!src.ruleSearch?.bookList.isNullOrBlank()} 目录=${!src.ruleToc?.chapterList.isNullOrBlank()} 正文=${!src.ruleContent?.content.isNullOrBlank()} 详情=${src.ruleBookInfo != null}")
        }
        json(ex, mapOf(
            "ok" to steps.all { it["ok"] == true },
            "source" to mapOf("url" to src.bookSourceUrl, "name" to src.bookSourceName, "custom" to src.isCustom),
            "steps" to steps
        ))
    }

    private fun testJob(ex: HttpExchange) {
        val body = readBody(ex, 2L shl 20)
        val o = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
            ?: return json(ex, mapOf("ok" to false, "error" to "请求 JSON 错误"), 400)
        val type = o.get("type")?.asString ?: ""
        val payload = o.getAsJsonObject("payload")
        val t = nowMs()
        runCatching { engine.runJob(type, payload) }
            .onSuccess { (data, name) -> json(ex, mapOf("ok" to true, "data" to data, "ms" to nowMs() - t, "name" to name)) }
            .onFailure { json(ex, mapOf("ok" to false, "error" to it.message, "code" to errorCode(it), "ms" to nowMs() - t)) }
    }

    private fun parseQuery(q: String): Map<String, String> =
        q.split("&").filter { it.contains("=") }.associate { it.substringBefore("=") to it.substringAfter("=") }
}
