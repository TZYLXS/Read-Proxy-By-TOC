#include <QApplication>
#include <QIcon>
#include <QFont>
#include <QFontDatabase>
#include <QFile>
#include <QStyleFactory>
#include <QTimer>
#include <QStringList>
#include <QPalette>
#include <QColor>

#include <QDebug>
#include <QPixmap>
#include <QDir>
#include <QElapsedTimer>
#include "mainwindow.h"

int main(int argc, char *argv[])
{
    QApplication app(argc, argv);
    app.setApplicationName(QStringLiteral("FnParseWin64"));
    QIcon appIcon(QStringLiteral(":/assets/fnparse.ico"));
    if (!appIcon.isNull()) app.setWindowIcon(appIcon);
    app.setStyle(QStyleFactory::create("Fusion"));

    QFont f = app.font();
    QStringList fams = QFontDatabase::families();
    if (fams.contains("Microsoft YaHei UI"))
        f.setFamily("Microsoft YaHei UI");
    else if (fams.contains("Microsoft YaHei"))
        f.setFamily("Microsoft YaHei");
    f.setPointSize(9.5);
    app.setFont(f);

    QPalette pal;
    pal.setColor(QPalette::Window, QColor(10, 17, 32));
    pal.setColor(QPalette::WindowText, QColor(220, 230, 245));
    pal.setColor(QPalette::Base, QColor(11, 20, 36));
    pal.setColor(QPalette::Text, QColor(220, 230, 245));
    pal.setColor(QPalette::Button, QColor(21, 34, 58));
    pal.setColor(QPalette::ButtonText, QColor(201, 214, 232));
    pal.setColor(QPalette::Highlight, QColor(56, 225, 255));
    pal.setColor(QPalette::HighlightedText, QColor(10, 17, 32));
    app.setPalette(pal);

    QFile qss(":/theme.qss");    if (qss.open(QIODevice::ReadOnly)) {
        app.setStyleSheet(QString::fromUtf8(qss.readAll()));
        qss.close();
    }

    MainWindow w;
    QStringList args = app.arguments();
    // 默认窗口最大化（有标题栏、可最小化）；自检截图模式(--shot)走普通窗口
    if (args.contains("--shot")) w.show();
    else w.showMaximized();

    // 自检：--shot <png> 渲染窗口截图后退出（可配合 QT_QPA_PLATFORM=offscreen）
    {
        QFile tf(QDir::tempPath() + "/fnparsedash-boot.log");
        if (tf.open(QIODevice::WriteOnly | QIODevice::Text))
            tf.write(QStringLiteral("boot args=%1\n").arg(args.join('|')).toUtf8());
    }
    int si = args.indexOf("--shot");
    if (si >= 0 && si + 1 < args.size()) {
        QString out = args.at(si + 1);
        const bool shotSettings = args.contains("--shot-settings");
        if (shotSettings) {
            QTimer::singleShot(1500, &w, [&w]() {
                QMetaObject::invokeMethod(&w, "openSettings", Qt::DirectConnection);
            });
        }
        QTimer::singleShot(shotSettings ? 8000 : 6000, &app, [&w, out, &app]() {
            {
                QFile mf(out + ".marker");
                if (mf.open(QIODevice::WriteOnly | QIODevice::Text))
                    mf.write("timer fired\n");
            }
            QWidget *target = QApplication::activeWindow();
            if (!target || !target->isVisible()) target = &w;
            QPixmap pm = target->grab();
            bool ok = pm.save(out);
            QFile lf(out + ".log");
            if (lf.open(QIODevice::WriteOnly | QIODevice::Text)) {
                QString msg = QStringLiteral("ok=%1 size=%2x%3 win=%4x%5 path=%6\n")
                    .arg(ok).arg(pm.width()).arg(pm.height())
                    .arg(w.width()).arg(w.height()).arg(out);
                lf.write(msg.toUtf8());
                lf.close();
            }
            app.quit();
        });
    }
    QElapsedTimer et;
    et.start();
    int rc = app.exec();
    {
        QFile ef(QDir::tempPath() + "/fnparsedash-exit.log");
        if (ef.open(QIODevice::WriteOnly | QIODevice::Text))
            ef.write(QStringLiteral("exec rc=%1 elapsed=%2ms\n").arg(rc).arg(et.elapsed()).toUtf8());
    }
    return rc;
}
