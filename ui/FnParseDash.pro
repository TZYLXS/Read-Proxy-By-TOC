QT += core gui widgets network

CONFIG += c++17
CONFIG -= app_bundle

TEMPLATE = app
TARGET = FnParseDash
DESTDIR = $$PWD/../build

SOURCES += \
    main.cpp \
    mainwindow.cpp \
    widgets.cpp \
    client.cpp

HEADERS += \
    mainwindow.h \
    widgets.h \
    client.h

RESOURCES += resources.qrc
RC_FILE = icon.rc

win32 {
    QMAKE_TARGET_PRODUCT = "FnParse Win64"
    QMAKE_TARGET_DESCRIPTION = "FnReader proxy parse engine dashboard"
}
