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
#include <QProgressBar>
#include <QGroupBox>
#include <QDesktopServices>
#include <QUrl>
#include <QSysInfo>
#include <QShortcut>
#include <QKeySequence>
#include <QFileDialog>
#include <QPixmap>
#include <QFile>
#include <QFontDatabase>
#include <QTimer>
#include <QMessageBox>
#include <QApplication>
#include <QScreen>
#include <QGuiApplication>
#include <algorithm>
#include <iterator>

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
    // 高 DPI 下 1560 逻辑宽可能超过屏幕物理宽度，窗口跑到屏幕外会把左栏裁掉，
    // 所以初始尺寸按可用屏幕区域收敛，窗口跑到屏幕外时再拉回来。
    const QRect avail = screen() ? screen()->availableGeometry() : QRect(0, 0, 1560, 980);
    const int winW = qMin(1470, avail.width() - 32);
    const int winH = qMin(900, avail.height() - 32);
    resize(qMax(1180, winW), qMax(720, winH));
    setMinimumSize(qMin(1180, avail.width()), qMin(700, avail.height()));
    // 首次显示后再矫正一次：高 DPI 下 resize 可能被 DWM 放大，窗口会越出屏幕左侧
    QTimer::singleShot(0, this, [this]() {
        auto *s = screen();
        if (!s) return;
        const QRect a = s->availableGeometry();
        const int w = qMin(width(), a.width() - 16);
        const int h = qMin(height(), a.height() - 16);
        setGeometry(a.x() + (a.width() - w) / 2, a.y() + (a.height() - h) / 2, w, h);
    });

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
    connect(m_cl, &EngineClient::nbListReady, this, &MainWindow::onNbList);

    connect(m_toc, &QAbstractButton::toggled, this, &MainWindow::pushToggles);
    connect(m_tre, &QAbstractButton::toggled, this, &MainWindow::pushToggles);
    connect(m_bridge, &QAbstractButton::toggled, this, &MainWindow::pushToggles);

    addLog("info", QStringLiteral("大屏启动，准备拉起解析引擎…"), QDateTime::currentMSecsSinceEpoch());
    QTimer::singleShot(200, this, [this]() { m_cl->startEngine(); });

    // F11 全屏 / 取消全屏（默认全屏启动）
    auto *fs = new QShortcut(QKeySequence(Qt::Key_F11), this);
    connect(fs, &QShortcut::activated, this, [this]() {
        if (isFullScreen()) showNormal(); else showFullScreen();
    });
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

    auto *bProbe = new QPushButton(QStringLiteral("测试连接"), w);
    auto *bRestart = new QPushButton(QStringLiteral("重启引擎"), w);
    bRestart->setObjectName("danger");
    auto *bSet = new QPushButton(QStringLiteral("设置"), w);
    bSet->setObjectName("primary");
    h->addWidget(bProbe);
    h->addWidget(bRestart);
    h->addWidget(bSet);

    connect(bProbe, &QPushButton::clicked, this, [this]() { m_cl->probe(); });
    connect(bRestart, &QPushButton::clicked, this, [this]() {
        addLog("warn", QStringLiteral("手动重启引擎"), QDateTime::currentMSecsSinceEpoch());
        m_cl->restartEngine();
    });
    connect(bSet, &QPushButton::clicked, this, &MainWindow::openSettings);
    return w;
}

QWidget *MainWindow::buildLeft()
{
    // 左栏整体放进滚动区：窗口高度不足时不压扁进度行
    auto *scroll = new QScrollArea(this);
    scroll->setObjectName("leftScroll");
    scroll->setWidgetResizable(true);
    scroll->setFrameShape(QFrame::NoFrame);
    // 左栏宽度弹性：窗口宽时 360，窄时收缩到 316，避免卡片被横向裁掉
    scroll->setMinimumWidth(316);
    scroll->setMaximumWidth(360);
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

    // 墓碑：已删书黑名单 + 定时巡逻。服务端 POST /api/m/books 的本地书分支不查墓碑，
    // 删掉会被手机客户端整批推回；这一层在 Windows 端把回灌压掉。
    auto *tsBody = new QWidget(w);
    auto *tv = new QVBoxLayout(tsBody);
    tv->setContentsMargins(0, 0, 0, 0);
    tv->setSpacing(6);
    m_tsSwitch = new ToggleSwitch(QStringLiteral("墓碑巡逻"),
                                  QStringLiteral("命中黑名单 → 立刻在服务端书架再删一次"), RED, tsBody);
    m_tsSwitch->setCheckedSilently(true);
    connect(m_tsSwitch, &ToggleSwitch::toggled, this, [this](bool on) {
        if (m_tsSyncing) return;
        m_cl->tombstoneAction(on ? QStringLiteral("enable") : QStringLiteral("disable"));
    });
    m_tsMeta = new QLabel(QStringLiteral("-- 条 · 每 60 秒巡逻"), tsBody);
    m_tsMeta->setObjectName("hint");
    m_tsMeta->setWordWrap(true);
    m_tsStat = new QLabel(QStringLiteral("上次巡逻 -- · 累计拦截 -- 次"), tsBody);
    m_tsStat->setObjectName("hint");
    m_tsStat->setWordWrap(true);
    m_tsHit = new QLabel(QStringLiteral("最近拦截：--"), tsBody);
    m_tsHit->setObjectName("hint");
    m_tsHit->setWordWrap(true);
    auto *tsBtn = new QPushButton(QStringLiteral("立即巡逻"), tsBody);
    connect(tsBtn, &QPushButton::clicked, this, [this]() {
        m_cl->tombstoneAction(QStringLiteral("patrol"));
    });
    auto *tsRow = new QHBoxLayout();
    tsRow->setContentsMargins(0, 0, 0, 0);
    tsRow->addWidget(tsBtn);
    tsRow->addStretch(1);
    tv->addWidget(m_tsSwitch);
    tv->addWidget(m_tsMeta);
    tv->addWidget(m_tsStat);
    tv->addWidget(m_tsHit);
    tv->addLayout(tsRow);
    v->addWidget(makePanel(QStringLiteral("墓碑 · 已删书巡逻"), tsBody, w));

    // 整本缓存下载进度：每本书一行 + 进度条
    auto *nbBody = new QWidget(w);
    m_nbRows = new QVBoxLayout(nbBody);
    m_nbRows->setContentsMargins(0, 0, 0, 0);
    m_nbRows->setSpacing(6);
    m_nbEmpty = new QLabel(QStringLiteral("暂无整本抓取任务（服务端下发 TOC 后自动开抓）"), nbBody);
    m_nbEmpty->setObjectName("hint");
    m_nbEmpty->setWordWrap(true);
    m_nbRows->addWidget(m_nbEmpty);
    m_nbRows->addStretch(0);
    v->addWidget(makePanel(QStringLiteral("整本缓存 · 下载进度"), nbBody, w), 1);

    // md 转换 / 上传进度：每本书一行 + 进度条
    auto *mdBody = new QWidget(w);
    m_mdRows = new QVBoxLayout(mdBody);
    m_mdRows->setContentsMargins(0, 0, 0, 0);
    m_mdRows->setSpacing(6);
    m_mdEmpty = new QLabel(QStringLiteral("暂无 md 转换任务（底栏「整本 → md 上传」发起）"), mdBody);
    m_mdEmpty->setObjectName("hint");
    m_mdEmpty->setWordWrap(true);
    m_mdRows->addWidget(m_mdEmpty);
    m_mdRows->addStretch(0);
    v->addWidget(makePanel(QStringLiteral("md 转换 · 上传进度"), mdBody, w), 1);

    v->addStretch(0);
    scroll->setWidget(w);
    return scroll;
}

// 逐本进度条：progress 数组（kind/name/done/total/percent/status/note）
void MainWindow::syncProgress(const QJsonArray &progress)
{
    if (!m_nbRows || !m_mdRows) return;

    struct Item { QString key, kind, name, note, status; int done = 0, total = 0, percent = 0; };
    QVector<Item> nbItems, mdItems;
    for (const QJsonValue &vv : progress) {
        QJsonObject o = vv.toObject();
        Item it;
        it.key = o.value("key").toString() + QStringLiteral("|") + o.value("kind").toString();
        it.kind = o.value("kind").toString();
        it.name = o.value("name").toString();
        if (it.name.isEmpty()) it.name = o.value("key").toString();
        it.status = o.value("status").toString();
        it.done = o.value("done").toInt();
        it.total = o.value("total").toInt();
        it.percent = o.value("percent").toInt();
        it.note = o.value("note").toString();
        (it.kind == QLatin1String("md") ? mdItems : nbItems).push_back(it);
    }

    auto ensureRow = [this](const Item &it) -> ProgRow {
        ProgRow &r = m_rows[it.key];
        if (r.w) return r;
        r.w = new QWidget(this);
        r.w->setObjectName("progRow");
        auto *grid = new QVBoxLayout(r.w);
        grid->setContentsMargins(8, 6, 8, 6);
        grid->setSpacing(3);
        auto *top = new QHBoxLayout();
        top->setContentsMargins(0, 0, 0, 0);
        r.name = new QLabel(r.w);
        r.name->setObjectName("progName");
        r.name->setTextInteractionFlags(Qt::TextSelectableByMouse);
        r.pct = new QLabel(r.w);
        r.pct->setObjectName("progPct");
        r.pct->setAlignment(Qt::AlignRight | Qt::AlignVCenter);
        r.pct->setMinimumWidth(74);
        top->addWidget(r.name, 1);
        top->addWidget(r.pct);
        grid->addLayout(top);
        r.bar = new QProgressBar(r.w);
        r.bar->setRange(0, 100);
        r.bar->setTextVisible(false);
        r.bar->setFixedHeight(8);
        grid->addWidget(r.bar);
        r.note = new QLabel(r.w);
        r.note->setObjectName("progNote");
        r.note->setWordWrap(true);
        grid->addWidget(r.note);
        return r;
    };

    auto layoutFor = [this](const Item &it) -> QVBoxLayout * {
        return it.kind == QLatin1String("md") ? m_mdRows : m_nbRows;
    };
    Q_UNUSED(layoutFor);

    // 先建/更新所有行
    QMap<QString, bool> alive;
    for (const Item &it : nbItems) alive.insert(it.key, true);
    for (const Item &it : mdItems) alive.insert(it.key, true);
    for (auto it = m_rows.begin(); it != m_rows.end(); ++it) {
        if (alive.contains(it.key())) continue;
        if (it->w) { it->w->setParent(nullptr); it->w->deleteLater(); }
    }
    for (auto it = m_rows.begin(); it != m_rows.end();) {
        it = alive.contains(it.key()) ? std::next(it) : m_rows.erase(it);
    }

    auto fill = [&](const QVector<Item> &items, QVBoxLayout *slot, QLabel *empty) {
        for (const Item &it : items) {
            ProgRow r = ensureRow(it);
            // 始终排在 stretch 之前（从上往下堆），跨面板切换时也自动换父
            slot->insertWidget(qMax(0, slot->count() - 1), r.w);
            r.name->setText(it.name);
            r.bar->setValue(it.status == QLatin1String("done") ? 100 : it.percent);
            QString phase;
            if (it.status == QLatin1String("done")) phase = QStringLiteral("完成");
            else if (it.status == QLatin1String("fail")) phase = QStringLiteral("失败");
            else if (it.status == QLatin1String("skip")) phase = QStringLiteral("跳过");
            else phase = QStringLiteral("进行中");
            QString pctText = it.total > 0
                ? QStringLiteral("%1/%2 章 · %3%").arg(it.done).arg(it.total).arg(it.percent)
                : QStringLiteral("%1").arg(phase);
            if (it.status != QLatin1String("running") && it.total > 0)
                pctText = QStringLiteral("%1 · %2").arg(phase, pctText);
            r.pct->setText(pctText);
            QString note = it.note;
            if (note.isEmpty()) note = phase;
            r.note->setText(note);
            QString color = it.status == QLatin1String("fail") ? "danger"
                          : it.status == QLatin1String("skip") ? "warn"
                          : it.status == QLatin1String("done") ? "ok" : "run";
            r.bar->setProperty("state", color);
            r.bar->style()->unpolish(r.bar);
            r.bar->style()->polish(r.bar);
        }
        empty->setVisible(items.isEmpty());
        // 空提示置于第一位
        if (items.isEmpty() && slot->indexOf(empty) < 0) slot->insertWidget(0, empty);
    };
    fill(nbItems, m_nbRows, m_nbEmpty);
    fill(mdItems, m_mdRows, m_mdEmpty);
}

QString MainWindow::serviceBase() const
{
    QString s = m_lastServer.trimmed();
    if (s.isEmpty() && m_setServer) s = m_setServer->text().trimmed();
    while (s.endsWith('/')) s.chop(1);
    return s;
}

// 墓碑面板刷新：条目数 / 巡逻间隔 / 上次巡逻 / 累计拦截 / 最近一次命中
void MainWindow::syncTombstone(const QJsonObject &t)
{
    if (!m_tsMeta || t.isEmpty()) return;
    const int count = t.value("count").toInt();
    const int sec = t.value("intervalSec").toInt(60);
    const bool on = t.value("enabled").toBool(true);

    QString meta = QStringLiteral("%1 条黑名单 · 每 %2 秒巡逻").arg(count).arg(sec);
    if (!on) meta += QStringLiteral(" · 已暂停");
    m_tsMeta->setText(meta);

    if (m_tsSwitch && m_tsSwitch->isChecked() != on) {
        m_tsSyncing = true;
        m_tsSwitch->setCheckedSilently(on);
        m_tsSyncing = false;
    }

    const qint64 lastRun = (qint64)t.value("lastRun").toDouble();
    const QString last = lastRun > 0
        ? QDateTime::fromMSecsSinceEpoch(lastRun).toString(QStringLiteral("HH:mm:ss"))
        : QStringLiteral("--");
    m_tsStat->setText(QStringLiteral("上次巡逻 %1 · 累计拦截 %2 次（%3 轮）")
                          .arg(last).arg(t.value("hits").toInt()).arg(t.value("rounds").toInt()));

    const QString err = t.value("lastError").toString();
    const QString hit = t.value("lastHit").toString();
    if (!err.isEmpty()) m_tsHit->setText(QStringLiteral("异常：%1").arg(err));
    else if (!hit.isEmpty()) m_tsHit->setText(QStringLiteral("最近拦截：%1").arg(hit));
    else m_tsHit->setText(QStringLiteral("最近拦截：无（书架干净）"));
}

void MainWindow::openServicePage(const QString &hash){
    const QString base = serviceBase();
    if (base.isEmpty()) {
        addLog("warn", QStringLiteral("未配置接入地址，无法打开服务端页面"), QDateTime::currentMSecsSinceEpoch());
        return;
    }
    QDesktopServices::openUrl(QUrl(base + "/" + hash));
    addLog("info", QStringLiteral("打开服务端页面：%1/%2").arg(base, hash), QDateTime::currentMSecsSinceEpoch());
}

// 导入本地文件：选 JSON → 读文本 → 交引擎写库（sources / replace / feeds）
void MainWindow::importLocalFile(const QString &kind)
{
    QString title;
    if (kind == QLatin1String("sources"))
        title = QStringLiteral("选择书源 JSON（Legado 书源数组）");
    else if (kind == QLatin1String("replace"))
        title = QStringLiteral("选择净化规则 JSON（exportReplaceRule 数组）");
    else
        title = QStringLiteral("选择订阅 JSON（数组）");

    const QString path = QFileDialog::getOpenFileName(m_setDlg, title, QString(),
                                                     QStringLiteral("JSON 文件 (*.json);;所有文件 (*)"));
    if (path.isEmpty()) return;
    QFile f(path);
    if (!f.open(QIODevice::ReadOnly)) {
        addLog("error", QStringLiteral("读取失败：%1（%2）").arg(path, f.errorString()),
               QDateTime::currentMSecsSinceEpoch());
        return;
    }
    const QByteArray raw = f.readAll();
    f.close();
    if (raw.trimmed().isEmpty()) {
        addLog("error", QStringLiteral("文件为空：") + path, QDateTime::currentMSecsSinceEpoch());
        return;
    }
    addLog("info", QStringLiteral("导入 %1：%2（%3 KB）").arg(kind, path).arg(raw.size() / 1024),
           QDateTime::currentMSecsSinceEpoch());
    m_cl->importLocalFile(kind, QString::fromUtf8(raw));
}

void MainWindow::buildSettings()
{
    if (m_setDlg) return;
    m_setDlg = new QDialog(this);
    m_setDlg->setWindowTitle(QStringLiteral("设置"));
    m_setDlg->resize(820, 690);
    auto *outerS = new QVBoxLayout(m_setDlg);
    outerS->setContentsMargins(12, 10, 12, 10);
    outerS->setSpacing(8);
    auto *scroll = new QScrollArea(m_setDlg);
    scroll->setWidgetResizable(true);
    scroll->setFrameShape(QFrame::NoFrame);
    scroll->setHorizontalScrollBarPolicy(Qt::ScrollBarAlwaysOff);
    auto *body = new QWidget(scroll);
    auto *v = new QVBoxLayout(body);
    v->setContentsMargins(6, 4, 6, 4);
    v->setSpacing(10);

    auto *tip = new QLabel(QStringLiteral(
        "接入地址、访问令牌、缓存与线程、内容管理全部收在这里；首次启动会自动弹出本窗口。\n"
        "服务端 4.0.3 起 /api 统一门禁：令牌没填，顶栏会显示「服务端 需令牌」，任务领取与 md 上传都会 401。"),
        m_setDlg);
    tip->setObjectName("hint");
    tip->setWordWrap(true);
    v->addWidget(tip);

    // ---- 缓存与空间 ----
    auto *gCache = new QGroupBox(QStringLiteral("缓存与空间"), m_setDlg);
    auto *gl = new QVBoxLayout(gCache);
    gl->setSpacing(6);
    auto *fl = new QFormLayout();
    fl->setContentsMargins(0, 0, 0, 0);
    m_setNbCount = new QLabel(QStringLiteral("--"), gCache);
    m_setNbCount->setWordWrap(true);
    m_setMdCount = new QLabel(QStringLiteral("--"), gCache);
    m_setMdCount->setWordWrap(true);
    m_setVersion = new QLabel(QStringLiteral("--"), gCache);
    m_setVersion->setWordWrap(true);
    fl->addRow(QStringLiteral("nb 整本缓存数量"), m_setNbCount);
    fl->addRow(QStringLiteral("md 转换产物数量"), m_setMdCount);
    fl->addRow(QStringLiteral("引擎 / 界面版本"), m_setVersion);
    gl->addLayout(fl);
    m_setSpaceBar = new QProgressBar(gCache);
    m_setSpaceBar->setRange(0, 100);
    m_setSpaceBar->setValue(0);
    m_setSpaceBar->setTextVisible(false);
    m_setSpaceBar->setFixedHeight(10);
    m_setSpace = new QLabel(QStringLiteral("缓存目录占用 --"), gCache);
    m_setSpace->setWordWrap(true);
    m_setSpace->setObjectName("hint");
    gl->addWidget(m_setSpaceBar);
    gl->addWidget(m_setSpace);
    v->addWidget(gCache);

    // ---- 接入 ----
    auto *gIn = new QGroupBox(QStringLiteral("服务端接入"), m_setDlg);
    auto *il = new QFormLayout(gIn);
    il->setContentsMargins(0, 0, 0, 0);
    m_setServer = new QLineEdit(gIn);
    m_setServer->setPlaceholderText(QStringLiteral("http://<服务器地址>:<端口>"));
    m_setServer->setMinimumHeight(30);
    m_setToken = new QLineEdit(gIn);
    m_setToken->setEchoMode(QLineEdit::Password);
    m_setToken->setPlaceholderText(QStringLiteral("已设置则留空不改；首次配置必填"));
    m_setToken->setMinimumHeight(30);
    m_setTokenState = new QLabel(QStringLiteral("--"), gIn);
    m_setTokenState->setObjectName("hint");
    il->addRow(QStringLiteral("接入地址"), m_setServer);
    il->addRow(QStringLiteral("访问令牌（X-Api-Token）"), m_setToken);
    il->addRow(QStringLiteral("令牌状态"), m_setTokenState);
    v->addWidget(gIn);

    // ---- 运行参数 ----
    auto *gRun = new QGroupBox(QStringLiteral("运行参数"), m_setDlg);
    auto *rl = new QFormLayout(gRun);
    rl->setContentsMargins(0, 0, 0, 0);
    m_setWorkers = new QSpinBox(gRun);
    m_setWorkers->setRange(1, 16);
    m_setWorkers->setValue(3);
    m_setWorkers->setMinimumHeight(30);
    m_setQuota = new QSpinBox(gRun);
    m_setQuota->setRange(1, 512);
    m_setQuota->setValue(32);
    m_setQuota->setSuffix(QStringLiteral(" GB"));
    m_setQuota->setMinimumHeight(30);
    rl->addRow(QStringLiteral("线程数（并发 worker）"), m_setWorkers);
    rl->addRow(QStringLiteral("缓存区大小"), m_setQuota);
    v->addWidget(gRun);

    // ---- 更新与内容管理 ----
    auto *gOps = new QGroupBox(QStringLiteral("更新与内容管理"), m_setDlg);
    auto *gol = new QGridLayout(gOps);
    gol->setContentsMargins(0, 0, 0, 0);
    gol->setSpacing(8);

    auto *bWebview = new QPushButton(QStringLiteral("内置 WebView 更新"), gOps);
    bWebview->setToolTip(QStringLiteral("当前大屏为纯 Qt 构建，未打包 WebEngine；点此打开 Qt 官方下载页获取最新组件"));
    auto *bEngine = new QPushButton(QStringLiteral("内置引擎更新"), gOps);
    bEngine->setToolTip(QStringLiteral("打开 GitHub Releases 检查 FnParse / Read-Proxy 最新版本"));
    auto *bSources = new QPushButton(QStringLiteral("导入书源文件"), gOps);
    bSources->setToolTip(QStringLiteral("选择 Legado 书源 JSON（数组），作为自建源导入本地，服务端同步不会覆盖"));
    auto *bSyncSrc = new QPushButton(QStringLiteral("同步书源"), gOps);
    bSyncSrc->setToolTip(QStringLiteral("从服务端 /api/m/sources.json 拉一次，写入本机 sources.json"));
    auto *bTool = new QPushButton(QStringLiteral("书源工具"), gOps);
    bTool->setToolTip(QStringLiteral("添加网络源 / 测试所有源 / 删除自建源"));

    auto *bPurify = new QPushButton(QStringLiteral("导入净化规则"), gOps);
    bPurify->setToolTip(QStringLiteral("选择 Legado exportReplaceRule.json（数组），写入本地 replace.json 并立即生效"));
    auto *bPurifyClear = new QPushButton(QStringLiteral("清空净化规则"), gOps);
    auto *bFeed = new QPushButton(QStringLiteral("导入订阅"), gOps);
    bFeed->setToolTip(QStringLiteral("选择订阅 JSON（数组），写入本地 subscriptions.json"));
    auto *bFeedClear = new QPushButton(QStringLiteral("清空订阅"), gOps);

    m_setSrcInfo = new QLabel(QStringLiteral("书源：--"), gOps);
    m_setSrcInfo->setObjectName("hint");
    m_setSrcInfo->setWordWrap(true);
    m_setRuleInfo = new QLabel(QStringLiteral("净化规则：--"), gOps);
    m_setRuleInfo->setObjectName("hint");
    m_setRuleInfo->setWordWrap(true);
    m_setFeedInfo = new QLabel(QStringLiteral("订阅：--"), gOps);
    m_setFeedInfo->setObjectName("hint");
    m_setFeedInfo->setWordWrap(true);

    gol->addWidget(bWebview, 0, 0);
    gol->addWidget(bEngine, 0, 1);
    gol->addWidget(bTool, 0, 2);
    gol->addWidget(bSyncSrc, 1, 0);
    gol->addWidget(bSources, 1, 1);
    gol->addWidget(bPurifyClear, 1, 2);
    gol->addWidget(bPurify, 2, 0);
    gol->addWidget(bFeed, 2, 1);
    gol->addWidget(bFeedClear, 2, 2);
    gol->addWidget(m_setSrcInfo, 3, 0, 1, 3);
    gol->addWidget(m_setRuleInfo, 4, 0, 1, 3);
    gol->addWidget(m_setFeedInfo, 5, 0, 1, 3);
    v->addWidget(gOps);

    auto *note = new QLabel(QStringLiteral(
        "书源 / 净化规则 / 订阅全部是软件内置功能：导入文件、同步、清空都在本机完成，不跳网页；\n"
        "净化规则写入 data/replace.json 后立即参与 .nb→md 输出清洗（正则格式与 Legado 一致）。"), m_setDlg);
    note->setObjectName("hint");
    note->setWordWrap(true);
    v->addWidget(note);

    v->addStretch(1);
    scroll->setWidget(body);
    outerS->addWidget(scroll, 1);

    auto *btns = new QHBoxLayout();
    auto *bSave = new QPushButton(QStringLiteral("保存并应用"), m_setDlg);
    bSave->setObjectName("primary");
    auto *bClose = new QPushButton(QStringLiteral("关闭"), m_setDlg);
    btns->addStretch(1);
    btns->addWidget(bSave);
    btns->addWidget(bClose);
    outerS->addLayout(btns);

    connect(bClose, &QPushButton::clicked, m_setDlg, &QDialog::hide);
    connect(bSave, &QPushButton::clicked, this, &MainWindow::saveSettings);
    connect(bWebview, &QPushButton::clicked, this, [this]() {
        addLog("warn", QStringLiteral("当前大屏为纯 Qt 构建，未打包 WebEngine；打开 Qt 下载页"), QDateTime::currentMSecsSinceEpoch());
        QDesktopServices::openUrl(QUrl(QStringLiteral("https://www.qt.io/download-open-source")));
    });
    connect(bEngine, &QPushButton::clicked, this, [this]() {
        QDesktopServices::openUrl(QUrl(QStringLiteral("https://github.com/TZYLXS/Read-Proxy-By-TOC/releases")));
    });
    connect(bSyncSrc, &QPushButton::clicked, this, [this]() {
        m_cl->syncSources();
        addLog("info", QStringLiteral("同步书源：从服务端拉取到本机"), QDateTime::currentMSecsSinceEpoch());
    });
    connect(bSources, &QPushButton::clicked, this, [this]() { importLocalFile(QStringLiteral("sources")); });
    connect(bPurify, &QPushButton::clicked, this, [this]() { importLocalFile(QStringLiteral("replace")); });
    connect(bPurifyClear, &QPushButton::clicked, this, [this]() {
        if (!m_setDlg) return;
        m_cl->localClear(QStringLiteral("replace"));
        addLog("warn", QStringLiteral("已请求清空本地净化规则"), QDateTime::currentMSecsSinceEpoch());
    });
    connect(bFeed, &QPushButton::clicked, this, [this]() { importLocalFile(QStringLiteral("feeds")); });
    connect(bFeedClear, &QPushButton::clicked, this, [this]() {
        m_cl->localClear(QStringLiteral("feeds"));
        addLog("warn", QStringLiteral("已请求清空本地订阅"), QDateTime::currentMSecsSinceEpoch());
    });
    connect(bTool, &QPushButton::clicked, this, &MainWindow::openSourceTool);
}

void MainWindow::openSettings()
{
    buildSettings();
    if (m_settingsFirstRun) m_setDlg->setWindowTitle(QStringLiteral("首次配置 · 接入地址与令牌"));
    else m_setDlg->setWindowTitle(QStringLiteral("设置"));

    if (!m_setServer->hasFocus()) m_setServer->setText(m_lastServer);
    if (m_lastWorkers > 0) m_setWorkers->setValue(m_lastWorkers);
    if (m_lastQuotaGB > 0) m_setQuota->setValue(m_lastQuotaGB);
    m_setToken->clear();
    m_setTokenState->setText(m_tokenSet
        ? QStringLiteral("已设置（留空不改）")
        : QStringLiteral("未设置 · wan 模式下任务会 401"));
    m_setDlg->show();
    m_setDlg->raise();
    m_setDlg->activateWindow();
}

void MainWindow::saveSettings()
{
    if (!m_setDlg) return;
    const QString srv = m_setServer->text().trimmed();
    if (srv.isEmpty()) {
        m_setTokenState->setText(QStringLiteral("接入地址不能为空，未保存"));
        QMessageBox::warning(m_setDlg, QStringLiteral("未保存"),
                             QStringLiteral("「接入地址」不能为空。\n请填 http://<服务器IP>:<端口> 后再点保存。"));
        m_setServer->setFocus();
        return;
    }
    const int workers = m_setWorkers->value();
    const int quotaGB = m_setQuota->value();
    const QString tok = m_setToken->text().trimmed();
    applyServer();
    // 立刻固化到本地快照，避免下一次 state 轮询用旧值把刚填的内容冲掉
    m_lastServer = srv;
    m_lastWorkers = workers;
    m_lastQuotaGB = quotaGB;
    m_settingsFirstRun = false;
    m_setToken->clear();
    m_setDlg->hide();
    addLog("info", QStringLiteral("设置已保存：%1 worker=%2 缓存池=%3GB%4")
                        .arg(srv).arg(workers).arg(quotaGB)
                        .arg(tok.isEmpty() ? QStringLiteral("（令牌未改）")
                                           : QStringLiteral("（令牌已更新）")),
           QDateTime::currentMSecsSinceEpoch());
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
    auto *tools = new QWidget(this);
    tools->setFixedHeight(32);
    auto *h = new QHBoxLayout(tools);
    h->setContentsMargins(0, 0, 0, 0);
    h->setSpacing(8);

    auto *lbl = new QLabel(QStringLiteral("级别"), tools);
    lbl->setObjectName("fieldLabel");
    m_logLevel = new QComboBox(tools);
    m_logLevel->addItems({QStringLiteral("只看异常"), QStringLiteral("全部"),
                          QStringLiteral("只看错误"), QStringLiteral("只看 info"),
                          QStringLiteral("只看 debug")});
    m_logLevel->setFixedWidth(118);
    m_logLevel->setToolTip(QStringLiteral("默认只看 warn/error，info 与 debug 仍在缓存里，切到「全部」可回看"));

    m_logFilter = new QLineEdit(tools);
    m_logFilter->setPlaceholderText(QStringLiteral("关键字过滤：书名 / 书源 / HTTP 码"));
    m_logFilter->setMinimumHeight(26);

    m_logPause = new QPushButton(QStringLiteral("暂停滚动"), tools);
    m_logPause->setCheckable(true);
    m_logPause->setFixedWidth(84);
    auto *bClear = new QPushButton(QStringLiteral("清空"), tools);
    bClear->setFixedWidth(60);
    bClear->setObjectName("danger");

    m_logStat = new QLabel(tools);
    m_logStat->setObjectName("hint");

    h->addWidget(lbl);
    h->addWidget(m_logLevel);
    h->addWidget(m_logFilter, 1);
    h->addWidget(m_logStat);
    h->addWidget(m_logPause);
    h->addWidget(bClear);

    m_log = new QPlainTextEdit(this);
    m_log->setObjectName("logView");
    m_log->setReadOnly(true);
    m_log->setMaximumBlockCount(3000);
    m_log->setFixedHeight(150);
    QFont lf("Consolas");
    lf.setPointSize(9);
    m_log->setFont(lf);

    auto *wrap = new QWidget(this);
    auto *v = new QVBoxLayout(wrap);
    v->setContentsMargins(0, 0, 0, 0);
    v->setSpacing(6);
    v->addWidget(tools);
    v->addWidget(m_log, 1);

    connect(m_logLevel, QOverload<int>::of(&QComboBox::currentIndexChanged),
            this, [this](int) { rebuildLog(); });
    connect(m_logFilter, &QLineEdit::textChanged, this, [this](const QString &) { rebuildLog(); });
    connect(m_logPause, &QPushButton::toggled, this, [this](bool on) {
        m_logPaused = on;
        m_logPause->setText(on ? QStringLiteral("继续滚动") : QStringLiteral("暂停滚动"));
    });
    connect(bClear, &QPushButton::clicked, this, [this] {
        m_logRecs.clear();
        if (m_log) m_log->clear();
        updateLogStat();
    });

    updateLogStat();
    auto *panel = makePanel(QStringLiteral("引擎日志 / 事件流（/api/win/logs，1 秒轮询）"), wrap, this);
    // 工具条 32 + 文本 150 + 间距与外边距 ≈ 216，固定住就不再被外层布局拉出空白
    panel->setFixedHeight(216);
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

    auto *bNb = new QPushButton(QStringLiteral("整本 → md 上传"), w);
    bNb->setToolTip(QStringLiteral("把 cache/nb 下的整本缓存转成 Markdown 并上传服务端"));
    h->addWidget(bNb);
    connect(bNb, &QPushButton::clicked, this, &MainWindow::openNbUpload);
    return w;
}

// 整本缓存 → md → 上传：列 cache/nb，选一本书转 md（可选上传）
void MainWindow::openNbUpload()
{
    if (!m_nbDlg) {
        m_nbDlg = new QDialog(this);
        m_nbDlg->setWindowTitle(QStringLiteral("整本缓存 → Markdown → 上传"));
        m_nbDlg->resize(760, 420);
        auto *v = new QVBoxLayout(m_nbDlg);
        m_nbHint = new QLabel(QStringLiteral("正在读取 cache/nb …\n整本抓取完成后会自动转 md 并上传；此处只用于手动补转。"), m_nbDlg);
        m_nbHint->setWordWrap(true);
        v->addWidget(m_nbHint);

        m_nbTable = new QTableWidget(0, 4, m_nbDlg);
        m_nbTable->setHorizontalHeaderLabels({QStringLiteral("书名"), QStringLiteral("章节"),
                                              QStringLiteral("字数"), QStringLiteral("大小 / 时间")});
        m_nbTable->horizontalHeader()->setStretchLastSection(true);
        m_nbTable->verticalHeader()->setVisible(false);
        m_nbTable->setSelectionBehavior(QAbstractItemView::SelectRows);
        m_nbTable->setSelectionMode(QAbstractItemView::SingleSelection);
        m_nbTable->setEditTriggers(QAbstractItemView::NoEditTriggers);
        v->addWidget(m_nbTable, 1);

        auto *h = new QHBoxLayout();
        auto *bReload = new QPushButton(QStringLiteral("刷新"), m_nbDlg);
        auto *bLocal = new QPushButton(QStringLiteral("仅转换（不上传）"), m_nbDlg);
        auto *bUp = new QPushButton(QStringLiteral("转 md（自动上传）"), m_nbDlg);
        bUp->setObjectName("primary");
        auto *bClose = new QPushButton(QStringLiteral("关闭"), m_nbDlg);
        h->addWidget(bReload);
        h->addStretch(1);
        h->addWidget(bLocal);
        h->addWidget(bUp);
        h->addWidget(bClose);
        v->addLayout(h);

        connect(bReload, &QPushButton::clicked, this, [this]() { m_cl->listNb(); });
        connect(bClose, &QPushButton::clicked, m_nbDlg, &QDialog::hide);
        auto pick = [this]() -> QString {
            if (!m_nbTable) return QString();
            int r = m_nbTable->currentRow();
            if (r < 0) return QString();
            auto *it = m_nbTable->item(r, 0);
            return it ? it->data(Qt::UserRole).toString() : QString();
        };
        connect(bLocal, &QPushButton::clicked, this, [this, pick]() {
            const QString f = pick();
            if (f.isEmpty()) { addLog("warn", QStringLiteral("请先选中一本整本缓存"), QDateTime::currentMSecsSinceEpoch()); return; }
            addLog("info", QStringLiteral("开始转 md（不上传）：") + f, QDateTime::currentMSecsSinceEpoch());
            m_cl->uploadNb(f, false);
        });
        connect(bUp, &QPushButton::clicked, this, [this, pick]() {
            const QString f = pick();
            if (f.isEmpty()) { addLog("warn", QStringLiteral("请先选中一本整本缓存"), QDateTime::currentMSecsSinceEpoch()); return; }
            addLog("info", QStringLiteral("开始转 md 并上传服务端：") + f, QDateTime::currentMSecsSinceEpoch());
            m_cl->uploadNb(f, true);
        });
    }
    m_nbDlg->show();
    m_nbDlg->raise();
    m_cl->listNb();
}

void MainWindow::onNbList(const QJsonObject &res)
{
    if (!m_nbTable || !m_nbHint) return;
    QJsonArray items = res.value("items").toArray();
    m_nbTable->setRowCount(items.size());
    for (int i = 0; i < items.size(); ++i) {
        QJsonObject o = items.at(i).toObject();
        auto *c0 = new QTableWidgetItem(o.value("book").toString());
        c0->setData(Qt::UserRole, o.value("file").toString());
        const qint64 mb = (qint64)o.value("size").toDouble();
        const QDateTime dt = QDateTime::fromMSecsSinceEpoch((qint64)o.value("mtime").toDouble());
        m_nbTable->setItem(i, 0, c0);
        m_nbTable->setItem(i, 1, new QTableWidgetItem(QString::number(o.value("chapters").toInt())));
        m_nbTable->setItem(i, 2, new QTableWidgetItem(QString::number((qint64)o.value("runes").toDouble())));
        m_nbTable->setItem(i, 3, new QTableWidgetItem(
            QStringLiteral("%1 MB · %2").arg(QString::number(mb / 1048576.0, 'f', 1), dt.toString("MM-dd HH:mm"))));
    }
    m_nbHint->setText(QStringLiteral("目录 %1 · 共 %2 本整本缓存（抓完后自动转 md 并上传）")
                      .arg(res.value("dir").toString()).arg(items.size()));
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
    if (m_setServer && !m_setServer->text().trimmed().isEmpty())
        patch.insert("server", m_setServer->text().trimmed());
    if (m_setToken && !m_setToken->text().trimmed().isEmpty())
        patch.insert("token", m_setToken->text().trimmed());
    if (m_setWorkers) patch.insert("workers", m_setWorkers->value());
    if (m_setQuota) patch.insert("cacheQuotaGB", m_setQuota->value());
    m_cl->applyConfig(patch);
    addLog("info", QStringLiteral("提交服务端配置：%1 worker=%2 缓存池=%3GB")
                        .arg(m_setServer ? m_setServer->text().trimmed() : QString())
                        .arg(m_setWorkers ? m_setWorkers->value() : 0)
                        .arg(m_setQuota ? m_setQuota->value() : 0),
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

    // 服务端（4.0.3 起区分「离线」与「需令牌」）
    bool serverOK = stats.value("serverOK").toBool(false);
    QString auth = stats.value("serverAuth").toString();
    QString chipText;
    bool chipOnline = serverOK;
    if (serverOK) {
        chipText = QStringLiteral("● 服务端 在线");
    } else if (auth == QStringLiteral("needLogin")) {
        chipText = QStringLiteral("● 服务端 需令牌");
    } else if (auth == QStringLiteral("lanOnly")) {
        chipText = QStringLiteral("● 服务端 仅限局域网");
    } else {
        chipText = QStringLiteral("● 服务端 离线");
    }
    m_chipServer->setText(chipText);
    m_chipServer->setProperty("online", chipOnline);
    m_chipServer->setToolTip(serverOK ? QStringLiteral("已通过令牌校验")
                                      : (auth.isEmpty() ? QStringLiteral("连不上服务端")
                                                        : QStringLiteral("服务端鉴权失败：请在「服务端接入」填访问令牌")));
    m_chipServer->style()->unpolish(m_chipServer);
    m_chipServer->style()->polish(m_chipServer);

    // 配置快照（设置窗/首次配置用）
    m_lastServer = cfg.value("server").toString();
    m_tokenSet = cfg.value("tokenSet").toBool(false);
    m_lastWorkers = cfg.value("workers").toInt(3);
    m_lastQuotaGB = cfg.value("cacheQuotaGB").toInt(32);
    QJsonObject engObj = s.value("engine").toObject();
    m_lastUsedMB = engObj.value("cacheUsedMB").toInt();
    m_lastFreeMB = engObj.value("cacheFreeMB").toInt();

    // 首次启动：未配置接入地址或未设令牌 → 自动弹设置窗，保存后消失
    if (!m_firstRunChecked && engObj.contains("version")) {
        m_firstRunChecked = true;
        if (m_lastServer.trimmed().isEmpty() || !m_tokenSet) {
            m_settingsFirstRun = true;
            addLog("warn", QStringLiteral("首次启动：接入地址或令牌未配置，弹出设置窗"), QDateTime::currentMSecsSinceEpoch());
            QTimer::singleShot(300, this, [this]() { openSettings(); });
        }
    }

    // 逐本进度条
    syncProgress(s.value("progress").toArray());

    // 墓碑巡逻状态
    if (s.contains("tombstone")) syncTombstone(s.value("tombstone").toObject());

    // 设置窗可见时刷新缓存/空间/版本
    if (m_setDlg && m_setDlg->isVisible()) {
        QJsonObject nb = s.value("cache").toObject().value("nb").toObject();
        QJsonObject md = s.value("cache").toObject().value("md").toObject();
        const int nbCount = nb.value("count").toInt();
        const double nbBytes = nb.value("bytes").toDouble();
        const int mdCount = md.value("count").toInt();
        const double mdBytes = md.value("bytes").toDouble();
        m_setNbCount->setText(QStringLiteral("%1 本 · %2 GB（上限 %3 GB）")
                                  .arg(nbCount).arg(nbBytes / 1073741824.0, 0, 'f', 2)
                                  .arg(nb.value("quotaGB").toInt()));
        m_setMdCount->setText(QStringLiteral("%1 本 · %2 MB").arg(mdCount).arg(mdBytes / 1048576.0, 0, 'f', 1));
        const int used = m_lastUsedMB, freeMb = m_lastFreeMB;
        const int pct = (used + freeMb) > 0 ? int((qint64)used * 100 / (used + freeMb)) : 0;
        m_setSpaceBar->setValue(pct);
        m_setSpace->setText(QStringLiteral("缓存目录已用 %1 MB（%2%）/ 磁盘剩余 %3 MB · 目录 %4")
                                .arg(used).arg(pct).arg(freeMb).arg(engObj.value("cacheDir").toString()));
        m_setVersion->setText(QStringLiteral("引擎 %1 · 界面 Qt %2")
                                  .arg(engObj.value("version").toString(), QString::fromLatin1(qVersion())));
        // 输入框只在设置窗未打开时回写：开着窗时以用户正在输入的内容为准，避免每帧被 state 冲掉
        if (!m_setDlg || !m_setDlg->isVisible()) {
            if (!m_setServer->hasFocus() && m_setServer->text().trimmed() != m_lastServer)
                m_setServer->setText(m_lastServer);
            if (!m_setWorkers->hasFocus() && m_setWorkers->value() != m_lastWorkers) m_setWorkers->setValue(m_lastWorkers);
            if (!m_setQuota->hasFocus() && m_setQuota->value() != m_lastQuotaGB) m_setQuota->setValue(m_lastQuotaGB);
        }
        if (m_setTokenState->text().contains(QStringLiteral("未保存")) == false)
            m_setTokenState->setText(m_tokenSet ? QStringLiteral("已设置（留空不改）")
                                                : QStringLiteral("未设置 · wan 模式下任务会 401"));

        // 本地书源 / 净化规则 / 订阅（软件内置功能，全走本机文件）
        QJsonObject loc = s.value("local").toObject();
        QJsonObject lsrc = loc.value("sources").toObject();
        QJsonObject lcus = loc.value("customSources").toObject();
        QJsonObject lrep = loc.value("replace").toObject();
        QJsonObject lfee = loc.value("feeds").toObject();
        m_locDir = loc.value("dataDir").toString();
        m_locSources = lsrc.value("path").toString();
        m_locRule = lrep.value("path").toString();
        m_locFeed = lfee.value("path").toString();
        const int srcTotal = s.value("sources").toObject().value("count").toInt();
        m_setSrcInfo->setText(QStringLiteral("书源：本机合并 %1 条（服务端副本 %2 条 / 自建 %3 条）· %4")
                                  .arg(srcTotal).arg(lsrc.value("count").toInt()).arg(lcus.value("count").toInt())
                                  .arg(m_locSources));
        m_setRuleInfo->setText(lrep.value("exists").toBool()
            ? QStringLiteral("净化规则：%1 条 · %2（.nb→md 输出时逐条应用）").arg(lrep.value("count").toInt()).arg(m_locRule)
            : QStringLiteral("净化规则：未导入（点上方按钮选择 exportReplaceRule.json）"));
        m_setFeedInfo->setText(lfee.value("exists").toBool()
            ? QStringLiteral("订阅：%1 条 · %2").arg(lfee.value("count").toInt()).arg(m_locFeed)
            : QStringLiteral("订阅：未导入（点上方按钮选择订阅 JSON）"));
    }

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

    // 书源（左栏仅保留顶栏计数，管理入口在「设置」里）
    int count = src.value("count").toInt();
    qint64 syncedAt = (qint64)src.value("syncedAt").toDouble();
    QString when = syncedAt > 0 ? QDateTime::fromMSecsSinceEpoch(syncedAt).toString("HH:mm") : "--";
    m_chipSource->setText(QStringLiteral("书源 %1 条").arg(count));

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
    LogRec r;
    r.level = level;
    r.msg = msg;
    r.at = atMs;
    m_logRecs.append(r);
    if (m_logRecs.size() > 800) m_logRecs.remove(0, m_logRecs.size() - 800);
    updateLogStat();
    if (!logPass(r)) return;
    appendLogLine(r);
}

bool MainWindow::logPass(const LogRec &r) const
{
    int mode = m_logLevel ? m_logLevel->currentIndex() : 1;
    bool ok = true;
    switch (mode) {
    case 0: ok = (r.level == "warn" || r.level == "error"); break;
    case 1: ok = true; break;
    case 2: ok = (r.level == "error"); break;
    case 3: ok = (r.level == "info"); break;
    case 4: ok = (r.level == "debug"); break;
    default: break;
    }
    if (!ok) return false;
    const QString k = m_logFilter ? m_logFilter->text().trimmed() : QString();
    if (!k.isEmpty() && !r.msg.contains(k, Qt::CaseInsensitive)) return false;
    return true;
}

void MainWindow::appendLogLine(const LogRec &r)
{
    if (!m_log) return;
    QColor c(150, 162, 184);
    if (r.level == "debug") c = QColor(110, 122, 142);
    else if (r.level == "info") c = QColor(196, 208, 224);
    else if (r.level == "warn") c = AMBER;
    else if (r.level == "error") c = RED;

    QString ts = QDateTime::fromMSecsSinceEpoch(r.at).toString("HH:mm:ss");
    QTextCharFormat fmt;
    fmt.setForeground(c);
    QTextCursor cur(m_log->document());
    cur.movePosition(QTextCursor::End);
    cur.insertText(QStringLiteral("[%1] %2\n").arg(ts, r.msg), fmt);
    if (!m_logPaused)
        m_log->verticalScrollBar()->setValue(m_log->verticalScrollBar()->maximum());
}

void MainWindow::rebuildLog()
{
    if (!m_log) return;
    m_log->clear();
    for (const LogRec &r : m_logRecs)
        if (logPass(r)) appendLogLine(r);
    if (!m_logPaused)
        m_log->verticalScrollBar()->setValue(m_log->verticalScrollBar()->maximum());
    updateLogStat();
}

void MainWindow::updateLogStat()
{
    if (!m_logStat) return;
    int w = 0, e = 0, shown = 0;
    for (const LogRec &r : m_logRecs) {
        if (r.level == "warn") w++;
        else if (r.level == "error") e++;
        if (logPass(r)) shown++;
    }
    m_logStat->setText(QStringLiteral("warn %1 · error %2 · 显示 %3/%4")
                           .arg(w).arg(e).arg(shown).arg(m_logRecs.size()));
}

