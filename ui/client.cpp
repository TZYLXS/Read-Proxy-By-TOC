#include "client.h"

#include <QProcess>
#include <QNetworkAccessManager>
#include <QNetworkRequest>
#include <QNetworkReply>
#include <QJsonDocument>
#include <QCoreApplication>
#include <QDir>
#include <QFileInfo>
#include <QUrl>
#include <QTimer>

EngineClient::EngineClient(QObject *parent) : QObject(parent)
{
    m_nam = new QNetworkAccessManager(this);

    // 引擎定位：优先随包 Kotlin 启动脚本，其次随包 exe，最后同目录
    QString appDir = QCoreApplication::applicationDirPath();
    QStringList cands;
    cands << appDir + "/engine/fnparse-engine-kt.bat"
          << appDir + "/engine/fnparse-engine.exe"
          << appDir + "/../engine/fnparse-engine-kt.bat"
          << appDir + "/fnparse-engine-kt.bat"
          << appDir + "/fnparse-engine.exe";
    for (const QString &p : cands) {
        if (QFileInfo::exists(p)) { m_enginePath = QDir::cleanPath(p); break; }
    }

    m_poll.setInterval(1000);
    connect(&m_poll, &QTimer::timeout, this, &EngineClient::getState);
}

EngineClient::~EngineClient()
{
    stopEngine();
}

void EngineClient::startEngine()
{
    if (m_proc && m_proc->state() != QProcess::NotRunning) return;
    m_up = false;
    m_spawnTries = 0;

    auto tryHealth = [this]() {
        QNetworkRequest req(QUrl(m_base + "/healthz"));
        req.setTransferTimeout(800);
        auto *reply = m_nam->get(req);
        connect(reply, &QNetworkReply::finished, this, [this, reply]() {
            bool ok = reply->error() == QNetworkReply::NoError &&
                      reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt() == 200;
            reply->deleteLater();
            if (ok) {
                m_up = true;
                emit engineUp(true);
                emit notice(QStringLiteral("引擎在线：") + m_base, false);
                m_poll.start();
                getState();
                return;
            }
            spawnEngine();
        });
    };
    tryHealth();
}

void EngineClient::spawnEngine()
{
    if (m_enginePath.isEmpty()) {
        emit notice(QStringLiteral("未找到 fnparse-engine.exe（请把引擎放在程序目录的 engine/ 下）"), true);
        emit engineUp(false);
        return;
    }
    if (m_proc && m_proc->state() != QProcess::NotRunning) return;

    QString engineDir = QFileInfo(m_enginePath).absolutePath();
    m_proc = new QProcess(this);
    m_proc->setWorkingDirectory(engineDir);
    m_proc->setProcessChannelMode(QProcess::MergedChannels);
    connect(m_proc, &QProcess::readyReadStandardOutput, this, [this]() {
        QByteArray out = m_proc->readAllStandardOutput();
        if (!out.isEmpty()) {
            for (QString line : QString::fromUtf8(out).split('\n')) {
                if (!line.trimmed().isEmpty()) emit notice(line, false);
            }
        }
    });
    connect(m_proc, &QProcess::finished, this, [this](int code, QProcess::ExitStatus) {
        m_up = false;
        m_poll.stop();
        emit notice(QStringLiteral("引擎进程已退出（code=%1），1 秒后回探是否已有实例在跑；升级或重启部署时出现属正常").arg(code), true);
        // 引擎可能因“已有实例”直接退出且 0 码：回探健康端点，活着就复用
        QTimer::singleShot(1000, this, [this]() {
            QNetworkRequest req(QUrl(m_base + "/healthz"));
            req.setTransferTimeout(1200);
            auto *reply = m_nam->get(req);
            connect(reply, &QNetworkReply::finished, this, [this, reply]() {
                bool ok = reply->error() == QNetworkReply::NoError &&
                          reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt() == 200;
                reply->deleteLater();
                if (ok) {
                    if (!m_up) {
                        m_up = true;
                        emit engineUp(true);
                        emit notice(QStringLiteral("引擎已在线（复用已有实例）：") + m_base, false);
                        m_poll.start();
                        getState();
                    }
                } else {
                    emit engineUp(false);
                }
            });
        });
    });
    // 强制与轮询同端口/同数据目录，避免引擎目录里残留 config.json 造成端口漂移
    // 监听地址用 0.0.0.0：局域网里的服务端 / 其他节点要能直接调 FnParse 的 /api/win/tre/*；
    // UI 自身的请求仍走 m_base（127.0.0.1），不受影响
    QString listen = QStringLiteral("0.0.0.0:") + QString::number(QUrl(m_base).port(8790));
    QStringList engineArgs{ "-listen", listen };
    if (m_enginePath.endsWith(".bat", Qt::CaseInsensitive)) {
        engineArgs << "-data" << QDir::toNativeSeparators(engineDir + "/data");
        m_proc->start("cmd.exe", QStringList{ "/c", QDir::toNativeSeparators(m_enginePath) } + engineArgs);
    } else {
        engineArgs << "-data" << QDir::toNativeSeparators(engineDir + "/data");
        m_proc->start(m_enginePath, engineArgs);
    }
    emit notice(QStringLiteral("已拉起引擎：") + m_enginePath, false);

    // 轮询等待引擎起来（最多 15 秒）
    auto *waiter = new QTimer(this);
    waiter->setInterval(500);
    connect(waiter, &QTimer::timeout, this, [this, waiter]() {
        if (++m_spawnTries > 30) {
            waiter->stop();
            waiter->deleteLater();
            emit notice(QStringLiteral("引擎启动超时（15s），请查看 data/logs/fnparse.log"), true);
            emit engineUp(false);
            return;
        }
        QNetworkRequest req(QUrl(m_base + "/healthz"));
        req.setTransferTimeout(600);
        auto *reply = m_nam->get(req);
        connect(reply, &QNetworkReply::finished, this, [this, reply, waiter]() {
            bool ok = reply->error() == QNetworkReply::NoError;
            reply->deleteLater();
            if (ok) {
                waiter->stop();
                waiter->deleteLater();
                if (!m_up) {
                    m_up = true;
                    emit engineUp(true);
                    emit notice(QStringLiteral("引擎已上线，设备就绪"), false);
                    m_poll.start();
                    getState();
                }
            }
        });
    });
    waiter->start();
}

void EngineClient::stopEngine()
{
    m_poll.stop();
    if (m_proc && m_proc->state() != QProcess::NotRunning) {
        m_proc->terminate();
        if (!m_proc->waitForFinished(3000)) m_proc->kill();
    }
    m_up = false;
}

void EngineClient::restartEngine()
{
    stopEngine();
    QTimer::singleShot(400, this, &EngineClient::startEngine);
}

void EngineClient::getState()
{
    QNetworkRequest req(QUrl(m_base + "/api/win/state"));
    req.setTransferTimeout(8000);
    auto *reply = m_nam->get(req);
    connect(reply, &QNetworkReply::finished, this, [this, reply]() {
        if (reply->error() == QNetworkReply::NoError) {
            QJsonObject o = parseObj(reply->readAll());
            if (!o.isEmpty()) {
                m_up = true;
                const QString sv = o.value(QStringLiteral("config"))
                                       .toObject()
                                       .value(QStringLiteral("server"))
                                       .toString();
                if (!sv.isEmpty()) m_server = sv;
                emit stateReady(o);
            }
        }
        reply->deleteLater();
    });

    QNetworkRequest lreq(QUrl(m_base + QStringLiteral("/api/win/logs?since=%1&n=40").arg(m_logSeq)));
    lreq.setTransferTimeout(6000);
    auto *lrep = m_nam->get(lreq);
    connect(lrep, &QNetworkReply::finished, this, [this, lrep]() {
        if (lrep->error() == QNetworkReply::NoError) {
            QJsonObject o = parseObj(lrep->readAll());
            QJsonArray lines = o.value("lines").toArray();
            if (!lines.isEmpty()) {
                m_logSeq = qMax<qint64>(m_logSeq, (qint64)lines.last().toObject().value("seq").toDouble());
                emit logsReady(lines);
            }
        }
        lrep->deleteLater();
    });
}

QJsonObject EngineClient::parseObj(const QByteArray &data) const
{
    QJsonDocument d = QJsonDocument::fromJson(data);
    return d.object();
}

void EngineClient::post(const QString &path, const QJsonObject &body, const QString &tag)
{
    QNetworkRequest req(QUrl(m_base + path));
    req.setHeader(QNetworkRequest::ContentTypeHeader, "application/json");
    req.setTransferTimeout(30000);
    auto *reply = m_nam->post(req, QJsonDocument(body).toJson(QJsonDocument::Compact));
    connect(reply, &QNetworkReply::finished, this, [this, reply, tag]() {
        QJsonObject o = parseObj(reply->readAll());
        if (reply->error() != QNetworkReply::NoError && o.isEmpty()) {
            emit notice(tag + QStringLiteral(" 失败：") + reply->errorString(), true);
        } else if (!o.value("ok").toBool(false) && o.contains("error")) {
            emit notice(tag + QStringLiteral(" 失败：") + o.value("error").toString(), true);
        } else {
            emit notice(tag + QStringLiteral(" 成功"), false);
        }
        reply->deleteLater();
    });
}

void EngineClient::applyConfig(const QJsonObject &patch)
{
    post("/api/win/config", patch, QStringLiteral("应用配置"));
}

void EngineClient::syncSources()
{
    post("/api/win/sources/sync", QJsonObject(), QStringLiteral("同步书源"));
}

// 连接测试：取引擎 /healthz 与服务端 /api/health，能取到数据即视为连上
void EngineClient::probe()
{
    QNetworkRequest req(QUrl(m_base + QStringLiteral("/healthz")));
    req.setTransferTimeout(8000);
    auto *reply = m_nam->get(req);
    connect(reply, &QNetworkReply::finished, this, [this, reply]() {
        QJsonObject o = parseObj(reply->readAll());
        const bool engOk = reply->error() == QNetworkReply::NoError && o.value("ok").toBool(false);
        const QString engErr = reply->errorString();
        const QString engVer = o.value("version").toString();
        reply->deleteLater();
        if (!engOk) {
            emit notice(QStringLiteral("连接测试 失败：引擎不可达（") + engErr + QStringLiteral("）"), true);
            return;
        }
        const QString engText = engVer.isEmpty() ? QStringLiteral("引擎在线")
                                                 : QStringLiteral("引擎 ") + engVer;
        if (m_server.isEmpty()) {
            emit notice(QStringLiteral("连接测试 成功：") + engText + QStringLiteral("；服务端地址未配置"), false);
            return;
        }
        QNetworkRequest sreq(QUrl(m_server + QStringLiteral("/api/health")));
        sreq.setTransferTimeout(8000);
        auto *srep = m_nam->get(sreq);
        connect(srep, &QNetworkReply::finished, this, [this, srep, engText]() {
            QJsonObject so = parseObj(srep->readAll());
            const bool srvOk = srep->error() == QNetworkReply::NoError && so.value("ok").toBool(false);
            const QString srvErr = srep->errorString();
            const QString srvVer = so.value("version").toString();
            srep->deleteLater();
            if (srvOk) {
                emit notice(QStringLiteral("连接测试 成功：") + engText +
                                (srvVer.isEmpty() ? QStringLiteral(" · 服务端在线")
                                                  : QStringLiteral(" · 服务端 ") + srvVer),
                            false);
            } else {
                emit notice(QStringLiteral("连接测试 部分失败：") + engText +
                                QStringLiteral("，服务端不可达（") + srvErr + QStringLiteral("）"),
                            true);
            }
        });
    });
}

void EngineClient::runTest(const QString &type, const QJsonObject &payload)
{
    QJsonObject body;
    body.insert("type", type);
    body.insert("payload", payload);
    post("/api/win/test", body, QStringLiteral("测试解析 " ) + type);
}

void EngineClient::addNetworkSource(const QString &url)
{
    QJsonObject body;
    body.insert(QStringLiteral("url"), url);
    postSource("/api/win/sources/addurl", body, QStringLiteral("addurl"));
}

void EngineClient::testAllSources(const QString &key, int concurrency)
{
    QJsonObject body;
    body.insert(QStringLiteral("key"), key);
    body.insert(QStringLiteral("concurrency"), concurrency);
    postSource("/api/win/sources/testall", body, QStringLiteral("testall"));
}

void EngineClient::removeCustomSource(const QString &url)
{
    QJsonObject body;
    body.insert(QStringLiteral("url"), url);
    postSource("/api/win/sources/custom", body, QStringLiteral("remove"));
}

// 导入本地文件：sources=书源 JSON，replace=净化规则，feeds=订阅
void EngineClient::importLocalFile(const QString &kind, const QString &jsonText)
{
    QJsonObject body;
    body.insert(QStringLiteral("json"), jsonText);
    if (kind == QLatin1String("sources")) {
        post("/api/win/sources/import", body, QStringLiteral("导入书源"));
    } else {
        body.insert(QStringLiteral("kind"), kind);
        post("/api/win/local/import", body,
             kind == QLatin1String("replace") ? QStringLiteral("导入净化规则") : QStringLiteral("导入订阅"));
    }
}

void EngineClient::localClear(const QString &kind)
{
    QJsonObject body;
    body.insert(QStringLiteral("kind"), kind);
    post("/api/win/local/clear", body,
         kind == QLatin1String("replace") ? QStringLiteral("清空净化规则") : QStringLiteral("清空订阅"));
}

// 墓碑：巡逻 / 启停 / 增删黑名单条目
void EngineClient::tombstoneAction(const QString &action, const QString &url, const QString &name)
{
    QJsonObject body;
    body.insert(QStringLiteral("action"), action);
    if (!url.isEmpty()) body.insert(QStringLiteral("bookUrl"), url);
    if (!name.isEmpty()) body.insert(QStringLiteral("name"), name);
    QString tag = QStringLiteral("墓碑");
    if (action == QLatin1String("patrol")) tag = QStringLiteral("墓碑巡逻");
    else if (action == QLatin1String("enable")) tag = QStringLiteral("开启墓碑巡逻");
    else if (action == QLatin1String("disable")) tag = QStringLiteral("关闭墓碑巡逻");
    post("/api/win/tombstone", body, tag);
}

// postSource：书源工具专用，把完整响应交给界面展示（测试结果是结构化多步）。
void EngineClient::postSource(const QString &path, const QJsonObject &body, const QString &tag)
{
    QNetworkRequest req(QUrl(m_base + path));
    req.setHeader(QNetworkRequest::ContentTypeHeader, "application/json");
    req.setTransferTimeout(160000);
    auto *reply = m_nam->post(req, QJsonDocument(body).toJson(QJsonDocument::Compact));
    connect(reply, &QNetworkReply::finished, this, [this, reply, tag]() {
        QJsonObject o = parseObj(reply->readAll());
        o.insert(QStringLiteral("_tag"), tag);
        o.insert(QStringLiteral("_netError"), reply->errorString());
        emit sourceResult(o);
        reply->deleteLater();
    });
}

// 列出 cache/nb 下的整本缓存，供「.nb → md 上传」对话框选择
void EngineClient::listNb()
{
    QNetworkRequest req(QUrl(m_base + QStringLiteral("/api/win/nb")));
    req.setTransferTimeout(30000);
    auto *reply = m_nam->get(req);
    connect(reply, &QNetworkReply::finished, this, [this, reply]() {
        QJsonObject o = parseObj(reply->readAll());
        if (reply->error() != QNetworkReply::NoError && o.isEmpty())
            emit notice(QStringLiteral("读取整本缓存失败：") + reply->errorString(), true);
        emit nbListReady(o);
        reply->deleteLater();
    });
}

// .nb → md（upload=true 时同时上传服务端）。上传 15MB 级别会给足 10 分钟。
void EngineClient::uploadNb(const QString &file, bool upload)
{
    QJsonObject body;
    body.insert(QStringLiteral("file"), file);
    body.insert(QStringLiteral("upload"), upload);
    QNetworkRequest req(QUrl(m_base + QStringLiteral("/api/win/nb2md")));
    req.setHeader(QNetworkRequest::ContentTypeHeader, "application/json");
    req.setTransferTimeout(600000);
    auto *reply = m_nam->post(req, QJsonDocument(body).toJson(QJsonDocument::Compact));
    connect(reply, &QNetworkReply::finished, this, [this, reply]() {
        QJsonObject o = parseObj(reply->readAll());
        const QString book = o.value("book").toString();
        const int kb = o.value("mdKB").toInt();
        const bool uploaded = o.value("uploaded").toBool(false);
        const QString err = o.value("error").toString();
        if (!o.value("ok").toBool()) {
            QString why = err;
            if (why.isEmpty()) why = QStringLiteral("未知原因（见引擎日志）");
            emit notice(QStringLiteral("%1 转 md 失败：%2").arg(book, why), true);
        } else if (uploaded) {
            emit notice(QStringLiteral("%1 → md 完成：%2 章 / %3 KB，已上传 %4")
                        .arg(book).arg(o.value("chapters").toInt()).arg(kb)
                        .arg(o.value("serviceBase").toString()), false);
        } else if (!err.isEmpty()) {
            emit notice(QStringLiteral("%1 → md 完成：%2 章 / %3 KB，本地已生成；上传失败：%4")
                        .arg(book).arg(o.value("chapters").toInt()).arg(kb).arg(err), true);
        } else {
            emit notice(QStringLiteral("%1 → md 完成：%2 章 / %3 KB，仅落本地 %4")
                        .arg(book).arg(o.value("chapters").toInt()).arg(kb)
                        .arg(o.value("mdPath").toString()), false);
        }
        reply->deleteLater();
    });
}
