#include "widgets.h"

#include <QPainter>
#include <QPainterPath>
#include <QPropertyAnimation>
#include <QVBoxLayout>
#include <QHBoxLayout>
#include <QLabel>
#include <QFontMetrics>
#include <QLinearGradient>
#include <QMouseEvent>
#include <QtMath>

static QColor kCardBg(14, 23, 41);
static QColor kCardBorder(30, 44, 74);
static QColor kText(230, 237, 247);
static QColor kMuted(127, 141, 168);

KpiCard::KpiCard(const QString &title, const QString &unit, const QColor &accent, QWidget *parent)
    : QFrame(parent), m_accent(accent)
{
    setObjectName("kpiCard");
    auto *strip = new QFrame(this);
    strip->setFixedWidth(4);
    strip->setStyleSheet(QString("background:%1;border-radius:2px;").arg(accent.name()));

    auto *v = new QVBoxLayout(this);
    v->setContentsMargins(14, 10, 14, 10);
    v->setSpacing(2);

    auto *t = new QLabel(title, this);
    t->setObjectName("kpiTitle");
    m_value = new QLabel("--", this);
    m_value->setObjectName("kpiValue");
    m_value->setStyleSheet(QString("color:%1;").arg(accent.name()));
    m_sub = new QLabel(unit, this);
    m_sub->setObjectName("kpiSub");

    auto *h = new QHBoxLayout();
    h->setSpacing(12);
    h->addWidget(strip);
    auto *vv = new QVBoxLayout();
    vv->setSpacing(1);
    vv->addWidget(t);
    vv->addWidget(m_value);
    vv->addWidget(m_sub);
    h->addLayout(vv, 1);
    v->addLayout(h);
    setMinimumHeight(96);
}

void KpiCard::setValue(const QString &v) { m_value->setText(v); }
void KpiCard::setSub(const QString &s) { m_sub->setText(s); }

ToggleSwitch::ToggleSwitch(const QString &title, const QString &subtitle, const QColor &accent, QWidget *parent)
    : QAbstractButton(parent), m_title(title), m_subtitle(subtitle), m_accent(accent)
{
    setCheckable(true);
    setCursor(Qt::PointingHandCursor);
    setMinimumHeight(60);
    setMaximumHeight(60);
    // 最小宽度只保证标题区不被完全挤没；左栏窄时靠省略号收尾，而不是把卡片挤出可视区
    setMinimumWidth(268);
    setSizePolicy(QSizePolicy::Expanding, QSizePolicy::Fixed);
    m_anim = new QPropertyAnimation(this, "knob", this);
    m_anim->setDuration(160);
    m_anim->setEasingCurve(QEasingCurve::OutCubic);
    connect(this, &QAbstractButton::toggled, this, [this](bool on) {
        m_anim->stop();
        m_anim->setStartValue(m_knob);
        m_anim->setEndValue(on ? 1.0 : 0.0);
        m_anim->start();
    });
}

void ToggleSwitch::setKnob(qreal v)
{
    m_knob = qBound(0.0, v, 1.0);
    update();
}

void ToggleSwitch::setCheckedSilently(bool on)
{
    blockSignals(true);
    setChecked(on);
    blockSignals(false);
    setKnob(on ? 1.0 : 0.0);
}

void ToggleSwitch::paintEvent(QPaintEvent *)
{
    QPainter p(this);
    p.setRenderHint(QPainter::Antialiasing, true);

    QRectF card(0.5, 0.5, width() - 1.0, height() - 1.0);
    QColor bg = isChecked() ? QColor(18, 30, 54) : kCardBg;
    p.setBrush(bg);
    p.setPen(QPen(isChecked() ? QColor(m_accent.red(), m_accent.green(), m_accent.blue(), 120) : kCardBorder, 1));
    p.drawRoundedRect(card, 12, 12);

    QFont f(font());
    f.setPixelSize(14);
    f.setBold(true);
    p.setFont(f);
    p.setPen(kText);
    // 宽度不够时省略号收尾，标题和右侧开关互不压字
    const int textW = int(width() - 100);
    p.drawText(QRectF(16, 9, textW, 20), Qt::AlignLeft | Qt::AlignVCenter,
               p.fontMetrics().elidedText(m_title, Qt::ElideRight, textW));

    f.setPixelSize(10);
    f.setBold(false);
    p.setFont(f);
    p.setPen(isChecked() ? QColor(150, 165, 190) : kMuted);
    p.drawText(QRectF(16, 30, textW, 16), Qt::AlignLeft | Qt::AlignVCenter,
               p.fontMetrics().elidedText(m_subtitle, Qt::ElideRight, textW));

    QRectF track(width() - 74, 16, 56, 28);
    QColor trackColor = isChecked() ? m_accent : QColor(36, 49, 77);
    p.setPen(Qt::NoPen);
    p.setBrush(trackColor);
    p.drawRoundedRect(track, 14, 14);

    // 动画未在跑时以 checked 为准，避免 setChecked 之后 knob 停在旧位置（轨道已变绿、圆钮还在左边）
    qreal k = m_knob;
    if (!m_anim || m_anim->state() != QAbstractAnimation::Running) k = isChecked() ? 1.0 : 0.0;
    qreal knobX = track.x() + 4 + k * (track.width() - 36);
    p.setBrush(QColor(240, 246, 255));
    p.drawEllipse(QRectF(knobX, track.y() + 4, 20, 20));
}

Sparkline::Sparkline(QWidget *parent) : QWidget(parent)
{
    setMinimumHeight(190);
}

void Sparkline::setSamples(const QVector<TickSample> &s)
{
    m_s = s;
    update();
}

void Sparkline::paintEvent(QPaintEvent *)
{
    QPainter p(this);
    p.setRenderHint(QPainter::Antialiasing, true);
    QRectF card(0.5, 0.5, width() - 1.0, height() - 1.0);
    p.setBrush(kCardBg);
    p.setPen(QPen(kCardBorder, 1));
    p.drawRoundedRect(card, 12, 12);

    QRectF plot(46, 34, width() - 62, height() - 60);
    int peak = 1;
    for (const auto &s : m_s) peak = qMax(peak, qMax(s.done, s.fail));
    int maxY = qMax(3, int(qCeil(peak / 3.0) * 3)); // 取 3 的整数倍，刻度不重复

    p.setPen(QPen(QColor(31, 45, 74), 1, Qt::DotLine));
    QFont f(font());
    f.setPixelSize(10);
    for (int i = 0; i <= 3; ++i) {
        qreal y = plot.top() + plot.height() * i / 3.0;
        p.drawLine(QPointF(plot.left(), y), QPointF(plot.right(), y));
        p.setFont(f);
        p.setPen(QColor(94, 108, 132));
        p.drawText(QRectF(4, y - 7, 38, 14), Qt::AlignRight | Qt::AlignVCenter,
                   QString::number(qRound(maxY * (3 - i) / 3.0)));
        p.setPen(QPen(QColor(31, 45, 74), 1, Qt::DotLine));
    }

    if (m_s.size() >= 2) {
        auto pt = [&](int i, int v) {
            qreal x = plot.left() + plot.width() * i / qreal(m_s.size() - 1);
            qreal y = plot.bottom() - plot.height() * v / qreal(maxY);
            return QPointF(x, y);
        };
        QPainterPath donePath, failPath, area;
        QPointF first = pt(0, m_s[0].done);
        area.moveTo(first.x(), plot.bottom());
        area.lineTo(first);
        donePath.moveTo(first);
        failPath.moveTo(pt(0, m_s[0].fail));
        for (int i = 1; i < m_s.size(); ++i) {
            QPointF d = pt(i, m_s[i].done);
            donePath.lineTo(d);
            area.lineTo(d);
            failPath.lineTo(pt(i, m_s[i].fail));
        }
        area.lineTo(pt(m_s.size() - 1, m_s.last().done).x(), plot.bottom());
        area.closeSubpath();
        QLinearGradient g(0, plot.top(), 0, plot.bottom());
        g.setColorAt(0, QColor(56, 225, 255, 90));
        g.setColorAt(1, QColor(56, 225, 255, 0));
        p.setPen(Qt::NoPen);
        p.setBrush(g);
        p.drawPath(area);

        p.setBrush(Qt::NoBrush);
        p.setPen(QPen(QColor(56, 225, 255), 2));
        p.drawPath(donePath);
        p.setPen(QPen(QColor(255, 107, 129), 1.6));
        p.drawPath(failPath);
    }

    f.setPixelSize(11);
    p.setFont(f);
    p.setPen(kMuted);
    p.drawText(QRectF(46, 8, 200, 18), Qt::AlignLeft | Qt::AlignVCenter, "任务吞吐（近 2 分钟，1 秒/点）");
    p.setPen(QColor(56, 225, 255));
    p.drawText(QRectF(width() - 150, 8, 60, 18), Qt::AlignRight | Qt::AlignVCenter, "● 完成");
    p.setPen(QColor(255, 107, 129));
    p.drawText(QRectF(width() - 86, 8, 70, 18), Qt::AlignRight | Qt::AlignVCenter, "● 失败");
}

TypeBars::TypeBars(QWidget *parent) : QWidget(parent)
{
    setMinimumHeight(200);
    setSizePolicy(QSizePolicy::Expanding, QSizePolicy::Expanding);
}

void TypeBars::setData(const QVector<QPair<QString, int>> &d)
{
    m_d = d;
    update();
}

void TypeBars::paintEvent(QPaintEvent *)
{
    QPainter p(this);
    p.setRenderHint(QPainter::Antialiasing, true);
    QRectF card(0.5, 0.5, width() - 1.0, height() - 1.0);
    p.setBrush(kCardBg);
    p.setPen(QPen(kCardBorder, 1));
    p.drawRoundedRect(card, 12, 12);

    QFont f(font());
    f.setPixelSize(11);
    p.setFont(f);
    p.setPen(kMuted);
    p.drawText(QRectF(16, 8, qMax<qreal>(40, width() - 32), 18), Qt::AlignLeft | Qt::AlignVCenter,
               "任务类型分布（本机已完成）");

    if (m_d.isEmpty()) {
        p.setPen(QColor(94, 108, 132));
        p.drawText(card, Qt::AlignCenter, "暂无任务");
        return;
    }
    int maxV = 1;
    for (const auto &kv : m_d) maxV = qMax(maxV, kv.second);
    const int rows = m_d.size();
    // 自适应列宽：标签区最多占 32%，条形吃掉剩余宽度，数字固定右侧 44px，不再互相压字
    const qreal pad = 14;
    const qreal labelW = qBound<qreal>(56, (width() - pad * 2) * 0.32, 84);
    const qreal numW = 44;
    const qreal barX = pad + labelW + 10;
    const qreal barW = qMax<qreal>(24, width() - barX - numW - pad);
    const qreal rowH = qMin<qreal>(32, (height() - 46) / qMax(1, rows));
    static const QColor accents[] = {
        QColor(56, 225, 255), QColor(126, 231, 135), QColor(255, 196, 92),
        QColor(186, 146, 255), QColor(255, 107, 129), QColor(90, 200, 250)
    };
    for (int i = 0; i < rows; ++i) {
        qreal y = 34 + i * rowH;
        QRectF labelRect(pad, y, labelW, rowH);
        QRectF barRect(barX, y + rowH * 0.25, barW, rowH * 0.5);
        p.setPen(kText);
        p.drawText(labelRect, Qt::AlignLeft | Qt::AlignVCenter,
                   p.fontMetrics().elidedText(m_d[i].first, Qt::ElideRight, int(labelW)));
        p.setPen(Qt::NoPen);
        p.setBrush(QColor(26, 38, 62));
        p.drawRoundedRect(barRect, 5, 5);
        qreal w = barRect.width() * m_d[i].second / qreal(maxV);
        p.setBrush(accents[i % 6]);
        p.drawRoundedRect(QRectF(barRect.x(), barRect.y(), qMax<qreal>(4, w), barRect.height()), 5, 5);
        p.setPen(kMuted);
        p.drawText(QRectF(width() - numW - pad, y, numW, rowH), Qt::AlignRight | Qt::AlignVCenter,
                   QString::number(m_d[i].second));
    }
}

RingGauge::RingGauge(QWidget *parent) : QWidget(parent)
{
    setMinimumSize(190, 190);
}

void RingGauge::setValue(double v)
{
    m_v = qBound(0.0, v, 100.0);
    update();
}

void RingGauge::paintEvent(QPaintEvent *)
{
    QPainter p(this);
    p.setRenderHint(QPainter::Antialiasing, true);
    QRectF card(0.5, 0.5, width() - 1.0, height() - 1.0);
    p.setBrush(kCardBg);
    p.setPen(QPen(kCardBorder, 1));
    p.drawRoundedRect(card, 12, 12);

    qreal side = qMin(width(), height()) - 62;
    QRectF ring((width() - side) / 2.0, (height() - side) / 2.0 - 6, side, side);
    p.setPen(QPen(QColor(26, 39, 64), 12, Qt::SolidLine, Qt::RoundCap));
    p.setBrush(Qt::NoBrush);
    p.drawArc(ring, 90 * 16, -360 * 16);

    QConicalGradient cg(ring.center(), 90);
    cg.setColorAt(0, QColor(56, 225, 255));
    cg.setColorAt(1, QColor(126, 231, 135));
    QPen pen(QBrush(cg), 12, Qt::SolidLine, Qt::RoundCap);
    p.setPen(pen);
    p.drawArc(ring, 90 * 16, int(-360 * 16 * m_v / 100.0));

    QFont f(font());
    f.setPixelSize(30);
    f.setBold(true);
    p.setFont(f);
    p.setPen(kText);
    p.drawText(QRectF(0, height() / 2.0 - 28, width(), 38), Qt::AlignCenter,
               QString::number(qRound(m_v)) + "%");
    f.setPixelSize(11);
    f.setBold(false);
    p.setFont(f);
    p.setPen(kMuted);
    p.drawText(QRectF(0, height() / 2.0 + 10, width(), 20), Qt::AlignCenter, "任务成功率");
}
