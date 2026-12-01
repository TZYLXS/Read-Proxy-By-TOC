package fnparse

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * 无界面命令行代理端（树莓派 / Linux 头less 部署用）。
 * 与 MainKt（Windows 服务入口）完全独立，互不影响。
 *
 *   fnparse-cli serve                     常驻代理服务（默认）
 *   fnparse-cli nb2md <文件.nb|sha1>      本地转 md，--upload 才上传
 *   fnparse-cli fetch <bookUrl> --source  整本抓取，等到底
 *   fnparse-cli status                     查看运行状态
 *   fnparse-cli doctor                     环境自检
 *   fnparse-cli version                    版本
 */
val CLI_VERSION = "1.0.0"

object FnCli {
    private val gson: Gson = GsonBuilder().disableHtmlEscaping().serializeNulls().create()

    private class Opts(val pos: List<String>, val map: Map<String, String>, val flags: Set<String>) {
        fun str(k: String, def: String = ""): String = map[k] ?: def
        fun int(k: String, def: Int = 0): Int = map[k]?.toIntOrNull() ?: def
        fun has(k: String): Boolean = flags.contains(k)
    }

    private fun parseOpts(args: List<String>): Opts {
        val p = ArrayList<String>()
        val m = HashMap<String, String>()
        val f = HashSet<String>()
        var i = 0
        while (i < args.size) {
            val a = args[i]
            if (a.startsWith("--")) {
                val body = a.substring(2)
                val eq = body.indexOf('=')
                if (eq > 0) {
                    m[body.substring(0, eq)] = body.substring(eq + 1)
                } else if (i + 1 < args.size && !args[i + 1].startsWith("-")) {
                    m[body] = args[i + 1]; i++
                } else {
                    f.add(body)
                }
            } else {
                p.add(a)
            }
            i++
        }
        return Opts(p, m, f)
    }

    private fun usage() {
        println("fnparse-cli $CLI_VERSION（引擎 $VERSION）")
        println("")
        println("用法：fnparse-cli <命令> [参数] [全局选项]")
        println("")
        println("命令：")
        println("  serve                         启动常驻代理服务（不带命令时的默认行为）")
        println("  nb2md <文件.nb|缓存sha1>       本地 .nb 转 md；--upload 同时上传；--limit N 只转前 N 章")
        println("  fetch <bookUrl> --source <书源地址> [--name 书名] [--wait 秒]")
        println("                                整本抓取到 .nb，默认等到底；--wait 0 立即返回")
        println("  status                        查看运行状态（需要 serve 正在跑）")
        println("  doctor                        环境自检：JVM、内存、目录、服务端连通性")
        println("  sources [--sync]              查看书源数量；--sync 从服务端拉取")
        println("  version                       打印版本")
        println("")
        println("全局选项：")
        println("  -data <目录>      数据目录（默认程序目录下的 data）")
        println("  -config <文件>    配置文件（默认 config/config.json）")
        println("  -listen <地址>    监听地址，例 0.0.0.0:8790")
        println("  -server <地址>    上游服务端，例 http://192.168.1.10:1122")
        println("  -token <令牌>     访问令牌")
        println("  -no-bus           本次运行不启用软总线（令牌只在内存清空，不会写回配置文件）")
        println("")
        println("环境变量：FNPARSE_XMX（默认 384m），FNPARSE_DATA（数据目录）")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        var dataDir = System.getenv("FNPARSE_DATA") ?: ""
        var cfgPath = ""
        var listen = ""
        var server = ""
        var token = ""
        var noBus = false
        val rest = ArrayList<String>()
        var i = 0
        while (i < args.size) {
            when (args[i]) {
                "-data", "--data" -> dataDir = args.getOrNull(++i) ?: ""
                "-config", "--config" -> cfgPath = args.getOrNull(++i) ?: ""
                "-listen", "-listener", "--listen" -> listen = args.getOrNull(++i) ?: ""
                "-server", "--server" -> server = args.getOrNull(++i) ?: ""
                "-token", "--token" -> token = args.getOrNull(++i) ?: ""
                "-no-bus" -> noBus = true
                "-h", "--help", "-help" -> { usage(); return }
                "-version", "--version" -> { println(banner()); return }
                else -> rest.add(args[i])
            }
            i++
        }

        val cmd = rest.firstOrNull() ?: "serve"
        val opts = parseOpts(rest.drop(1))

        val base = appDir()
        val dd = if (dataDir.isNotBlank()) File(dataDir) else File(base, "data")
        // 显式给 -data 时配置跟着数据目录走，避免误读上一层程序的 config
        val cp = when {
            cfgPath.isNotBlank() -> File(cfgPath)
            dataDir.isNotBlank() -> File(dd, "config.json")
            else -> File(base, "config/config.json")
        }

        val shortCmd = cmd.lowercase()
        if (shortCmd == "version") { println(banner()); return }
        if (shortCmd == "doctor") { doctor(dd, cp, listen, server, token, noBus); return }

        val cfg = prepare(dd, cp, listen, server, token, noBus)
        when (shortCmd) {
            "serve", "start", "run" -> serve(dd, cp, cfg)
            "nb2md" -> nb2md(dd, cp, cfg, opts)
            "fetch" -> fetch(dd, cp, cfg, opts)
            "status" -> status(cfg)
            "sources" -> sources(dd, cp, cfg, opts)
            else -> {
                println("未知命令：$cmd")
                println("")
                usage()
                kotlin.system.exitProcess(2)
            }
        }
    }

    private fun banner(): String = "fnparse-cli $CLI_VERSION（引擎 $VERSION · " +
        "${System.getProperty("java.version")} · ${System.getProperty("os.arch")}）"

    private fun prepare(dd: File, cp: File, listen: String, server: String, token: String, noBus: Boolean): Config {
        dd.mkdirs()
        cp.parentFile?.mkdirs()
        val cfg = loadConfig(cp)
        if (listen.isNotBlank()) cfg.listener = listen
        if (server.isNotBlank()) cfg.server = server
        if (token.isNotBlank()) cfg.token = token
        if (noBus) {
            // -no-bus 只对本次运行生效：清空内存里的令牌，同时关掉自动调参，
            // 否则 Engine.start() 会因 workers 变化把空令牌回写进 config.json
            cfg.token = ""
            cfg.autoTune = false
        }
        if (cfg.cacheDir.isBlank()) {
            val dataParent = dd.parentFile
            val root = if (dd.name.equals("data", true) && dataParent?.name.equals("engine", true))
                dataParent?.parentFile ?: dd else dd
            cfg.cacheDir = File(root, "cache").absolutePath
        }
        cfg.normalize()
        return cfg
    }

    private fun serve(dd: File, cp: File, cfg: Config) {
        if (alive(cfg.listener)) {
            println("已有实例在 ${cfg.listener} 运行，本次不重复启动")
            return
        }
        val engine = Engine(cp, cfg, dd)
        Api(engine).start()
        engine.start()
        Runtime.getRuntime().addShutdownHook(Thread { engine.stop() })
        println("[OK] 代理端已启动")
        println("     版本   引擎 $VERSION / cli $CLI_VERSION")
        println("     监听   ${cfg.listener}")
        println("     服务端 ${cfg.server.ifBlank { "(未配置)" }}")
        println("     设备   ${engine.deviceId}")
        println("     数据   ${dd.absolutePath}")
        println("     缓存   ${cfg.cacheDir}（配额 ${cfg.cacheQuotaGB} GB）")
        println("     线程   ${cfg.workers}（整本并发 ${cfg.fullWorkers}）")
        println("     JVM    ${System.getProperty("java.version")} ${System.getProperty("os.arch")} " +
            "maxMemory=${Runtime.getRuntime().maxMemory() / 1048576}MB")
        println("     开关   自动转md=${cfg.autoNb2Md} 自动上传=${cfg.autoMdUpload} 整本抓取=${cfg.fullFetch}")
        println("")
        println("Ctrl-C 停止。")
        while (true) Thread.sleep(60_000)
    }

    private fun nb2md(dd: File, cp: File, cfg: Config, opts: Opts) {
        val target = opts.pos.firstOrNull()
        if (target.isNullOrBlank()) {
            println("用法：fnparse-cli nb2md <文件.nb|缓存sha1> [--upload] [--limit N] [--task-id X]")
            kotlin.system.exitProcess(2)
        }
        val engine = Engine(cp, cfg, dd)
        val f = resolveNb(engine, target)
        if (f == null || !f.isFile) {
            println("[FAIL] 找不到 .nb：$target")
            println("       缓存目录：${cfg.cacheDir}/nb")
            kotlin.system.exitProcess(1)
        }
        val upload = opts.has("upload")
        val limit = opts.int("limit", 0).takeIf { it > 0 }
        val taskId = opts.str("task-id", "")
        println("[..] 转换 ${f.name}（${f.length() / 1048576.0} MB）upload=$upload limit=${limit ?: "全部"}")
        val t0 = System.currentTimeMillis()
        val r = engine.nb2mdJob(f, upload, null, null, null, limit, taskId)
        val ms = System.currentTimeMillis() - t0
        if (r["ok"] == false) {
            println("[FAIL] ${r["error"]}")
            kotlin.system.exitProcess(1)
        }
        println("[OK] 用时 ${ms} ms")
        println("     md      ${r["mdPath"] ?: "-"}")
        println("     大小    ${r["mdBytes"] ?: r["size"] ?: r["mdKB"]?.let { "$it KB" } ?: "-"}")
        println("     章节    ${r["chapters"] ?: "-"}  字数 ${r["chars"] ?: "-"}")
        println("     tocHash ${r["tocHash"] ?: "-"}")
        if (r.containsKey("uploaded")) println("     上传    ${if (r["uploaded"] == true) "成功" else "失败/未传"}")
        if (r["bind"] != null) println("     绑定    ${gson.toJson(r["bind"])}")
        if (r["error"] != null) println("     错误    ${r["error"]}")
        println("")
        println("原始返回：${gson.toJson(r)}")
    }

    private fun resolveNb(engine: Engine, target: String): File? {
        val direct = File(target)
        if (direct.isFile) return direct
        // 允许传 sha1 前缀或纯哈希
        val clean = target.lowercase().replace(".nb", "").trim()
        val nbDir = File(engine.cfg.cacheDir, "nb")
        if (!nbDir.isDirectory) return null
        return nbDir.listFiles()?.firstOrNull { it.name.startsWith(clean) }
    }

    private fun fetch(dd: File, cp: File, cfg: Config, opts: Opts) {
        val bookUrl = opts.pos.firstOrNull()
        val sourceUrl = opts.str("source")
        if (bookUrl.isNullOrBlank() || sourceUrl.isBlank()) {
            println("用法：fnparse-cli fetch <bookUrl> --source <书源地址> [--name 书名] [--wait 秒]")
            kotlin.system.exitProcess(2)
        }
        val name = opts.str("name")
        val waitSec = if (opts.map.containsKey("wait")) opts.int("wait", 0) else -1
        val engine = Engine(cp, cfg, dd)
        engine.start()
        try {
            val payload = JsonObject().apply {
                addProperty("bookUrl", bookUrl)
                addProperty("source", sourceUrl)
                if (name.isNotBlank()) addProperty("name", name)
            }
            println("[..] 解析目录 $bookUrl")
            val (res, tag) = engine.runJob("toc", payload)
            val m = res as? Map<*, *> ?: emptyMap<Any, Any>()
            val total = (m["total"] as? Number)?.toInt() ?: 0
            println("[OK] 《$tag》目录 $total 章（规则命中 ${m["ruleHit"]}）")
            if (waitSec == 0) {
                println("[..] 已提交后台整本抓取，进程退出会中断，建议改用 serve 模式")
                return
            }
            val deadline = if (waitSec > 0) System.currentTimeMillis() + waitSec * 1000L else Long.MAX_VALUE
            var lastPct = -1
            var lastNote = ""
            while (System.currentTimeMillis() < deadline) {
                val p = engine.progSnapshot().firstOrNull {
                    it["kind"] == "nb" && (it["key"] == bookUrl || it["name"] == tag)
                }
                if (p != null) {
                    val pct = (p["percent"] as? Number)?.toInt() ?: 0
                    val note = p["note"]?.toString() ?: ""
                    val status = p["status"]?.toString() ?: ""
                    if (pct != lastPct || note != lastNote) {
                        println("     ${p["done"]}/${p["total"]}  $pct%  $note")
                        lastPct = pct; lastNote = note
                    }
                    if (status == "done" || status == "fail" || status == "skip") {
                        println("[${if (status == "done") "OK" else "WARN"}] 整本结果：$status ${p["note"] ?: ""}")
                        val nb = engine.cache.loadNB(bookUrl)
                        if (nb != null) {
                            val path = engine.cache.nbPath(bookUrl)
                            println("     .nb     ${path.absolutePath}")
                            println("     章节    ${nb.chapters.size}  字数 ${nb.runes}  ${path.length() / 1048576.0} MB")
                        }
                        return
                    }
                } else {
                    if (lastNote.isEmpty()) println("     等待任务进入抓取队列…")
                    lastNote = "wait"
                }
                Thread.sleep(5000)
            }
            println("[WARN] 等待超时，抓取仍在后台继续（断点已落盘，可续抓）")
        } finally {
            engine.stop()
        }
    }

    private fun status(cfg: Config) {
        val addr = httpAddr(cfg.listener)
        val body = runCatching { httpGet("http://$addr/api/win/state", cfg.token) }.getOrNull()
        if (body == null) {
            println("[FAIL] 连不上 $addr/api/win/state（代理端没在跑？先执行 fnparse-cli serve）")
            kotlin.system.exitProcess(1)
        }
        val o = runCatching { com.google.gson.JsonParser.parseString(body).asJsonObject }.getOrNull()
        if (o == null) {
            println("[FAIL] 返回不是 JSON：${body.take(200)}")
            kotlin.system.exitProcess(1)
        }
        println("[OK] 服务地址 http://$addr")
        val eng = o.getAsJsonObject("engine")
        if (eng != null) {
            println("     版本     ${eng.get("version")?.asString ?: "-"}")
            println("     设备     ${eng.get("deviceId")?.asString ?: "-"}  pid ${eng.get("pid")?.asInt ?: "-"}")
            println("     磁盘     cache=${eng.get("cacheUsedMB") ?: "-"} MB  可用 ${eng.get("cacheFreeMB") ?: "-"} MB")
        }
        val c = o.getAsJsonObject("config")
        if (c != null) {
            println("     服务端   ${c.get("server")?.asString ?: "-"}")
            println("     令牌     ${if (c.get("tokenSet")?.asBoolean == true) "已配置" else "未配置"}")
            println("     缓存配额 ${c.get("cacheQuotaGB")?.asInt ?: "-"} GB")
            println("     自动转md ${c.get("autoNb2Md")?.asBoolean ?: "-"}  自动上传 ${c.get("autoMdUpload")?.asBoolean ?: "-"}")
        }
        val src = o.getAsJsonObject("sources")
        if (src != null) println("     书源     ${src.get("count") ?: "-"} 条（自建 ${src.get("customCount") ?: 0}）")
        val cacheObj = o.getAsJsonObject("cache")
        if (cacheObj != null) {
            val nb = cacheObj.getAsJsonObject("nb")
            val md = cacheObj.getAsJsonObject("md")
            val nbMB = (nb?.get("bytes")?.asLong ?: 0L) / 1048576.0
            val mdMB = (md?.get("bytes")?.asLong ?: 0L) / 1048576.0
            println("     缓存     nb=${nb?.get("count")?.asInt ?: 0} 本 / %.1f MB，md=${md?.get("count")?.asInt ?: 0} 个 / %.1f MB"
                .format(nbMB, mdMB))
        }
        val prog = o.getAsJsonArray("progress")
        if (prog != null && prog.size() > 0) {
            println("     进行中   ${prog.size()} 项：")
            for (e in prog) {
                val j = e.asJsonObject
                println("       [${j.get("kind")?.asString}] ${j.get("name")?.asString} " +
                    "${j.get("done")?.asInt}/${j.get("total")?.asInt} ${j.get("percent")?.asInt}% ${j.get("note")?.asString ?: ""}")
            }
        }
    }

    private fun sources(dd: File, cp: File, cfg: Config, opts: Opts) {
        val engine = Engine(cp, cfg, dd)
        if (opts.has("sync")) {
            if (cfg.server.isBlank() || cfg.token.isBlank()) {
                println("[FAIL] 未配置服务端或令牌，无法同步")
                kotlin.system.exitProcess(1)
            }
            engine.start()
            println("[..] 同步书源 ← ${cfg.server}/api/m/sources.json")
            engine.syncSources()
            println("[OK] 本地书源 ${engine.src.count()} 条（自定义 ${engine.src.customCount()} 条）")
            engine.stop()
        } else {
            val n = runCatching { engine.src.count() }.getOrDefault(-1)
            println("[OK] 本地书源 $n 条（数据目录 ${dd.absolutePath}）")
        }
    }

    private fun doctor(dd: File, cp: File, listen: String, server: String, token: String, noBus: Boolean) {
        println(banner())
        println("")
        val ok = ArrayList<String>()
        val warn = ArrayList<String>()

        println("JVM")
        println("  java.version        ${System.getProperty("java.version")} (${System.getProperty("java.vendor")})")
        println("  os                  ${System.getProperty("os.name")} ${System.getProperty("os.version")} ${System.getProperty("os.arch")}")
        println("  处理器              ${Runtime.getRuntime().availableProcessors()} 核")
        println("  堆上限              ${Runtime.getRuntime().maxMemory() / 1048576} MB")
        if (System.getProperty("os.arch")?.contains("arm") == true || System.getProperty("os.arch") == "arm") {
            ok.add("ARM 架构，适配树莓派")
        }

        println("")
        println("目录")
        dd.mkdirs()
        val ddWritable = runCatching {
            val t = File(dd, ".write-test")
            t.writeText("ok"); t.delete()
            true
        }.getOrDefault(false)
        println("  数据目录            ${dd.absolutePath}  ${if (ddWritable) "可写" else "不可写"}")
        if (ddWritable) ok.add("数据目录可写") else warn.add("数据目录不可写：${dd.absolutePath}")

        cp.parentFile?.mkdirs()
        println("  配置文件            ${cp.absolutePath}  ${if (cp.exists()) "已存在" else "不存在（首次启动会创建）"}")
        val freeGB = runCatching { dd.usableSpace / 1073741824.0 }.getOrDefault(0.0)
        println("  可用空间            %.2f GB".format(freeGB))
        if (freeGB < 1.0) warn.add("磁盘空间不足 1 GB，整本缓存会撑爆：$freeGB GB")
        val cfg = runCatching { prepare(dd, cp, listen, server, token, noBus) }.getOrNull()
        if (cfg != null) {
            println("")
            println("配置")
            println("  服务端              ${cfg.server.ifBlank { "(未配置)" }}")
            println("  令牌                ${if (cfg.token.isNotBlank()) "已配置(${cfg.token.length} 字符)" else "未配置"}")
            println("  监听                ${cfg.listener}")
            println("  缓存目录            ${cfg.cacheDir.ifBlank { "(未设置)" }}")
            println("  配额/线程           ${cfg.cacheQuotaGB} GB / ${cfg.workers}")
            if (cfg.server.isNotBlank()) {
                val h = runCatching { httpGet("${cfg.server.trimEnd('/')}/api/health", cfg.token) }.getOrNull()
                if (h != null) {
                    ok.add("服务端连通")
                    println("  服务端连通          是（${h.take(120).replace("\n", " ")}）")
                } else {
                    warn.add("服务端连不上：${cfg.server}/api/health")
                    println("  服务端连通          否")
                }
            } else {
                warn.add("未配置服务端，只能本地转换")
            }
        }

        println("")
        if (ok.isNotEmpty()) println("通过：${ok.joinToString("；")}")
        if (warn.isNotEmpty()) {
            println("注意：${warn.joinToString("；")}")
            kotlin.system.exitProcess(1)
        } else {
            println("自检全部通过")
        }
    }

    private fun httpAddr(listener: String): String {
        val l = listener.ifBlank { "127.0.0.1:8790" }
        return if (l.startsWith("0.0.0.0")) "127.0.0.1" + l.removePrefix("0.0.0.0") else l
    }

    private fun httpGet(url: String, token: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 3000
        c.readTimeout = 30000
        if (token.isNotBlank()) {
            c.setRequestProperty("X-Api-Token", token)
            c.setRequestProperty("Authorization", "Bearer $token")
        }
        try {
            if (c.responseCode !in 200..299) throw IllegalStateException("HTTP ${c.responseCode}")
            return c.inputStream.readBytes().toString(Charsets.UTF_8)
        } finally {
            c.disconnect()
        }
    }
}
