#include "mainwindow.h"
#include "client.h"

#include <QWidget>
#include <QVBoxLayout>
#include <QHBoxLayout>
#include <QGridLayout>
#include <QLabel>
#include <QStyle>
#include <QPushButton>
#include <QLineEdit>
#include <QSpinBox>
#include <QComboBox>
#include <QTableWidget>
#include <QHeaderView>
#include <QPlainTextEdit>
#include <QListWidget>
#include <QScrollArea>
#include <QFrame>
#include <QDateTime>
#include <QJsonObject>
#include <QJsonValue>
#include <QJsonDocument>
#include <QJsonArray>
#include <QScrollBar>
#include <QHash>
#include <QTextCursor>
#include <QTextCharFormat>
#include <QDialog>
#include <QDialogButtonBox>
#include <QFormLayout>
#include <QPixmap>
#include <QFile>
#include <QFontDatabase>
#include <QTimer>
#include <algorithm>

static const QColor ACCENT(56, 225, 255);
static const QColor GREEN(126, 231, 135);
static const QColor RED(255, 107, 129);
static const QColor AMBER(255, 196, 92);

static QFrame *makePanel(const QString &title, QWidget *body, QWidget *parent = nullptr)
{
    auto *f = new QFrame(parent);
    f->setObjectName("panel");
    auto *v = new QVBoxLayout(f);
    v->setContentsMargins(14, 12, 14, 14);
    v->setSpacing(8);
    if (!title.isEmpty()) {
        auto *t = new QLabel(title, f);
        t->setObjectName("panelTitle");
        v->addWidget(t);
    }
    v->addWidget(body, 1);
    return f;
}

static QString fmtDuration(qint64 sec)
{
    if (sec <= 0) return "--";
    qint64 h = sec / 3600, m = (sec % 3600) / 60, s = sec % 60;
    if (h > 0) return QString("%1h%2m").arg(h).arg(m);
    if (m > 0) return QString("%1m%2s").arg(m).arg(s);
    return QString("%1s").arg(s);
}

static QLabel *chip(const QString &text, QWidget *parent)
{
    auto *l = new QLabel(text, parent);
    l->setObjectName("chip");
    l->setAlignment(Qt::AlignCenter);
    return l;
}

MainWindow::MainWindow(QWidget *parent) : QMainWindow(parent)
{
    setWindowTitle(QStringLiteral("FnParse · Win64 代理解析引擎"));
    resize(1560, 980);
    setMinimumSize(1280, 820);

    auto *central = new QWidget(this);
    central->setObjectName("root");
    auto *rootV = new QVBoxLayout(central);
    rootV->setContentsMargins(18, 12, 18, 8);
    rootV->setSpacing(12);

    rootV->addWidget(buildHeader());

    auto *body = new QHBoxLayout();
    body->setSpacing(12);
    body->addWidget(buildLeft(), 0);
    body->addWidget(buildCenter(), 1);
    body->addWidget(buildRight(), 0);
    rootV->addLayout(body, 1);

    rootV->addWidget(buildLog());
    rootV->addWidget(buildFooter());

    setCentralWidget(central);

    m_cl = new EngineClient(this);
    connect(m_cl, &EngineClient::stateReady, this, &MainWindow::onState);
    connect(m_cl, &EngineClient::logsReady, this, &MainWindow::onLogs);
    connect(m_cl, &EngineClient::notice, this, &MainWindow::onNotice);
    connect(m_cl, &EngineClient::engineUp, this, &MainWindow::onEngineUp);
    connect(m_cl, &EngineClient::sourceResult, this, &MainWindow::onSourceResult);

    connect(m_toc, &QAbstractButton::toggled, this, &MainWindow::pushToggles);
    connect(m_tre, &QAbstractButton::toggled, this, &MainWindow::pushToggles);
    connect(m_bridge, &QAbstractButton::toggled, this, &MainWindow::pushToggles);

    addLog("info", QStringLiteral("大屏启动，准备拉起解析引擎…"), QDateTime::currentMSecsSinceEpoch());
    QTimer::singleShot(200, this, [this]() { m_cl->startEngine(); });
}

QWidget *MainWindow::buildHeader()
{
    auto *w = new QWidget(this);
    w->setObjectName("header");
    w->setFixedHeight(66);
    auto *h = new QHBoxLayout(w);
    h->setContentsMargins(18, 8, 18, 8);
    h->setSpacing(10);

    auto *titleBox = new QVBoxLayout();
    titleBox->setSpacing(0);
    auto *logo = new QLabel(w);
    logo->setObjectName("brandLogo");
    QPixmap pmLogo(":/assets/logo96.png");
    if (!pmLogo.isNull()) {
        logo->setPixmap(pmLogo.scaled(48, 48, Qt::KeepAspectRatio, Qt::SmoothTransformation));
    }
    logo->setFixedSize(50, 50);
    logo->setAlignment(Qt::AlignCenter);
    h->addWidget(logo);
    auto *t1 = new QLabel(QStringLiteral("FnParse"), w);
    t1->setObjectName("brand");
    auto *t2 = new QLabel(QStringLiteral("Win64 代理解析引擎 · 软总线节点 · TOC / TRE / 解析桥"), w);
    t2->setObjectName("brandSub");
    titleBox->addWidget(t1);
    titleBox->addWidget(t2);
    h->addLayout(titleBox);

    m_chipServer = chip(QStringLiteral("● 服务端 未连接"), w);
    m_chipDevice = chip(QStringLiteral("设备 --"), w);
    m_chipSource = chip(QStringLiteral("书源 --"), w);
    m_uptime = chip(QStringLiteral("运行 --"), w);
    for (QLabel *l : {m_chipServer, m_chipDevice, m_chipSource, m_uptime}) h->addWidget(l);

    h->addStretch(1);

    auto *bSync = new QPushButton(QStringLiteral("同步书源"), w);
    auto *bProbe = new QPushButton(QStringLiteral("测试连接"), w);
    auto *bRestart = new QPushButton(QStringLiteral("重启引擎"), w);
    bRestart->setObjectName("danger");
    h->addWidget(bSync);
    h->addWidget(bProbe);
    h->addWidget(bRestart);

    connect(bSync, &QPushButton::clicked, this, [this]() { m_cl->syncSources(); });
    connect(bProbe, &QPushButton::clicked, this, [this]() { m_cl->probe(); });
    connect(bRestart, &QPushButton::clicked, this, [this]() {
        addLog("warn", QStringLiteral("手动重启引擎"), QDateTime::currentMSecsSinceEpoch());
        m_cl->restartEngine();
    });
    return w;
}

QWidget *MainWindow::buildLeft()
{
    // 左栏整体放进滚动区：窗口高度不足时不会把输入框/开关压扁
    auto *scroll = new QScrollArea(this);
    scroll->setObjectName("leftScroll");
    scroll->setWidgetResizable(true);
    scroll->setFrameShape(QFrame::NoFrame);
    scroll->setFixedWidth(352);
    scroll->setHorizontalScrollBarPolicy(Qt::ScrollBarAlwaysOff);

    auto *w = new QWidget(scroll);
    w->setObjectName("leftCol");
    auto *v = new QVBoxLayout(w);
    v->setContentsMargins(0, 0, 8, 0);
    v->setSpacing(10);

    auto *sw = new QWidget(w);
    auto *sv = new QVBoxLayout(sw);
    sv->setContentsMargins(0, 0, 0, 0);
    sv->setSpacing(10);
    m_tre = new ToggleSwitch(QStringLiteral("TRE 规则引擎"),
                             QStringLiteral("书源规则解析：详情 / 目录 / 正文 / 搜索"), ACCENT, sw);
    m_toc = new ToggleSwitch(QStringLiteral("TOC 通道"),
                             QStringLiteral("领取目录任务，独立队列 + 分页续抓"), GREEN, sw);
    m_bridge = new ToggleSwitch(QStringLiteral("解析桥"),
                                QStringLiteral("整本 / 单章分片上传（fnreader.ebook.v1）"), AMBER, sw);
    m_tre->setCheckedSilently(true);
    m_toc->setCheckedSilently(true);
    m_bridge->setCheckedSilently(true);
    sv->addWidget(m_tre);
    sv->addWidget(m_toc);
    sv->addWidget(m_bridge);
    v->addWidget(makePanel(QStringLiteral("通道开关（默认全开）"), sw, w));

    auto *cfg = new QWidget(w);
    auto *cv = new QVBoxLayout(cfg);
    cv->setContentsMargins(0, 0, 0, 0);
    cv->setSpacing(6);
    auto *l1 = new QLabel(QStringLiteral("服务端地址"), cfg);
    l1->setObjectName("fieldLabel");
    m_serverEdit = new QLineEdit(cfg);
    m_serverEdit->setPlaceholderText(QStringLiteral("http://<服务器地址>:<端口>"));
    m_serverEdit->setMinimumHeight(30);
    auto *l2 = new QLabel(QStringLiteral("访问令牌 X-Api-Token"), cfg);
    l2->setObjectName("fieldLabel");
    m_tokenEdit = new QLineEdit(cfg);
    m_tokenEdit->setEchoMode(QLineEdit::Password);
    m_tokenEdit->setPlaceholderText(QStringLiteral("已设置则留空不修改"));
    m_tokenEdit->setMinimumHeight(30);
    auto *l3 = new QLabel(QStringLiteral("并发 worker"), cfg);
    l3->setObjectName("fieldLabel");
    m_workers = new QSpinBox(cfg);
    m_workers->setRange(1, 16);
    m_workers->setValue(3);
    m_workers->setMinimumHeight(30);
    auto *lq = new QLabel(QStringLiteral("整本缓存池上限（GB，可改）"), cfg);
    lq->setObjectName("fieldLabel");
    m_quota = new QSpinBox(cfg);
    m_quota->setRange(1, 512);
    m_quota->setValue(32);
    m_quota->setSuffix(QStringLiteral(" GB"));
    m_quota->setMinimumHeight(30);
    auto *bApply = new QPushButton(QStringLiteral("应用到引擎"), cfg);
    cv->addWidget(l1);
    cv->addWidget(m_serverEdit);
    cv->addWidget(l2);
    cv->addWidget(m_tokenEdit);
    cv->addWidget(l3);
    cv->addWidget(m_workers);
    cv->addWidget(lq);
    cv->addWidget(m_quota);
    cv->addWidget(bApply);
    connect(bApply, &QPushButton::clicked, this, &MainWindow::applyServer);
    v->addWidget(makePanel(QStringLiteral("服务端接入"), cfg, w));

    auto *sbox = new QWidget(w);
    auto *sbv = new QVBoxLayout(sbox);
    sbv->setContentsMargins(0, 0, 0, 0);
    sbv->setSpacing(6);
    auto *hint = new QLabel(QStringLiteral("书源以服务端 /api/m/sources.json 为唯一来源，10 分钟 TTL。"), sbox);
    hint->setObjectName("hint");
    hint->setWordWrap(true);
    m_sourceList = new QListWidget(sbox);
    m_sourceList->setObjectName("sourceList");
    m_sourceList->setMinimumHeight(120);
    auto *bTool = new QPushButton(QStringLiteral("书源工具 · 测试 / 添加（只出不进）"), sbox);
    sbv->addWidget(hint);
    sbv->addWidget(bTool);
    sbv->addWidget(m_sourceList);
    v->addWidget(makePanel(QStringLiteral("书源"), sbox, w), 1);
    v->addStretch(0);
    scroll->setWidget(w);
    connect(bTool, &QPushButton::clicked, this, &MainWindow::openSourceTool);
    return scroll;
}

void MainWindow::buildSourceTool()
{
    if (m_toolDlg) return;
    m_toolDlg = new QDialog(this);
    m_toolDlg->setWindowTitle(QStringLiteral("书源工具 · 添加网络源 / 测试所有源"));
    m_toolDlg->resize(820, 620);

    auto *v = new QVBoxLayout(m_toolDlg);
    v->setContentsMargins(14, 14, 14, 14);
    v->setSpacing(8);

    auto *tip = new QLabel(QStringLiteral(
        "添加网络源：填一个远端书源 JSON 地址（http/https），引擎拉取后作为自建源导入；自建源只出不进，服务端同步不会覆盖。\n"
        "测试所有源：按搜索词并发跑全部书源的 search 规则（无搜索规则的源退化为探测域名可达），进度实时显示。"), m_toolDlg);
    tip->setWordWrap(true);
    v->addWidget(tip);

    auto *form = new QFormLayout();
    form->setContentsMargins(0, 0, 0, 0);
    m_toolNetUrl = new QLineEdit(m_toolDlg);
    m_toolNetUrl->setPlaceholderText(QStringLiteral("https://example.com/bookSources.json"));
    m_toolKey = new QLineEdit(QStringLiteral("斗破"), m_toolDlg);
    m_toolKey->setPlaceholderText(QStringLiteral("测试所有源用的搜索词"));
    m_toolSource = new QLineEdit(m_toolDlg);
    m_toolSource->setPlaceholderText(QStringLiteral("删除自建源时填其 bookSourceUrl"));
    form->addRow(QStringLiteral("网络源地址"), m_toolNetUrl);
    form->addRow(QStringLiteral("测试搜索词"), m_toolKey);
    form->addRow(QStringLiteral("自建源域名"), m_toolSource);
    v->addLayout(form);

    auto *btns = new QHBoxLayout();
    auto *bAddNet = new QPushButton(QStringLiteral("添加网络源"), m_toolDlg);
    auto *bTestAll = new QPushButton(QStringLiteral("测试所有源"), m_toolDlg);
    auto *bRemove = new QPushButton(QStringLiteral("删除自建源"), m_toolDlg);
    auto *bClose = new QPushButton(QStringLiteral("关闭"), m_toolDlg);
    btns->addWidget(bAddNet);
    btns->addWidget(bTestAll);
    btns->addWidget(bRemove);
    btns->addStretch(1);
    btns->addWidget(bClose);
    v->addLayout(btns);

    m_toolProgress = new QLabel(QStringLiteral("测试进度：未开始"), m_toolDlg);
    m_toolProgress->setObjectName("hint");
    v->addWidget(m_toolProgress);

    m_toolOut = new QPlainTextEdit(m_toolDlg);
    m_toolOut->setReadOnly(true);
    m_toolOut->setMinimumHeight(220);
    v->addWidget(m_toolOut, 1);

    connect(bAddNet, &QPushButton::clicked, this, [this]() {
        QString url = m_toolNetUrl->text().trimmed();
        if (url.isEmpty()) {
            m_toolOut->setPlainText(QStringLiteral("请先填网络源 JSON 地址"));
            return;
        }
        m_toolOut->setPlainText(QStringLiteral("正在拉取网络源：") + url);
        m_cl->addNetworkSource(url);
    });
    connect(bTestAll, &QPushButton::clicked, this, [this]() {
        QString key = m_toolKey->text().trimmed();
        if (key.isEmpty()) key = QStringLiteral("斗破");
        m_toolOut->setPlainText(QStringLiteral("已启动测试所有源，关键词「") + key + QStringLiteral("」…"));
        m_cl->testAllSources(key, 6);
    });
    connect(bRemove, &QPushButton::clicked, this, [this]() {
        QString url = m_toolSource->text().trimmed();
        if (url.isEmpty()) return;
        m_toolOut->setPlainText(QStringLiteral("删除自建源：") + url);
        m_cl->removeCustomSource(url);
    });
    connect(bClose, &QPushButton::clicked, m_toolDlg, &QDialog::hide);
}

void MainWindow::openSourceTool()
{
    buildSourceTool();
    m_toolDlg->show();
    m_toolDlg->raise();
    m_toolDlg->activateWindow();
}

void MainWindow::onSourceResult(const QJsonObject &res)
{
    if (!m_toolOut) return;
    QStringList lines;
    if (res.value("ok").toBool(false) || res.contains("added") || res.contains("removed")) {
        lines << QStringLiteral("结果：%1").arg(res.value("ok").toBool(false) ? "成功" : "失败");
        if (res.contains("added")) lines << QStringLiteral("新增 %1 条").arg(res.value("added").toInt());
        if (res.contains("removed")) lines << QStringLiteral("删除 %1 条").arg(res.value("removed").toInt());
        if (res.contains("count")) lines << QStringLiteral("当前书源 %1 条（自建 %2，覆盖服务端 %3）")
            .arg(res.value("count").toInt()).arg(res.value("customCount").toInt()).arg(res.value("shadowed").toInt());
        if (res.contains("error")) lines << QStringLiteral("错误：") + res.value("error").toString();
    } else {
        lines << QJsonDocument(res).toJson(QJsonDocument::Indented);
    }
    m_toolOut->setPlainText(lines.join('\n'));
    m_cl->probe();
}

QWidget *MainWindow::buildCenter()
{
    auto *w = new QWidget(this);
    auto *v = new QVBoxLayout(w);
    v->setContentsMargins(0, 0, 0, 0);
    v->setSpacing(12);

    auto *kpis = new QWidget(w);
    auto *kh = new QHBoxLayout(kpis);
    kh->setContentsMargins(0, 0, 0, 0);
    kh->setSpacing(12);
    m_kDone = new KpiCard(QStringLiteral("已完成任务"), QStringLiteral("队列 -- · 在途 --"), GREEN, kpis);
    m_kFail = new KpiCard(QStringLiteral("失败 / 跳过"), QStringLiteral("按服务端错误码回传"), RED, kpis);
    m_kRate = new KpiCard(QStringLiteral("实时吞吐"), QStringLiteral("任务 / 秒（30s 均）"), ACCENT, kpis);
    m_kLat = new KpiCard(QStringLiteral("平均耗时"), QStringLiteral("p95 --"), AMBER, kpis);
    kh->addWidget(m_kDone);
    kh->addWidget(m_kFail);
    kh->addWidget(m_kRate);
    kh->addWidget(m_kLat);
    v->addWidget(kpis);

    m_spark = new Sparkline(w);
    v->addWidget(m_spark, 1);

    auto *midRow = new QWidget(w);
    auto *mh = new QHBoxLayout(midRow);
    mh->setContentsMargins(0, 0, 0, 0);
    mh->setSpacing(12);
    m_bars = new TypeBars(midRow);
    m_gauge = new RingGauge(midRow);
    m_gauge->setFixedWidth(210);
    mh->addWidget(m_bars, 1);
    mh->addWidget(m_gauge);
    v->addWidget(midRow, 1);
    return w;
}

QWidget *MainWindow::buildRight()
{
    auto *w = new QWidget(this);
    w->setFixedWidth(430);
    auto *v = new QVBoxLayout(w);
    v->setContentsMargins(0, 0, 0, 0);
    v->setSpacing(12);

    m_devices = new QTableWidget(0, 5, w);
    m_devices->setObjectName("grid");
    m_devices->setHorizontalHeaderLabels({QStringLiteral("设备"), QStringLiteral("状态"),
                                          QStringLiteral("分数"), QStringLiteral("已处理"),
                                          QStringLiteral("在途")});
    m_devices->horizontalHeader()->setSectionResizeMode(0, QHeaderView::Stretch);
    m_devices->verticalHeader()->setVisible(false);
    m_devices->setEditTriggers(QAbstractItemView::NoEditTriggers);
    m_devices->setSelectionMode(QAbstractItemView::NoSelection);
    m_devices->setHorizontalScrollBarPolicy(Qt::ScrollBarAlwaysOff);
    m_devices->setFixedHeight(196);
    for (int c = 1; c < 5; ++c)
        m_devices->horizontalHeader()->setSectionResizeMode(c, QHeaderView::ResizeToContents);
    v->addWidget(makePanel(QStringLiteral("软总线设备"), m_devices, w));

    m_tasks = new QTableWidget(0, 5, w);
    m_tasks->setObjectName("grid");
    m_tasks->setHorizontalHeaderLabels({QStringLiteral("时间"), QStringLiteral("类型"),
                                        QStringLiteral("名称"), QStringLiteral("耗时"),
                                        QStringLiteral("结果")});
    m_tasks->horizontalHeader()->setSectionResizeMode(2, QHeaderView::Stretch);
    m_tasks->verticalHeader()->setVisible(false);
    m_tasks->setEditTriggers(QAbstractItemView::NoEditTriggers);
    m_tasks->setSelectionMode(QAbstractItemView::NoSelection);
    m_tasks->setHorizontalScrollBarPolicy(Qt::ScrollBarAlwaysOff);
    m_tasks->horizontalHeader()->setSectionResizeMode(0, QHeaderView::Fixed);
    m_tasks->horizontalHeader()->setSectionResizeMode(1, QHeaderView::Fixed);
    m_tasks->horizontalHeader()->setSectionResizeMode(3, QHeaderView::Fixed);
    m_tasks->horizontalHeader()->setSectionResizeMode(4, QHeaderView::Fixed);
    m_tasks->setColumnWidth(0, 64);
    m_tasks->setColumnWidth(1, 76);
    m_tasks->setColumnWidth(3, 70);
    m_tasks->setColumnWidth(4, 62);
    v->addWidget(makePanel(QStringLiteral("任务流"), m_tasks, w), 1);
    return w;
}

QWidget *MainWindow::buildLog()
{
    m_log = new QPlainTextEdit(this);
    m_log->setObjectName("logView");
    m_log->setReadOnly(true);
    m_log->setMaximumBlockCount(3000);
    m_log->setFixedHeight(132);
    QFont lf("Consolas");
    lf.setPointSize(9);
    m_log->setFont(lf);

    auto *panel = makePanel(QStringLiteral("引擎日志 / 事件流（/api/win/logs，1 秒轮询）"), m_log, this);
    return panel;
}

QWidget *MainWindow::buildFooter()
{
    auto *w = new QWidget(this);
    w->setObjectName("footer");
    w->setFixedHeight(42);
    auto *h = new QHBoxLayout(w);
    h->setContentsMargins(6, 0, 6, 0);
    m_footer = new QLabel(QStringLiteral("API http://127.0.0.1:8790 · 等待引擎…"), w);
    m_footer->setObjectName("footerText");
    h->addWidget(m_footer);
    h->addStretch(1);

    m_testType = new QComboBox(w);
    m_testType->addItems({"bookinfo", "toc", "content", "search"});
    m_testPayload = new QLineEdit(w);
    m_testPayload->setMinimumWidth(300);
    m_testPayload->setMinimumHeight(28);
    m_testPayload->setText(QStringLiteral("{}"));
    m_testPayload->setPlaceholderText(QStringLiteral("{\"source\":\"<书源域名>\",\"bookUrl\":\"<书页地址>\"}"));
    auto *bTest = new QPushButton(QStringLiteral("本地测试解析"), w);
    h->addWidget(new QLabel(QStringLiteral("测试"), w));
    h->addWidget(m_testType);
    h->addWidget(m_testPayload);
    h->addWidget(bTest);

    auto prefill = [this](const QString &t) {
        Q_UNUSED(t);
        m_testPayload->clear();
    };
    connect(m_testType, &QComboBox::currentTextChanged, this, prefill);

    connect(bTest, &QPushButton::clicked, this, [this]() {
        QJsonDocument doc = QJsonDocument::fromJson(m_testPayload->text().toUtf8());
        if (!doc.isObject()) {
            addLog("error", QStringLiteral("测试 payload 不是合法 JSON"), QDateTime::currentMSecsSinceEpoch());
            return;
        }
        addLog("info", QStringLiteral("发起本地测试：") + m_testType->currentText(),
               QDateTime::currentMSecsSinceEpoch());
        m_cl->runTest(m_testType->currentText(), doc.object());
    });
    return w;
}

void MainWindow::pushToggles()
{
    if (m_syncing) return; // 回显引擎状态时不回写，避免抖动
    m_toggles[0] = m_tre->isChecked();
    m_toggles[1] = m_toc->isChecked();
    m_toggles[2] = m_bridge->isChecked();
    QJsonObject t;
    t.insert("tre", m_toggles[0]);
    t.insert("toc", m_toggles[1]);
    t.insert("bridge", m_toggles[2]);
    t.insert("autoSource", m_toggles[3]);
    QJsonObject patch;
    patch.insert("toggles", t);
    m_cl->applyConfig(patch);
    addLog("info", QStringLiteral("开关更新：TRE=%1 TOC=%2 解析桥=%3")
                        .arg(m_toggles[0] ? "开" : "关", m_toggles[1] ? "开" : "关", m_toggles[2] ? "开" : "关"),
           QDateTime::currentMSecsSinceEpoch());
}

void MainWindow::applyServer()
{
    QJsonObject patch;
    if (!m_serverEdit->text().trimmed().isEmpty())
        patch.insert("server", m_serverEdit->text().trimmed());
    if (!m_tokenEdit->text().trimmed().isEmpty())
        patch.insert("token", m_tokenEdit->text().trimmed());
    patch.insert("workers", m_workers->value());
    patch.insert("cacheQuotaGB", m_quota->value());
    m_cl->applyConfig(patch);
    addLog("info", QStringLiteral("提交服务端配置：%1 worker=%2 缓存池=%3GB")
                        .arg(m_serverEdit->text().trimmed()).arg(m_workers->value()).arg(m_quota->value()),
           QDateTime::currentMSecsSinceEpoch());
}

void MainWindow::onEngineUp(bool up)
{
    m_chipDevice->setText(up ? QStringLiteral("设备 在线") : QStringLiteral("设备 离线"));
    m_chipDevice->setProperty("online", up);
    m_chipDevice->style()->unpolish(m_chipDevice);
    m_chipDevice->style()->polish(m_chipDevice);
}

void MainWindow::onState(const QJsonObject &s)
{
    QJsonObject eng = s.value("engine").toObject();
    QJsonObject cfg = s.value("config").toObject();
    QJsonObject stats = s.value("stats").toObject();
    QJsonObject src = s.value("sources").toObject();

    // 设备与版本
    QString devId = eng.value("deviceId").toString();
    m_chipDevice->setText(QStringLiteral("● 设备 ") + (devId.isEmpty() ? "--" : devId));
    m_chipDevice->setProperty("online", true);
    m_chipDevice->style()->unpolish(m_chipDevice);
    m_chipDevice->style()->polish(m_chipDevice);

    // 服务端
    bool serverOK = stats.value("serverOK").toBool(false);
    m_chipServer->setText((serverOK ? QStringLiteral("● 服务端 在线") : QStringLiteral("● 服务端 离线")));
    m_chipServer->setProperty("online", serverOK);
    m_chipServer->style()->unpolish(m_chipServer);
    m_chipServer->style()->polish(m_chipServer);
    if (!m_serverEdit->hasFocus() && !m_serverEdit->isModified())
        m_serverEdit->setText(cfg.value("server").toString());
    if (m_workers->value() != cfg.value("workers").toInt(3) && !m_workers->hasFocus())
        m_workers->setValue(cfg.value("workers").toInt(3));
    int quota = cfg.value("cacheQuotaGB").toInt(32);
    if (m_quota && m_quota->value() != quota && !m_quota->hasFocus())
        m_quota->setValue(quota);

    // 运行时长
    m_uptime->setText(QStringLiteral("运行 ") + fmtDuration((qint64)stats.value("uptimeSec").toDouble()));

    // 开关回显
    QJsonObject tg = cfg.value("toggles").toObject();
    m_toggles[0] = tg.value("tre").toBool(true);
    m_toggles[1] = tg.value("toc").toBool(true);
    m_toggles[2] = tg.value("bridge").toBool(true);
    m_toggles[3] = tg.value("autoSource").toBool(true);
    m_syncing = true;
    m_tre->setCheckedSilently(m_toggles[0]);
    m_toc->setCheckedSilently(m_toggles[1]);
    m_bridge->setCheckedSilently(m_toggles[2]);
    m_syncing = false;

    // KPI
    int done = stats.value("done").toInt();
    int failed = stats.value("failed").toInt();
    int queue = stats.value("queue").toInt();
    int inflight = stats.value("inflight").toInt();
    m_kDone->setValue(QString::number(done));
    m_kDone->setSub(QStringLiteral("队列 %1 · 在途 %2").arg(queue).arg(inflight));
    m_kFail->setValue(QString::number(failed + stats.value("skipped").toInt()));
    m_kFail->setSub(QStringLiteral("错误回传 %1 次").arg(stats.value("pollErrors").toInt()));
    double rate = stats.value("rate1m").toDouble();
    m_kRate->setValue(QString::number(rate, 'f', 2));
    m_kRate->setSub(QStringLiteral("服务端积压 %1").arg(stats.value("serverPending").toInt()));
    qint64 avg = (qint64)stats.value("avgMS").toDouble();
    m_kLat->setValue(QString::number(avg) + " ms");
    m_kLat->setSub(QStringLiteral("p95 %1 ms").arg((qint64)stats.value("p95MS").toDouble()));

    m_gauge->setValue(stats.value("successRate").toDouble());

    // 曲线
    QVector<TickSample> ticks;
    for (const QJsonValue &v : stats.value("timeline").toArray()) {
        QJsonObject o = v.toObject();
        TickSample t;
        t.done = o.value("done").toInt();
        t.fail = o.value("fail").toInt();
        t.queue = o.value("q").toInt();
        t.inflight = o.value("in").toInt();
        ticks.push_back(t);
    }
    m_spark->setSamples(ticks);

    // 类型分布
    QVector<QPair<QString, int>> types;
    QJsonObject byType = stats.value("byType").toObject();
    for (auto it = byType.begin(); it != byType.end(); ++it)
        types.push_back({it.key(), it.value().toInt()});
    std::sort(types.begin(), types.end(), [](const auto &a, const auto &b) { return a.second > b.second; });
    if (types.size() > 6) types = types.mid(0, 6);
    m_bars->setData(types);

    // 设备表
    QJsonArray devices = stats.value("devices").toArray();
    m_devices->setRowCount(devices.size());
    for (int i = 0; i < devices.size(); ++i) {
        QJsonObject d = devices.at(i).toObject();
        QString name = d.value("name").toString();
        if (name.isEmpty()) name = d.value("id").toString();
        m_devices->setItem(i, 0, new QTableWidgetItem(name));
        auto *st = new QTableWidgetItem(d.value("online").toBool() ? QStringLiteral("在线") : QStringLiteral("离线"));
        st->setForeground(d.value("online").toBool() ? GREEN : QColor(120, 130, 150));
        m_devices->setItem(i, 1, st);
        QJsonValue sc = d.value("score");
        m_devices->setItem(i, 2, new QTableWidgetItem(sc.isDouble() ? QString::number(sc.toDouble(), 'f', 0) : QStringLiteral("--")));
        QJsonValue hd = d.value("handled");
        m_devices->setItem(i, 3, new QTableWidgetItem(hd.isDouble() ? QString::number(hd.toDouble(), 'f', 0) : QStringLiteral("--")));
        QJsonValue inf = d.value("inflight");
        m_devices->setItem(i, 4, new QTableWidgetItem(inf.isDouble() ? QString::number(inf.toDouble(), 'f', 0) : QStringLiteral("--")));
    }

    // 任务流
    QJsonArray events = stats.value("events").toArray();
    m_tasks->setRowCount(events.size());
    for (int i = 0; i < events.size(); ++i) {
        QJsonObject ev = events.at(events.size() - 1 - i).toObject();
        qint64 at = (qint64)ev.value("at").toDouble();
        QString ts = QDateTime::fromMSecsSinceEpoch(at).toString("HH:mm:ss");
        m_tasks->setItem(i, 0, new QTableWidgetItem(ts));
        m_tasks->setItem(i, 1, new QTableWidgetItem(ev.value("type").toString()));
        m_tasks->setItem(i, 2, new QTableWidgetItem(ev.value("name").toString()));
        m_tasks->setItem(i, 3, new QTableWidgetItem(QString::number((qint64)ev.value("ms").toDouble()) + " ms"));
        bool ok = ev.value("ok").toBool();
        QString note = ev.value("note").toString();
        static const QHash<QString, QString> kNotes = {
            {"io", "网络失败"}, {"timeout", "超时"}, {"corrupt", "数据损坏"},
            {"no-source", "缺书源"}, {"http", "HTTP 错误"}, {"parse", "规则解析失败"},
            {"rule", "规则未命中"}, {"empty", "结果为空"}
        };
        QString label = ok ? QStringLiteral("成功") : (QStringLiteral("失败") +
                                (note.isEmpty() ? QString() : QStringLiteral("·") + kNotes.value(note, note)));
        auto *r = new QTableWidgetItem(label);
        r->setForeground(ok ? GREEN : RED);
        m_tasks->setItem(i, 4, r);
    }

    // 书源
    int count = src.value("count").toInt();
    qint64 syncedAt = (qint64)src.value("syncedAt").toDouble();
    QString when = syncedAt > 0 ? QDateTime::fromMSecsSinceEpoch(syncedAt).toString("HH:mm") : "--";
    m_chipSource->setText(QStringLiteral("书源 %1 条").arg(count));
    QJsonArray items = src.value("items").toArray();
    // 只在条数或同步时间变化时重建列表，避免每秒重刷上千行
    if (count != m_srcCountShown || syncedAt != m_srcSyncShown) {
        m_srcCountShown = count;
        m_srcSyncShown = syncedAt;
        m_sourceList->clear();
        if (items.isEmpty()) {
            auto *it = new QListWidgetItem(QStringLiteral("（暂无书源 · 点右上「同步书源」从服务端 /api/m/sources.json 拉取）"));
            it->setForeground(QColor(94, 108, 132));
            m_sourceList->addItem(it);
        }
        for (const QJsonValue &v : items) {
            QJsonObject o = v.toObject();
            QString rules;
            for (const QJsonValue &r : o.value("rules").toArray()) rules += r.toString() + " ";
            m_sourceList->addItem(QStringLiteral("%1  ·  %2  [%3]")
                                      .arg(o.value("name").toString(), o.value("group").toString(), rules.trimmed()));
        }
    }

    m_footer->setText(QStringLiteral("API http://127.0.0.1:8790/api/win/state · 引擎 %1 · 设备 %2 · 书源 %3 条（%4 同步）· 缓存 %5 MB / 余 %6 MB")
                          .arg(eng.value("version").toString(), devId)
                          .arg(count).arg(when)
                          .arg(eng.value("cacheUsedMB").toInt()).arg(eng.value("cacheFreeMB").toInt()));
    // 基准/整本缓存态势写进顶栏运行标签，避免再加控件挤占布局
    QJsonObject bench = s.value("bench").toObject();
    QJsonObject cacheObj = s.value("cache").toObject().value("nb").toObject();
    QString uptime = QStringLiteral("运行 ") + fmtDuration((qint64)stats.value("uptimeSec").toDouble());
    if (bench.contains("single")) {
        uptime += QStringLiteral(" · 基准 %1分 %2x · GMP%3/W%4")
                      .arg((qint64)(bench.value("multi").toDouble() / 1e6))
                      .arg(bench.value("speedup").toDouble(), 0, 'f', 1)
                      .arg(bench.value("gomaxprocs").toInt())
                      .arg(bench.value("workers").toInt());
    }
    if (cacheObj.contains("count")) {
        uptime += QStringLiteral(" · .nb %1本 %2/%3GB")
                      .arg(cacheObj.value("count").toInt())
                      .arg(cacheObj.value("bytes").toDouble() / 1073741824.0, 0, 'f', 2)
                      .arg(cacheObj.value("quotaGB").toInt());
        double partBytes = cacheObj.value("partBytes").toDouble();
        if (partBytes > 0)
            uptime += QStringLiteral(" · 断点 %1MB/%2册")
                          .arg(partBytes / 1048576.0, 0, 'f', 1)
                          .arg(cacheObj.value("partCount").toInt());
    }
    QJsonObject crt = s.value("cache").toObject().value("runtime").toObject();
    int fullTotal = crt.value("fullTotal").toInt();
    if (crt.value("busy").toBool() && fullTotal > 0) {
        int done = crt.value("fullDone").toInt();
        uptime += QStringLiteral(" · 整本 %1/%2%3")
                      .arg(done).arg(fullTotal)
                      .arg(done > 0 ? QStringLiteral(" %1%").arg(done * 100 / fullTotal) : QString());
    }
    m_uptime->setText(uptime);

    // 测试所有源：进度与最近结果回显到书源工具对话框
    if (m_toolProgress && m_toolDlg && m_toolDlg->isVisible()) {
        QJsonObject t = s.value("sourceTest").toObject();
        int total = t.value("total").toInt();
        if (total > 0) {
            int done = t.value("done").toInt();
            int ok = t.value("ok").toInt();
            int fail = t.value("fail").toInt();
            int skip = t.value("skip").toInt();
            bool running = t.value("running").toBool();
            QString key = t.value("key").toString();
            m_toolProgress->setText(QStringLiteral("测试所有源 · %1 · %2/%3（通过 %4 / 失败 %5 / 跳过 %6）· 关键词「%7」")
                                        .arg(running ? QStringLiteral("进行中") : QStringLiteral("已结束"))
                                        .arg(done).arg(total).arg(ok).arg(fail).arg(skip).arg(key));
            QStringList recent;
            QJsonArray last = t.value("last").toArray();
            int start = qMax(0, last.size() - 8);
            for (int i = last.size() - 1; i >= start; --i) {
                QJsonObject o = last.at(i).toObject();
                recent << QStringLiteral("%1  %2  %3ms  %4")
                              .arg(o.value("skip").toBool() ? QStringLiteral("–")
                                                           : (o.value("ok").toBool() ? QStringLiteral("✓") : QStringLiteral("✗")))
                              .arg(o.value("name").toString().isEmpty() ? o.value("url").toString()
                                                                        : o.value("name").toString())
                              .arg((qint64)o.value("ms").toDouble())
                              .arg(o.value("detail").toString());
            }
            if (!recent.isEmpty()) m_toolOut->setPlainText(recent.join('\n'));
        }
    }
}

void MainWindow::onLogs(const QJsonArray &lines)
{
    for (const QJsonValue &v : lines) {
        QJsonObject o = v.toObject();
        addLog(o.value("level").toString(), o.value("msg").toString(), (qint64)o.value("at").toDouble());
    }
}

void MainWindow::onNotice(const QString &text, bool isError)
{
    addLog(isError ? "error" : "info", text, QDateTime::currentMSecsSinceEpoch());
}

void MainWindow::addLog(const QString &level, const QString &msg, qint64 atMs)
{
    if (!m_log) return;
    QColor c(150, 162, 184);
    if (level == "debug") c = QColor(110, 122, 142);
    else if (level == "info") c = QColor(196, 208, 224);
    else if (level == "warn") c = AMBER;
    else if (level == "error") c = RED;

    QString ts = QDateTime::fromMSecsSinceEpoch(atMs).toString("HH:mm:ss");
    QTextCharFormat fmt;
    fmt.setForeground(c);
    QTextCursor cur(m_log->document());
    cur.movePosition(QTextCursor::End);
    cur.insertText(QStringLiteral("[%1] %2\n").arg(ts, msg), fmt);
    m_log->verticalScrollBar()->setValue(m_log->verticalScrollBar()->maximum());
}
