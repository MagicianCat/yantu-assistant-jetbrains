package com.taikang.yantu.platform

object WindowsPlatformConfig {
    enum class Environment(val id: String, val label: String, val webBaseUrl: String) {
        PRODUCTION("production", "正式服", "https://yanshu.tkpension.internal"),
        TEST("test", "测试服", "http://10.154.76.195");

        val apiBaseUrl: String get() = "$webBaseUrl/api/v1"
    }

    fun enabled(): Boolean = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
    fun selected(id: String): Environment? = Environment.values().firstOrNull { it.id == id }
}
