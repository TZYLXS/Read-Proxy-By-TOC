#ifndef FPPMAINWINDOW_H
#define FPPMAINWINDOW_H

#include <QMainWindow>
#include <QJsonObject>
#include <QJsonArray>
#include <QVector>
#include <QString>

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
class QSpinBox;
class QComboBox;
class QListWidget;
class QDialog;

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

private:
    QWidget *buildHeader();
    QWidget *buildLeft();
    QWidget *buildCenter();
    QWidget *buildRight();
    QWidget *buildLog();
    QWidget *buildFooter();
    void addLog(const QString &level, const QString &msg, qint64 atMs);
    void buildSourceTool();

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
    QListWidget *m_sourceList = nullptr;

    QLabel *m_chipServer = nullptr;
    QLabel *m_chipDevice = nullptr;
    QLabel *m_chipSource = nullptr;
    QLabel *m_footer = nullptr;
    QLabel *m_uptime = nullptr;

    QLineEdit *m_serverEdit = nullptr;
    QLineEdit *m_tokenEdit = nullptr;
    QSpinBox *m_workers = nullptr;
    QSpinBox *m_quota = nullptr;
    QComboBox *m_testType = nullptr;
    QLineEdit *m_testPayload = nullptr;

    QDialog *m_toolDlg = nullptr;
    QPlainTextEdit *m_toolOut = nullptr;
    QLabel *m_toolProgress = nullptr;
    QLineEdit *m_toolNetUrl = nullptr;
    QLineEdit *m_toolSource = nullptr;
    QLineEdit *m_toolKey = nullptr;

    bool m_toggles[4] = {true, true, true, true}; // tre, toc, bridge, autoSource
    bool m_syncing = false;
    int m_srcCountShown = -1;
    qint64 m_srcSyncShown = -1;
};

#endif
