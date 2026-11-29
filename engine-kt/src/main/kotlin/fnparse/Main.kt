package fnparse

import java.io.File
import java.net.HttpURLConnection
import java.net.URL

fun appDir(): File {
    // 由 startScript 启动时 user.dir 即引擎目录；直接跑 jar 时退回 jar 所在目录
    val ud = File(System.getProperty("user.dir") ?: ".")
    if (ud.isDirectory) return ud
    val jar = runCatching {
        File(Engine::class.java.protectionDomain.codeSource.location.toURI())
    }.getOrNull()
    return jar?.parentFile ?: File(".")
}

fun alive(addr: String): Boolean {
    return runCatching {
        val c = URL("http://$addr/healthz").openConnection() as HttpURLConnection
        c.connectTimeout = 1500
        c.readTimeout = 1500
        val code = c.responseCode
        val body = c.inputStream.readAllBytesCompat().toString(Charsets.UTF_8)
        c.disconnect()
        code == 200 && body.contains("fnparse")
    }.getOrDefault(false)
}

fun main(args: Array<String>) {
    var dataDir = ""
    var cfgPath = ""
    var listen = ""
    var server = ""
    var token = ""
    var noBus = false
    var i = 0
    while (i < args.size) {
        when (args[i]) {
            "-data" -> dataDir = args.getOrNull(++i) ?: ""
            "-config" -> cfgPath = args.getOrNull(++i) ?: ""
            "-listen", "-listener" -> listen = args.getOrNull(++i) ?: ""
            "-server" -> server = args.getOrNull(++i) ?: ""
            "-token" -> token = args.getOrNull(++i) ?: ""
            "-no-bus" -> noBus = true
            "-version" -> { println("fnparse-win64 $VERSION"); return }
        }
        i++
    }
    val base = appDir()
    val dd = if (dataDir.isNotBlank()) File(dataDir) else File(base, "data")
    dd.mkdirs()
    val cp = if (cfgPath.isNotBlank()) File(cfgPath) else File(base, "config/config.json")
    val cfg = loadConfig(cp)
    if (listen.isNotBlank()) cfg.listener = listen
    if (server.isNotBlank()) cfg.server = server
    if (token.isNotBlank()) cfg.token = token
    if (noBus) cfg.token = ""
    if (cfg.cacheDir.isBlank()) {
        // 缓存放到程序根目录（安装目录/绿色包根），不再塞在 engine\data 下
        val dataParent = dd.parentFile
        val root = if (dd.name.equals("data", true) && dataParent?.name.equals("engine", true))
            dataParent?.parentFile ?: dd else dd
        cfg.cacheDir = File(root, "cache").absolutePath
    }
    cfg.normalize()

    if (alive(cfg.listener)) {
        println("已有引擎实例在 ${cfg.listener} 运行，本次不重复启动")
        return
    }
    val engine = Engine(cp, cfg, dd)
    Api(engine).start()
    engine.start()
    Runtime.getRuntime().addShutdownHook(Thread { engine.stop() })
    while (true) Thread.sleep(60_000)
}
