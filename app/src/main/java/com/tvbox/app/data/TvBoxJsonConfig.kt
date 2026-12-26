package com.tvbox.app.data

import android.os.Build
import com.tvbox.app.domain.CustomVideoApiLine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.TlsVersion
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.conscrypt.Conscrypt
import java.io.IOException
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

private const val MAX_TVBOX_CONFIG_BYTES = 2L * 1024L * 1024L
private val tvBoxConfigJson = Json {
    ignoreUnknownKeys = true
    isLenient = true
    coerceInputValues = true
}

@Serializable
private data class TvBoxJsonRoot(
    val sites: List<TvBoxJsonSite> = emptyList(),
)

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
    return "$withoutQuery/"
}

private fun defaultSystemTrustManager(): X509TrustManager {
    val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
    factory.init(null as KeyStore?)
    return factory.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull()
        ?: throw IllegalStateException("系统未提供可用的 X509 证书验证器。")
}

private fun conscryptTlsContext(trustManager: X509TrustManager): SSLContext {
    val context = SSLContext.getInstance("TLS", Conscrypt.newProvider())
    context.init(null, arrayOf<TrustManager>(trustManager), SecureRandom())
    return context
}

private fun tvBoxConfigClientBuilder(): OkHttpClient.Builder {
    val builder = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)

    // Android 7.0/7.1 may have incomplete TLS provider support for modern HTTPS hosts.
    // Use Conscrypt + TLS 1.2 + HTTP/1.1 only for this JSON-config client.
    if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.N_MR1) {
        val systemTrustManager = defaultSystemTrustManager()
        val tls12 = ConnectionSpec.Builder(ConnectionSpec.MODERN_TLS)
            .tlsVersions(TlsVersion.TLS_1_2)
            .build()
        builder
            .sslSocketFactory(conscryptTlsContext(systemTrustManager).socketFactory, systemTrustManager)
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectionSpecs(listOf(tls12, ConnectionSpec.CLEARTEXT))
    }
    return builder
}

private val tvBoxConfigClient: OkHttpClient by lazy { tvBoxConfigClientBuilder().build() }

/**
 * Certificate-chain fallback is isolated to the JSON configuration request.
 * Hostname verification remains OkHttp's default, and redirects are disabled on the
 * fallback client so trust relaxation cannot spill over to another host.
 */
private fun buildTvBoxConfigFallbackClient(): OkHttpClient {
    val trustAllChain = object : X509TrustManager {
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
    }
    val builder = tvBoxConfigClient.newBuilder()
        .sslSocketFactory(conscryptTlsContext(trustAllChain).socketFactory, trustAllChain)
        .followRedirects(false)
        .followSslRedirects(false)
        // Intentionally retain the default hostname verifier.
    if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.N_MR1) {
        val tls12 = ConnectionSpec.Builder(ConnectionSpec.MODERN_TLS)
            .tlsVersions(TlsVersion.TLS_1_2)
            .build()
        builder
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectionSpecs(listOf(tls12, ConnectionSpec.CLEARTEXT))
    }
    return builder.build()
}

/** Imports TVBox JSON sites that use the standard MacCMS/Vod API (type=1). */
internal suspend fun fetchTvBoxJsonApiLines(configUrl: String): List<CustomVideoApiLine> =
    withContext(Dispatchers.IO) {
        val url = configUrl.trim().toHttpUrlOrNull()
            ?: throw IllegalArgumentException("请输入有效的 TVBox JSON 配置网址。")
        require(url.scheme == "https" || url.scheme == "http") {
            "配置网址必须使用 HTTP 或 HTTPS。"
        }
        require(url.username.isEmpty() && url.encodedPassword.isEmpty()) {
            "配置网址不能包含账号密码。"
        }
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .build()
        val response = try {
            tvBoxConfigClient.newCall(request).execute()
        } catch (error: SSLHandshakeException) {
            android.util.Log.w(
                "TvBoxJsonConfig",
                "strict_tls_handshake_failed; retrying only this JSON config request with Conscrypt and certificate-chain fallback",
                error,
            )
            buildTvBoxConfigFallbackClient().newCall(request).execute()
        }
        response.use {
            if (!it.isSuccessful) throw IOException("配置下载失败：HTTP ${it.code}")
            val body = it.body ?: throw IOException("配置文件内容为空。")
            val source = body.source()
            if (source.request(MAX_TVBOX_CONFIG_BYTES + 1)) {
                throw IOException("配置文件超过 2 MB，已停止导入。")
            }
            val raw = source.readUtf8().trimStart('\\uFEFF')
            val root = runCatching {
                tvBoxConfigJson.decodeFromString<TvBoxJsonRoot>(raw)
            }.getOrElse {
                throw IllegalArgumentException("不是有效的 TVBox JSON 配置，或缺少 sites 站点列表。", it)
            }
            val lines = root.sites.asSequence()
                .filter { site -> site.type == 1 }
                .mapNotNull { site ->
                    val name = site.name.trim().take(60)
                    val apiUrl = normalizeTvBoxSiteApiUrl(site.api) ?: return@mapNotNull null
                    if (name.isBlank()) return@mapNotNull null
                    val stableKey = site.key.trim().ifBlank { apiUrl }
                    val id = "tvbox_" + stableKey.hashCode().toUInt().toString(16)
                    CustomVideoApiLine(id = id, name = name, baseUrl = apiUrl)
                }
                .distinctBy { line -> line.baseUrl.lowercase() }
                .take(100)
                .toList()
            if (lines.isEmpty()) {
                throw IllegalArgumentException(
                    "配置中没有可用的 MacCMS 影视站点（type=1）。其他类型暂不支持。",
                )
            }
            lines
        }
    }
