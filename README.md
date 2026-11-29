# Read-Proxy By TOC

**FnParse Win64：一个跑在本机的「阅读解析代理」+ Qt 6 数据大屏。**

阅读客户端把搜索、目录（TOC）、正文解析任务经服务端中转回传过来，由本机引擎用 Legado 同款书源规则链执行，再把结果回传。适合把抓取与解析压在本机/局域网，客户端只做展示。

## 组成

| 目录 | 内容 |
| --- | --- |
| `engine-kt/` | Kotlin/JVM17 解析引擎（规则链、抓取、缓存、远程任务轮询、本地 HTTP API） |
| `ui/` | Qt 6 Widgets 数据大屏（任务、日志、缓存占用、服务端接入） |
| `installer/` | Inno Setup 6 安装脚本与简体中文语言包 |
| `packaging/` | 随包启动脚本 `fnparse-engine-kt.bat` |
| `config/` | `config.example.json`（地址与令牌留空） |
| `docs/` | 大屏截图 |

## 能力

- **规则链**：CSS、XPath、JSONPath、正则替换 `##`、JavaScript（Rhino），支持 Legado 方言 `<js>…</js>`、`@js:`、`{{ … }}` 内嵌求值、`@@规则` 插入、`@css:` / `@XPath:` / `@Json:` 段。
- **JS 桥**：`java.md5Encode/md5Encode16/base64Encode/hexEncodeToString/timeFormat/timeFormatUTC/HMacHex/ajax/post/encodeURI/t2s/tzs/s2t/get/put/log/toast/getString/getStringList`，`source.getKey()/getName()/getVariable()`、`java.connect()`、`cookie.setCookie/removeCookie`。
- **抓取层**：gzip/deflate、keep-alive 复用、前 64KB 编码探测（ICU）、跨协议与跨主机 301 手动跟随（最多 5 跳）、URL 规范化。
- **整本缓存**：`<sha1>.nb`（gzip JSON），抓取中分批写 `.nb.part` + 元数据，崩溃后自动续抓；并发上限、总量配额可配。
- **远程任务**：轮询 `pending`、回传 `result`，书源从服务端 `sources.json` 同步；服务端地址与令牌由用户自行填写。
- **性能**：启动单核/多核基准自适应线程数；TOC 解析有快路径与耗时日志。

## 目录结构

```
engine-kt/
  src/main/kotlin/fnparse/        Core / Rule / Web / Store / Engine / Api / Main
  src/main/kotlin/io/legado/…     规则分析器（JSoup / XPath / JSONPath / Regex）
  src/icu4j/java/…                编码检测（CharsetDetector）
ui/                               Qt 6 源码（main / mainwindow / widgets / client）
installer/                        FnParseSetup.iss、ChineseSimplified.isl、install-info.txt
packaging/                        fnparse-engine-kt.bat
config/config.example.json        配置样例（server / token 为空）
```

## 构建

完整步骤见 [BUILD.md](BUILD.md)，最短路径：

```powershell
# 引擎（需要 JDK 17）
cd engine-kt
.\gradlew.bat installDist --console=plain --no-daemon

# 大屏（需要 Qt 6.8 + MinGW）
mkdir build
cd build
qmake ..\ui\FnParseDash.pro -spec win32-g++
mingw32-make -j1

# 安装包（需要 Inno Setup 6）
ISCC.exe installer\FnParseSetup.iss
```

## 本地 API

引擎固定监听 `127.0.0.1:8790`：

- `GET /healthz`：版本与存活
- `GET /api/win/state`、`POST /api/win/config`
- `POST /api/win/test`（`{"type":"search|bookinfo|toc|content","payload":{…}}`）
- `GET /api/win/logs?since=&n=`
- `POST /api/win/sources/{sync|addurl|testall|custom}`
- `GET /api/bus`：本地事件总线（SSE）

## 脱敏说明

本仓库为公开仓库，已做如下处理：

- 不含任何书源 JSON、`config.json`、`device.id`、缓存与日志；
- 不含服务端地址、`X-Api-Token`、内网 IP、设备 ID；
- 源码中的 `Config.server` / `Config.token` 默认空串，首次运行由用户自行填写；
- 示例配置只有 `config/config.example.json`，`server` 与 `token` 为空。

## 许可

仓库未附带开源许可证文件；如需对外授权，请由仓库所有者补充 LICENSE。
