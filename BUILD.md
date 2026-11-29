# 构建指南（Windows x64）

本文档从零构建 **Read-Proxy By TOC（FnParse Win64）**：Kotlin 解析引擎 + Qt 6 大屏 + 免安装 JRE + Inno Setup 安装包。

## 0. 依赖清单

| 组件 | 版本 / 说明 |
| --- | --- |
| JDK | 17（建议 Eclipse Temurin 17），`JAVA_HOME` 指向它，且 `jlink` 可用 |
| Gradle | 仓库自带 wrapper（8.3），无需单独安装；首次构建需联网下载依赖与发行包 |
| Qt | 6.8.x `mingw_64`，另需 `Qt\Tools\mingw1310_64` |
| Inno Setup | 6.x（仅打安装包需要） |
| 系统 | Windows 10/11 x64，PowerShell 7 或 5.1 |

工具链加入 `PATH`（示例，按实际安装位置调整）：

```powershell
$env:JAVA_HOME = "C:\Program Files\Eclipse Adoptium\jdk-17.0.21.9-hotspot"
$env:PATH = "C:\Qt\Tools\mingw1310_64\bin;C:\Qt\6.8.1\mingw_64\bin;" + $env:PATH
```

## 1. 编译解析引擎（Kotlin）

```powershell
cd engine-kt
.\gradlew.bat installDist --console=plain --no-daemon
```

产物：

```
engine-kt\build\install\fnparse-engine-kt\
  bin\fnparse-engine-kt{,.bat}
  lib\*.jar          # 含 fnparse-engine-kt-1.1.0.jar、jsoup、gson、json-path、JsoupXpath、
                     # rhino、commons-text、kotlin-stdlib、quick-transfer-core
```

单独验证（不依赖 JRE 打包，直接用 JDK 跑）：

```powershell
& "$env:JAVA_HOME\bin\java.exe" -Dfile.encoding=UTF-8 -Xss4m `
  --add-opens=java.base/java.lang=ALL-UNNAMED --add-opens=java.base/java.util=ALL-UNNAMED `
  --add-opens=java.base/java.lang.reflect=ALL-UNNAMED --add-opens=java.base/java.text=ALL-UNNAMED `
  -cp "engine-kt\build\install\fnparse-engine-kt\lib\*" fnparse.MainKt -data .\data
# 另开窗口：curl http://127.0.0.1:8790/healthz
```

> `--add-opens` 必须带：Rhino 初始化 `JavaMembers` 会反射 `java.base`，JDK 17 强封装下缺这几条会报 `Could not initialize class org.mozilla.javascript.JavaMembers`，书源里的 `<js>` 规则全废。

## 2. 编译 Qt 6 大屏

`ui/FnParseDash.pro` 的 `DESTDIR` 是 `../build`，从 `build` 目录执行：

```powershell
cd build
qmake ..\ui\FnParseDash.pro -spec win32-g++
mingw32-make -j1
```

产物 `build\FnParseDash.exe`。图标已由 `ui/icon.rc` 编进资源段，同时 `resources.qrc` 收了 `assets/fnparse.ico` 供 `setWindowIcon` 使用；如果你换图标，重跑 `qmake` 才会重新生成 windres 规则。

## 3. 组装 dist 目录

目标结构：

```
dist\FnParse-Win64\
  FnParseDash.exe
  platforms\  styles\  tls\  ...            # windeployqt 输出
  engine\
    lib\*.jar                                # 第 1 步的全部 jar
    data\                                    # 空目录，运行后生成 logs / cache / sources
    config\config.json                       # 由 config\config.example.json 复制
    fnparse-engine-kt.bat                    # packaging\fnparse-engine-kt.bat
  jre\                                       # 第 4 步 jlink 产物
  docs\
```

```powershell
$dist = ".\dist\FnParse-Win64"
New-Item -ItemType Directory -Force -Path "$dist\engine\lib", "$dist\engine\data", "$dist\engine\config", "$dist\docs" | Out-Null

Copy-Item ".\build\FnParseDash.exe" "$dist\FnParseDash.exe" -Force
Copy-Item ".\engine-kt\build\install\fnparse-engine-kt\lib\*" "$dist\engine\lib\" -Force
Copy-Item ".\packaging\fnparse-engine-kt.bat" "$dist\engine\" -Force
Copy-Item ".\config\config.example.json" "$dist\engine\config\config.json" -Force
```

部署 Qt 依赖：

```powershell
windeployqt.exe --release --no-translations --no-opengl-sw --no-system-d3d-compiler --compiler-runtime "$dist\FnParseDash.exe"
Copy-Item "C:\Qt\6.8.1\mingw_64\plugins\platforms\qoffscreen.dll" "$dist\platforms\" -Force
```

## 4. 生成随包 JRE（jlink）

```powershell
jlink `
  --add-modules java.base,java.compiler,java.datatransfer,java.desktop,java.logging,java.naming,`
java.prefs,java.scripting,java.security.sasl,java.xml,jdk.crypto.ec,jdk.httpserver,jdk.unsupported,jdk.zipfs `
  --strip-debug --no-header-files --no-man-pages --compress=2 `
  --output "$dist\jre"
```

**`java.compiler` 不能省**：缺它时 Rhino 的 `JavaMembers` 静态初始化会引用 `javax.lang.model.SourceVersion`，报 `NoClassDefFoundError`，而 `--add-opens` 补不了缺模块。产物约 42–43 MB。

## 5. 打安装包（可选）

```powershell
& "C:\Program Files (x86)\Inno Setup 6\ISCC.exe" ".\installer\FnParseSetup.iss"
```

脚本里的 `SrcDir` 是 `..\..\dist\FnParse-Win64`（相对 `installer\`），输出到 `dist\FnParse-Win64-{#AppVer}-Setup.exe`。安装包已排除 `engine\config\config.json`、`engine\data\sources*.json`、`engine\data\logs`、`engine\data\cache`、`cache`，即**不含书源、地址、令牌**。

## 6. 验证

```powershell
# 1) 引擎存活与版本
curl.exe -s http://127.0.0.1:8790/healthz

# 2) 本地链路自测（换成你自己的源与书名）
curl.exe -s -X POST http://127.0.0.1:8790/api/win/test -H "Content-Type: application/json" `
  --data-raw '{"type":"search","payload":{"source":"https://example.com","key":"测试"}}'

# 3) 安装包静默覆盖安装（升级前必须同时结束 UI 与 8790 上的 java）
Get-Process FnParseDash -ErrorAction SilentlyContinue | Stop-Process -Force
Get-NetTCPConnection -LocalPort 8790 -State Listen -ErrorAction SilentlyContinue |
  Select-Object -ExpandProperty OwningProcess -Unique | ForEach-Object { Stop-Process -Id $_ -Force }
Start-Process ".\dist\FnParse-Win64-1.1.7-Setup.exe" `
  -ArgumentList '/VERYSILENT /SUPPRESSMSGBOXES /NORESTART /TASKS="desktopicon"' -Wait
```

## 7. 已知坑

1. **`fnparse-engine-kt.bat` 只能 ASCII**。cmd 会把中文注释和 `<` 当命令执行，写中文会直接报「不是内部或外部命令」。文件建议 CRLF 换行。
2. **升级安装要先杀 java**。`engine\lib\*.jar` 被 java 占用时 Inno 覆盖会失败（退出码 5）；`FnParseSetup.iss` 的 `[Code]` 已按 8790 端口清理，但你自己脚本化安装时也要照做。
3. **`Grep` 全仓库会命中大体积 `sources.json`**。书源文件动辄数 MB，扫描时限定到 `engine-kt\src`、`ui`、`installer`。
4. **改 `.pro` 新增 `RC_FILE` 后必须重跑 `qmake`**，否则 Makefile 里没有 windres 规则，图标不会进 exe。
5. **图标缓存**：替换 exe 图标后若资源管理器还显示旧图标，执行 `ie4uinit.exe`（需全路径，通常不在 PATH）。
6. **跨协议重定向**：JDK `HttpURLConnection` 不自动跟 http→https / 跨主机 301，引擎里已手动跟随最多 5 跳；自行改写抓取层时别丢掉这段。
7. **Cloudflare**：部分站点对 JVM 客户端 TLS 指纹直接 403（`Attention Required!`），这是源站拦截，不是解析规则问题。

## 8. 目录与数据约定

- 配置：`engine\config\config.json`（首次运行按 `config.example.json` 生成，`server`/`token` 为空）。
- 运行数据：`engine\data\logs\fnparse.log`（JSONL）、`engine\data\sources*.json`。
- 整本缓存：`<cacheDir>\nb\<sha1(bookUrl)>.nb`；断点 `.nb.part` + `.nb.part.json`。
- 卸载：Inno 的 `[UninstallDelete]` 会清 `cache`、`engine\data\logs`、`engine\data\cache`。
