package io.legado.app.utils

import com.google.gson.Gson
import com.google.gson.GsonBuilder

/** yuedu-pro 的 INITIAL_GSON 等价物（JVM 引擎统一序列化入口） */
val GSON: Gson = GsonBuilder().disableHtmlEscaping().serializeNulls().create()
