#ifndef FPWIDGETS_H
#define FPWIDGETS_H

#include <QAbstractButton>
#include <QFrame>
#include <QWidget>
#include <QVector>
#include <QPair>
#include <QString>
#include <QColor>

struct TickSample {
    int done = 0;
    int fail = 0;
    int queue = 0;
    int inflight = 0;
};

// 大屏用的大号 KPI 卡片
class KpiCard : public QFrame {
    Q_OBJECT
public:
    KpiCard(const QString &title, const QString &unit, const QColor &accent, QWidget *parent = nullptr);
    void setValue(const QString &v);
    void setSub(const QString &s);
private:
    class QLabel *m_value;
    class QLabel *m_sub;
    QColor m_accent;
};

// iOS 风格滑动开关（TOC / TRE / 解析桥）
class ToggleSwitch : public QAbstractButton {
    Q_OBJECT
    Q_PROPERTY(qreal knob READ knob WRITE setKnob)
public:
    ToggleSwitch(const QString &title, const QString &subtitle, const QColor &accent, QWidget *parent = nullptr);
    qreal knob() const { return m_knob; }
    void setKnob(qreal v);
    QSize sizeHint() const override { return QSize(300, 76); }
    void setCheckedSilently(bool on);
protected:
    void paintEvent(QPaintEvent *) override;
private:
    QString m_title;
    QString m_subtitle;
    QColor m_accent;
    qreal m_knob = 0.0;
    class QPropertyAnimation *m_anim = nullptr;
};

// 吞吐曲线（完成/失败双序列 + 面积渐变）
class Sparkline : public QWidget {
    Q_OBJECT
public:
    explicit Sparkline(QWidget *parent = nullptr);
    void setSamples(const QVector<TickSample> &s);
protected:
    void paintEvent(QPaintEvent *) override;
private:
    QVector<TickSample> m_s;
};

// 任务类型分布（横向条形）
class TypeBars : public QWidget {
    Q_OBJECT
public:
    explicit TypeBars(QWidget *parent = nullptr);
    void setData(const QVector<QPair<QString, int>> &d);
protected:
    void paintEvent(QPaintEvent *) override;
private:
    QVector<QPair<QString, int>> m_d;
};

// 成功率环形仪表
class RingGauge : public QWidget {
    Q_OBJECT
public:
    explicit RingGauge(QWidget *parent = nullptr);
    void setValue(double v); // 0..100
protected:
    void paintEvent(QPaintEvent *) override;
private:
    double m_v = 0.0;
};

#endif
