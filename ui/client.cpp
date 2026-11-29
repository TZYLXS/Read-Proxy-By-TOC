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
        emit notice(QStringLiteral("引擎进程退出，code=%1").arg(code), true);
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
    QString listen = QUrl(m_base).host() + ":" + QString::number(QUrl(m_base).port(8790));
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
                emit stateReady(o);
            }
        }
        reply->deleteLater();
    });

    QNetworkRequest lreq(QUrl(m_base + QStringLiteral("/api/win/logs?since=%1&n=120").arg(m_logSeq)));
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
    req.setTransferTimeout(9000);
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

void EngineClient::probe()
{
    post("/api/win/probe", QJsonObject(), QStringLiteral("连接测试"));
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
