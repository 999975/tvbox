package com.tvbox.app.data

import com.tvbox.app.domain.CustomVideoApiLine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.IOException
import java.util.concurrent.TimeUnit

private const val MAX_TVBOX_CONFIG_BYTES = 2L * 1024L * 1024L
private val tvBoxConfigJson = Json { ignoreUnknownKeys = true; isLenient = true; coerceInputValues = true }

@Serializable
private data class TvBoxJsonRoot(val sites: List<TvBoxJsonSite> = emptyList())

@Serializable
private data class TvBoxJsonSite(
    val key: String = "",
    val name: String = "",
    val type: Int = 0,
    val api: String = "",
)

private fun normalizeTvBoxSiteApiUrl(rawUrl: String): String? {
    val trimmed = rawUrl.trim()
    val parsed = trimmed.toHttpUrlOrNull() ?: return null
    if (parsed.scheme != "http" && parsed.scheme != "https") return null
    if (parsed.username.isNotEmpty() || parsed.encodedPassword.isNotEmpty()) return null
    val withoutQuery = trimmed.substringBefore('?').substringBefore('#').trimEnd('/')
    if (withoutQuery.length <= "http://".length) return null
    return "${'
    .connectTimeout(10, TimeUnit.SECONDS)
    .readTimeout(15, TimeUnit.SECONDS)
    .callTimeout(20, TimeUnit.SECONDS)
    .followRedirects(true)
    .build()

/** Imports TVBox JSON sites that use the standard MacCMS/Vod API (type=1). */
internal suspend fun fetchTvBoxJsonApiLines(configUrl: String): List<CustomVideoApiLine> =
    withContext(Dispatchers.IO) {
        val url = configUrl.trim().toHttpUrlOrNull()
            ?: throw IllegalArgumentException("请输入有效的 TVBox JSON 配置网址。")
        require(url.scheme == "https" || url.scheme == "http") { "配置网址必须使用 HTTP 或 HTTPS。" }
        require(url.username.isEmpty() && url.encodedPassword.isEmpty()) { "配置网址不能包含账号密码。" }
        val request = Request.Builder().url(url).header("Accept", "application/json").build()
        tvBoxConfigClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("配置下载失败：HTTP ${response.code}")
            val body = response.body ?: throw IOException("配置文件内容为空。")
            val source = body.source()
            if (source.request(MAX_TVBOX_CONFIG_BYTES + 1)) {
                throw IOException("配置文件超过 2 MB，已停止导入。")
            }
            val raw = source.readUtf8().trimStart('\uFEFF')
            val root = runCatching { tvBoxConfigJson.decodeFromString<TvBoxJsonRoot>(raw) }
                .getOrElse { throw IllegalArgumentException("不是有效的 TVBox JSON 配置，或缺少 sites 站点列表。", it) }
            val lines = root.sites.asSequence()
                .filter { it.type == 1 }
                .mapNotNull { site ->
                    val name = site.name.trim().take(60)
                    val apiUrl = normalizeTvBoxSiteApiUrl(site.api) ?: return@mapNotNull null
                    if (name.isBlank()) return@mapNotNull null
                    val stableKey = site.key.trim().ifBlank { apiUrl }
                    val id = "tvbox_" + stableKey.hashCode().toUInt().toString(16)
                    CustomVideoApiLine(id = id, name = name, baseUrl = apiUrl)
                }
                .distinctBy { it.baseUrl.lowercase() }
                .take(100)
                .toList()
            if (lines.isEmpty()) {
                throw IllegalArgumentException("配置中没有可用的 MacCMS 影视站点（type=1）。其他类型暂不支持。")
            }
            lines
        }
    }
}withoutQuery/"
}
private val tvBoxConfigClient = OkHttpClient.Builder()
    .connectTimeout(10, TimeUnit.SECONDS)
    .readTimeout(15, TimeUnit.SECONDS)
    .callTimeout(20, TimeUnit.SECONDS)
    .followRedirects(true)
    .build()

/** Imports TVBox JSON sites that use the standard MacCMS/Vod API (type=1). */
internal suspend fun fetchTvBoxJsonApiLines(configUrl: String): List<CustomVideoApiLine> =
    withContext(Dispatchers.IO) {
        val url = configUrl.trim().toHttpUrlOrNull()
            ?: throw IllegalArgumentException("请输入有效的 TVBox JSON 配置网址。")
        require(url.scheme == "https" || url.scheme == "http") { "配置网址必须使用 HTTP 或 HTTPS。" }
        require(url.username.isEmpty() && url.encodedPassword.isEmpty()) { "配置网址不能包含账号密码。" }
        val request = Request.Builder().url(url).header("Accept", "application/json").build()
        tvBoxConfigClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("配置下载失败：HTTP ${response.code}")
            val body = response.body ?: throw IOException("配置文件内容为空。")
            val source = body.source()
            if (source.request(MAX_TVBOX_CONFIG_BYTES + 1)) {
                throw IOException("配置文件超过 2 MB，已停止导入。")
            }
            val raw = source.readUtf8().trimStart('\uFEFF')
            val root = runCatching { tvBoxConfigJson.decodeFromString<TvBoxJsonRoot>(raw) }
                .getOrElse { throw IllegalArgumentException("不是有效的 TVBox JSON 配置，或缺少 sites 站点列表。", it) }
            val lines = root.sites.asSequence()
                .filter { it.type == 1 }
                .mapNotNull { site ->
                    val name = site.name.trim().take(60)
                    val apiUrl = normalizeTvBoxSiteApiUrl(site.api) ?: return@mapNotNull null
                    if (name.isBlank()) return@mapNotNull null
                    val stableKey = site.key.trim().ifBlank { apiUrl }
                    val id = "tvbox_" + stableKey.hashCode().toUInt().toString(16)
                    CustomVideoApiLine(id = id, name = name, baseUrl = apiUrl)
                }
                .distinctBy { it.baseUrl.lowercase() }
                .take(100)
                .toList()
            if (lines.isEmpty()) {
                throw IllegalArgumentException("配置中没有可用的 MacCMS 影视站点（type=1）。其他类型暂不支持。")
            }
            lines
        }
    }
