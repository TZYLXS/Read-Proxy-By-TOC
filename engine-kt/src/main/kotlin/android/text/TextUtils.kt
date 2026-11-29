package android.text

/** JVM 版 Android TextUtils 最小实现（yuedu-pro 解析类只用到 isEmpty） */
object TextUtils {
    @JvmStatic
    fun isEmpty(str: CharSequence?): Boolean = str == null || str.isEmpty()

    @JvmStatic
    fun equals(a: CharSequence?, b: CharSequence?): Boolean =
        a == null && b == null || a != null && a.toString() == b?.toString()

    @JvmStatic
    fun join(delimiter: CharSequence, parts: Iterable<*>): String =
        parts.joinToString(delimiter.toString()) { it?.toString() ?: "" }
}
