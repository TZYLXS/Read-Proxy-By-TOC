package fnparse

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** 墓碑条目：被用户显式删掉、不允许客户端再同步回来的书 */
data class TombEntry(
    var bookUrl: String = "",
    var name: String = "",
    var at: Long = 0L
)

/**
 * 大屏端内置墓碑：本机维护一份「已删书」黑名单，定时巡逻服务端书架，
 * 命中就再删一次。服务端 POST /api/m/books 的本地书分支不查墓碑，
 * 删完会被手机客户端整批推回；这一层在 Windows 端把回灌压掉。
 *
 * 数据文件：<dataDir>/tombstone.json
 *   { enabled, intervalSec, items:[{bookUrl,name,at}] }
 */
class Tombstone(private val engine: Engine, dir: File) {

    private val file = File(dir, "tombstone.json")
    private val lock = Any()
    private val items = mutableListOf<TombEntry>()

    @Volatile var enabled = true
    @Volatile var intervalSec = 60
    @Volatile var hits = 0
    @Volatile var rounds = 0
    @Volatile var lastRun = 0L
    @Volatile var lastHitAt = 0L
    @Volatile var lastHit = ""
    @Volatile var lastError = ""

    init {
        load()
    }

    private fun defaults(): MutableList<TombEntry> {
        val at = nowMs()
        return mutableListOf(
            TombEntry("local://绑定测试a", "绑定测试A", at),
            TombEntry("local://绑定测试b", "绑定测试B", at),
            TombEntry("local://bluetooth_content_share", "bluetooth_content_share", at),
            TombEntry("http://tongren.faloo.com/book/1282275.html", "寒霜之翼", at)
        )
    }

    private fun load() {
        synchronized(lock) {
            items.clear()
            if (file.exists() && file.length() > 0) {
                runCatching {
                    val o = JsonParser.parseString(file.readText(Charsets.UTF_8)).asJsonObject
                    enabled = o.get("enabled")?.asBoolean ?: true
                    intervalSec = (o.get("intervalSec")?.asInt ?: 60).coerceIn(10, 3600)
                    o.getAsJsonArray("items")?.forEach { el ->
                        val e = el.asJsonObject
                        val u = e.get("bookUrl")?.asString.orEmpty()
                        if (u.isNotBlank()) {
                            items.add(TombEntry(u, e.get("name")?.asString.orEmpty(), e.get("at")?.asLong ?: 0L))
                        }
                    }
                }
            }
            if (items.isEmpty()) items.addAll(defaults())
        }
        if (!file.exists()) save()
    }

    @Synchronized
    fun save() {
        synchronized(lock) {
            val o = JsonObject()
            o.addProperty("enabled", enabled)
            o.addProperty("intervalSec", intervalSec)
            val arr = JsonArray()
            items.forEach {
                val e = JsonObject()
                e.addProperty("bookUrl", it.bookUrl)
                e.addProperty("name", it.name)
                e.addProperty("at", it.at)
                arr.add(e)
            }
            o.add("items", arr)
            runCatching {
                file.parentFile?.mkdirs()
                file.writeText(GSON.toJson(o), Charsets.UTF_8)
            }
        }
    }

    fun list(): List<TombEntry> = synchronized(lock) { items.toList() }

    fun add(bookUrl: String, name: String): Boolean {
        val u = bookUrl.trim()
        if (u.isEmpty()) return false
        synchronized(lock) {
            items.removeAll { it.bookUrl.equals(u, ignoreCase = true) }
            items.add(TombEntry(u, name.trim(), nowMs()))
        }
        save()
        engine.log.info("墓碑新增：${name.trim()} $u（当前 ${list().size} 条）")
        return true
    }

    fun remove(bookUrl: String): Boolean {
        val u = bookUrl.trim()
        var removed = false
        synchronized(lock) {
            val n = items.size
            items.removeAll { it.bookUrl.equals(u, ignoreCase = true) }
            removed = items.size != n
        }
        if (removed) {
            save()
            engine.log.info("墓碑移除：$u（剩余 ${list().size} 条）")
        }
        return removed
    }

    private fun inTombstone(url: String): TombEntry? = synchronized(lock) {
        items.firstOrNull { it.bookUrl.equals(url, ignoreCase = true) }
    }

    private fun call(path: String, query: String, method: String): Pair<Int, String> {
        val cfg = engine.cfg
        val base = cfg.server.trimEnd('/')
        if (base.isBlank()) return 0 to "未配置服务端地址"
        if (cfg.token.isBlank()) return 0 to "未配置服务端令牌"
        val full = base + path + if (query.isEmpty()) "" else "?$query"
        val conn = URL(full).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 8000
        conn.readTimeout = 25000
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("X-Api-Token", cfg.token)
        conn.setRequestProperty("Accept", "application/json")
        conn.setRequestProperty("User-Agent", "fnparse-tombstone/$VERSION")
        return try {
            val code = conn.responseCode
            val body = (if (code >= 400) conn.errorStream else conn.inputStream)
                ?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
            code to body
        } finally {
            conn.disconnect()
        }
    }

    /** 拉服务端书架，把墓碑命中的条目删掉；返回本轮统计 */
    fun patrol(): Map<String, Any?> {
        if (!enabled) {
            return mapOf("ok" to true, "skipped" to true, "reason" to "墓碑巡逻已关闭")
        }
        rounds++
        lastRun = nowMs()
        val tok = URLEncoder.encode(engine.cfg.token, "UTF-8")
        val (code, body) = call("/api/books", "token=$tok", "GET")
        if (code != 200) {
            lastError = "拉书架失败 HTTP $code ${body.take(140)}"
            engine.log.info("墓碑巡逻失败：$lastError")
            return mapOf("ok" to false, "error" to lastError, "rounds" to rounds)
        }
        val shelf = runCatching {
            val el = JsonParser.parseString(body)
            val arr = when {
                el.isJsonObject -> el.asJsonObject.getAsJsonArray("books")
                el.isJsonArray -> el.asJsonArray
                else -> null
            }
            arr ?: JsonArray()
        }.getOrDefault(JsonArray())

        val wanted = mutableListOf<Pair<String, String>>()
        shelf.forEach { v ->
            val o = runCatching { v.asJsonObject }.getOrNull() ?: return@forEach
            val url = o.get("bookUrl")?.asString.orEmpty()
            if (url.isBlank()) return@forEach
            val hit = inTombstone(url) ?: return@forEach
            val name = o.get("name")?.asString.orEmpty().ifBlank { hit.name }
            wanted.add(url to name)
        }

        var killed = 0
        for ((url, name) in wanted) {
            val enc = URLEncoder.encode(url, "UTF-8")
            val (dc, dt) = call("/api/books", "url=$enc&token=$tok", "DELETE")
            if (dc == 200) {
                killed++
                lastHit = "$name $url"
                lastHitAt = nowMs()
                engine.log.info("墓碑拦截：从服务端书架删除「$name」$url")
            } else {
                lastError = "删除失败 $url HTTP $dc ${dt.take(120)}"
                engine.log.info("墓碑拦截失败：$lastError")
            }
        }
        hits += killed
        if (killed == 0) lastError = ""
        return mapOf(
            "ok" to true, "rounds" to rounds, "carried" to wanted.size, "killed" to killed,
            "shelf" to shelf.size(), "hits" to hits, "lastRun" to lastRun
        )
    }

    /** 后台线程：启动后 8 秒先跑一轮，此后按 intervalSec 循环 */
    fun start() {
        Thread {
            runCatching { Thread.sleep(8000) }
            while (true) {
                runCatching { patrol() }.onFailure { lastError = it.message ?: "巡逻异常"; engine.log.info("墓碑巡逻异常：$lastError") }
                runCatching { Thread.sleep(intervalSec.coerceIn(10, 3600) * 1000L) }
            }
        }.apply { isDaemon = true; name = "tombstone" }.start()
    }

    fun applyEnabled(on: Boolean) {
        enabled = on
        save()
        engine.log.info("墓碑巡逻${if (on) "开启" else "关闭"}")
    }

    fun setInterval(sec: Int) {
        intervalSec = sec.coerceIn(10, 3600)
        save()
        engine.log.info("墓碑巡逻间隔改为 ${intervalSec}s")
    }

    fun snapshot(): Map<String, Any?> = mapOf(
        "enabled" to enabled,
        "intervalSec" to intervalSec,
        "count" to list().size,
        "hits" to hits,
        "rounds" to rounds,
        "lastRun" to lastRun,
        "lastHitAt" to lastHitAt,
        "lastHit" to lastHit,
        "lastError" to lastError,
        "file" to file.absolutePath,
        "items" to list().map { mapOf("bookUrl" to it.bookUrl, "name" to it.name, "at" to it.at) }
    )
}
