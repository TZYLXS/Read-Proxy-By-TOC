#ifndef FPPMAINWINDOW_H
#define FPPMAINWINDOW_H

#include <QMainWindow>
#include <QJsonObject>
#include <QJsonArray>
#include <QVector>
#include <QString>
#include <QMap>

#include "widgets.h"

class EngineClient;
class ToggleSwitch;
class KpiCard;
class Sparkline;
class TypeBars;
class RingGauge;
class QTableWidget;
class QPlainTextEdit;
class QLabel;
class QLineEdit;
class QPushButton;
class QSpinBox;
class QComboBox;
class QListWidget;
class QDialog;
class QVBoxLayout;
class QProgressBar;

class MainWindow : public QMainWindow {
    Q_OBJECT
public:
    explicit MainWindow(QWidget *parent = nullptr);

private slots:
    void onState(const QJsonObject &s);
    void onLogs(const QJsonArray &lines);
    void onNotice(const QString &text, bool isError);
    void onEngineUp(bool up);
    void pushToggles();
    void applyServer();
    void openSourceTool();
    void onSourceResult(const QJsonObject &res);
    void openNbUpload();
    void onNbList(const QJsonObject &res);
    void openSettings();
    void saveSettings();

private:
    QWidget *buildHeader();
    QWidget *buildLeft();
    QWidget *buildCenter();
    QWidget *buildRight();
    QWidget *buildLog();
    QWidget *buildFooter();
    void addLog(const QString &level, const QString &msg, qint64 atMs);
    void buildSourceTool();
    void buildSettings();
    void syncProgress(const QJsonArray &progress);
    void openServicePage(const QString &hash);
    void importLocalFile(const QString &kind);
    QString serviceBase() const;

    EngineClient *m_cl = nullptr;

    ToggleSwitch *m_toc = nullptr;
    ToggleSwitch *m_tre = nullptr;
    ToggleSwitch *m_bridge = nullptr;

    KpiCard *m_kDone = nullptr;
    KpiCard *m_kFail = nullptr;
    KpiCard *m_kRate = nullptr;
    KpiCard *m_kLat = nullptr;
    Sparkline *m_spark = nullptr;
    TypeBars *m_bars = nullptr;
    RingGauge *m_gauge = nullptr;

    QTableWidget *m_devices = nullptr;
    QTableWidget *m_tasks = nullptr;
    QPlainTextEdit *m_log = nullptr;
    QComboBox *m_logLevel = nullptr;
    QLineEdit *m_logFilter = nullptr;
    QPushButton *m_logPause = nullptr;
    QLabel *m_logStat = nullptr;
    QListWidget *m_sourceList = nullptr;

    // 日志缓存与过滤（大屏日志面板 v2：分级 + 关键字 + 暂停滚动 + 异常计数）
    struct LogRec { QString level; QString msg; qint64 at = 0; };
    QVector<LogRec> m_logRecs;
    bool m_logPaused = false;
    bool logPass(const LogRec &r) const;
    void appendLogLine(const LogRec &r);
    void rebuildLog();
    void updateLogStat();

    QLabel *m_chipServer = nullptr;
    QLabel *m_chipDevice = nullptr;
    QLabel *m_chipSource = nullptr;
    QLabel *m_footer = nullptr;
    QLabel *m_uptime = nullptr;

    QComboBox *m_testType = nullptr;
    QLineEdit *m_testPayload = nullptr;

    QDialog *m_toolDlg = nullptr;
    QTableWidget *m_nbTable = nullptr;
    QDialog *m_nbDlg = nullptr;
    QLabel *m_nbHint = nullptr;
    QPlainTextEdit *m_toolOut = nullptr;
    QLabel *m_toolProgress = nullptr;
    QLineEdit *m_toolNetUrl = nullptr;
    QLineEdit *m_toolSource = nullptr;
    QLineEdit *m_toolKey = nullptr;

    // 逐本进度（左栏）
    struct ProgRow {
        QWidget *w = nullptr;
        QLabel *name = nullptr;
        QLabel *pct = nullptr;
        QProgressBar *bar = nullptr;
        QLabel *note = nullptr;
    };
    QVBoxLayout *m_nbRows = nullptr;
    QVBoxLayout *m_mdRows = nullptr;
    QMap<QString, ProgRow> m_rows;
    QLabel *m_nbEmpty = nullptr;
    QLabel *m_mdEmpty = nullptr;

    // 墓碑（左栏）：已删书黑名单 + 巡逻
    ToggleSwitch *m_tsSwitch = nullptr;
    QLabel *m_tsMeta = nullptr;
    QLabel *m_tsStat = nullptr;
    QLabel *m_tsHit = nullptr;
    bool m_tsSyncing = false;
    void syncTombstone(const QJsonObject &t);

    // 设置对话框
    QDialog *m_setDlg = nullptr;
    QLabel *m_setNbCount = nullptr;
    QLabel *m_setMdCount = nullptr;
    QLabel *m_setSpace = nullptr;
    QProgressBar *m_setSpaceBar = nullptr;
    QLabel *m_setVersion = nullptr;
    QLineEdit *m_setServer = nullptr;
    QLineEdit *m_setToken = nullptr;
    QLabel *m_setTokenState = nullptr;
    QSpinBox *m_setWorkers = nullptr;
    QSpinBox *m_setQuota = nullptr;
    QLabel *m_setSrcInfo = nullptr;
    QLabel *m_setRuleInfo = nullptr;
    QLabel *m_setFeedInfo = nullptr;
    QString m_locDir;
    QString m_locSources;
    QString m_locRule;
    QString m_locFeed;
    bool m_firstRunChecked = false;
    bool m_settingsFirstRun = false;

    bool m_toggles[4] = {true, true, true, true}; // tre, toc, bridge, autoSource
    bool m_syncing = false;
    int m_srcCountShown = -1;
    qint64 m_srcSyncShown = -1;
    QString m_lastServer;
    bool m_tokenSet = false;
    int m_lastWorkers = 3;
    int m_lastQuotaGB = 32;
    int m_lastUsedMB = 0;
    int m_lastFreeMB = 0;
};

#endif
