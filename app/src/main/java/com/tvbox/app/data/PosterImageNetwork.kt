package com.tvbox.app.data

import android.content.Context
import android.os.Build
import coil.Coil
import coil.ImageLoader
import okhttp3.ConnectionPool
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.TlsVersion
import org.conscrypt.Conscrypt
import java.io.IOException
import java.net.SocketException
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Legacy poster-only TLS compatibility.
 *
 * Certificate-chain validation is bypassed for image requests only. OkHttp's
 * default hostname verification remains enabled. Video, API and VideoTogether
 * clients are not changed.
 */
internal object PosterImageNetwork {
    private const val JYFT_HOST = "static.jyft.tv"
    private const val JYFT_REFERER = "https://jyft.tv/"
    private const val BROWSER_USER_AGENT =
        "Mozilla/5.0 (Linux; Android 7.0) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

    lateinit var imageLoader: ImageLoader
        private set

    fun install(context: Context) {
        val trustAllManager = posterTrustAllManager()
        val tlsContext = createConscryptTlsContext(trustAllManager)

        // TrustAll is intentionally scoped to this dedicated poster-only client.
        // Hostname verification is left at OkHttp's secure default.
        // Android 7.0/7.1 devices can fail TLS negotiation with some image hosts.
        // Pin only this poster client to TLS 1.2 on API 24-25; newer Android
        // versions retain their normal TLS negotiation.
        val posterBuilder = OkHttpClient.Builder()
            .protocols(listOf(Protocol.HTTP_1_1))
            .sslSocketFactory(tlsContext.socketFactory, trustAllManager)

        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.N_MR1) {
            val tls12Only = ConnectionSpec.Builder(ConnectionSpec.MODERN_TLS)
                .tlsVersions(TlsVersion.TLS_1_2)
                .build()
            posterBuilder.connectionSpecs(
                listOf(tls12Only, ConnectionSpec.CLEARTEXT)
            )
        }

        val posterClient = posterBuilder.build()

        // A reset retry must not reuse a possibly stale pooled connection.
        // This isolated pool also prevents the retry from affecting normal poster requests.
        val resetRetryClient = posterClient.newBuilder()
            .connectionPool(ConnectionPool(0, 1, TimeUnit.MILLISECONDS))
            .retryOnConnectionFailure(true)
            .build()

        val imageClient = posterClient.newBuilder()
            .addInterceptor { chain ->
                val request = chain.request()
                val host = request.url.host.lowercase()
                val requestBuilder = request.newBuilder()
                    .header("User-Agent", BROWSER_USER_AGENT)
                if (host == JYFT_HOST || host.endsWith(".$JYFT_HOST")) {
                    requestBuilder.header("Referer", JYFT_REFERER)
                }
                val compatibleRequest = requestBuilder.build()
                try {
                    chain.proceed(compatibleRequest)
                } catch (firstError: IOException) {
                    if (!isConnectionReset(firstError)) throw firstError
                    android.util.Log.w(
                        "TVBoxImage",
                        "poster_connection_reset_retry_fresh_connection host=$host ${describeFailure(firstError)}",
                        firstError,
                    )
                    try {
                        resetRetryClient.newCall(compatibleRequest).execute()
                    } catch (retryError: IOException) {
                        val combined = IOException(
                            "图片连接重置，海报专用全新连接重试仍失败：首次=${describeFailure(firstError)}；重试=${describeFailure(retryError)}",
                            retryError,
                        )
                        combined.addSuppressed(firstError)
                        android.util.Log.e(
                            "TVBoxImage",
                            "poster_connection_reset_fresh_retry_failed host=$host",
                            combined,
                        )
                        throw combined
                    }
                }
            }
            .build()

        imageLoader = ImageLoader.Builder(context.applicationContext)
            .okHttpClient { imageClient }
            .build()
        Coil.setImageLoader(imageLoader)
    }

    private fun createConscryptTlsContext(trustManager: X509TrustManager): SSLContext {
        val context = SSLContext.getInstance("TLS", Conscrypt.newProvider())
        context.init(null, arrayOf<TrustManager>(trustManager), SecureRandom())
        return context
    }

    private fun posterTrustAllManager(): X509TrustManager = object : X509TrustManager {
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
    }

    private fun isConnectionReset(error: Throwable): Boolean {
        var current: Throwable? = error
        var depth = 0
        while (current != null && depth < 8) {
            if (current is SocketException) {
                val message = current.message.orEmpty().lowercase()
                if (message.contains("reset") || message.contains("abort")) return true
            }
            val message = current.message.orEmpty().lowercase()
            if (message.contains("connection reset") ||
                message.contains("connection aborted") ||
                message.contains("software caused connection abort")
            ) return true
            current = current.cause
            depth++
        }
        return false
    }

    private fun describeFailure(error: Throwable): String {
        var current: Throwable? = error
        var depth = 0
        val parts = mutableListOf<String>()
        while (current != null && depth < 6) {
            val message = current.message?.replace("\\n", " ")?.take(180).orEmpty()
            parts += current.javaClass.simpleName + if (message.isNotBlank()) ": $message" else ""
            current = current.cause
            depth++
        }
        return parts.joinToString(" <- ")
    }
}