package io.legado.app.utils

/** yuedu-pro 里用于调试的链式打印，JVM 版保持静默但保留调用链 */
fun <T> T.printOnDebug(): T {
    if (System.getProperty("fnparse.debug") != null) println(this)
    return this
}
