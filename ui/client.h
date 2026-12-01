#ifndef FPCLIENT_H
#define FPCLIENT_H

#include <QObject>
#include <QJsonObject>
#include <QJsonArray>
#include <QTimer>
#include <QString>

class QProcess;
class QNetworkAccessManager;

class EngineClient : public QObject {
    Q_OBJECT
public:
    explicit EngineClient(QObject *parent = nullptr);
    ~EngineClient() override;

    QString baseUrl() const { return m_base; }
    QString enginePath() const { return m_enginePath; }
    bool running() const { return m_up; }

    void startEngine();
    void stopEngine();
    void restartEngine();

    void applyConfig(const QJsonObject &patch);
    void syncSources();
    void probe();
    void runTest(const QString &type, const QJsonObject &payload);
    void addNetworkSource(const QString &url);
    void testAllSources(const QString &key, int concurrency);
    void removeCustomSource(const QString &url);
    void listNb();
    void uploadNb(const QString &file, bool upload);

    // 本地导入：sources=书源 JSON，replace=净化规则，feeds=订阅
    void importLocalFile(const QString &kind, const QString &jsonText);
    void localClear(const QString &kind);

    // 墓碑：action = add / remove / patrol / enable / disable / interval
    void tombstoneAction(const QString &action, const QString &url = QString(),
                         const QString &name = QString());

signals:
    void stateReady(const QJsonObject &state);
    void logsReady(const QJsonArray &lines);
    void notice(const QString &text, bool isError);
    void engineUp(bool up);
    void sourceResult(const QJsonObject &res);
    void nbListReady(const QJsonObject &res);

private:
    void post(const QString &path, const QJsonObject &body, const QString &tag);
    void postSource(const QString &path, const QJsonObject &body, const QString &tag);
    void spawnEngine();
    void getState();
    QJsonObject parseObj(const QByteArray &data) const;

    QString m_base = "http://127.0.0.1:8790";
    QString m_server;   // 引擎配置里的服务端地址，来自 /api/win/state
    QString m_enginePath;
    QProcess *m_proc = nullptr;
    QNetworkAccessManager *m_nam = nullptr;
    QTimer m_poll;
    qint64 m_logSeq = 0;
    bool m_up = false;
    int m_spawnTries = 0;
};

#endif
