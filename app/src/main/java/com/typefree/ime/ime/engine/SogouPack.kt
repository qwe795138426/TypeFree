package com.typefree.ime.ime.engine

import com.typefree.core.ime.importer.ScelDictionary
import com.typefree.core.offline.OfflineMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.InputStream
import java.util.concurrent.TimeUnit

/** Public download links from the Sogou cell dictionary catalogue. No cookies or app credentials. */
internal enum class SogouPack(val id: Int, val title: String) {
    TRENDING(4, "网络流行新词"),
    TECH(15117, "计算机词汇大全【官方推荐】"),
    IDIOMS(15097, "成语俗语【官方推荐】");

    val table get() = "cn_dicts/sogou_$id"
    val url get() = "https://pinyin.sogou.com/d/dict/download_cell.php".toHttpUrl().newBuilder()
        .addQueryParameter("id", id.toString()).addQueryParameter("name", title)
        .addQueryParameter("f", "detail").build()

    fun parse(stream: InputStream) = ScelDictionary.convert(stream, table, title)

    suspend fun fetch(mode: OfflineMode): String = runInterruptible(Dispatchers.IO) {
        check(mode != OfflineMode.OFFLINE_ONLY) { "纯离线模式下无法下载" }
        http.newCall(Request.Builder().url(url).build()).execute().use { response ->
            check(response.code == 200) { "搜狗词库服务返回 HTTP ${response.code}" }
            val body = checkNotNull(response.body)
            check(body.contentLength() <= 8L * 1024 * 1024 && body.contentType()?.type != "text") { "词库响应格式不正确" }
            parse(body.byteStream())
        }
    }

    companion object {
        private val http by lazy {
            OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
                .retryOnConnectionFailure(false).callTimeout(35, TimeUnit.SECONDS).build()
        }
    }
}
