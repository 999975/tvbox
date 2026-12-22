package com.tvbox.app.data

import android.content.Context
import coil.Coil
import coil.ImageLoader
import okhttp3.OkHttpClient
import okhttp3.Protocol
import org.conscrypt.Conscrypt
import java.io.IOException
import java.net.SocketException
import java.security.SecureRandom
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/**
 * Uses a modern, image-only TLS provider for legacy Android devices.
 * Video, API and VideoTogether clients keep their existing network configuration.
 */
internal object PosterImageNetwork {
    private const val JYFT_HOST = "static.jyft.tv"
    private const val JYFT_REFERER = "https://jyft.tv/"
    private const val BROWSER_USER_AGENT =
        "Mozilla/5.0 (Linux; Android 7.0) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

    lateinit var imageLoader: ImageLoader
        private set

    fun install(context: Context) {
        val tlsContext = createConscryptTlsContext()
        // Keep the legacy-device transport workaround limited to poster traffic.
        val strictClient = OkHttpClient.Builder()
            .protocols(listOf(Protocol.HTTP_1_1))
            .sslSocketFactory(tlsContext.socketFactory, platformTrustManager())
            .build()

        val imageClient = strictClient.newBuilder()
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
                    if (!isConnectionReset(firstError)) {
                        throw firstError
                    }
                    android.util.Log.w(
                        "TVBoxImage",
                        "poster_connection_reset_retry host=$host ${describeFailure(firstError)}",
                        firstError,
                    )
                    try {
                        // One fresh connection, same strict TLS validation and HTTP/1.1.
                        strictClient.newCall(compatibleRequest).execute()
                    } catch (retryError: IOException) {
                        val combined = IOException(
                            "图片连接重置，严格HTTPS重试仍失败：首次=${describeFailure(firstError)}；重试=${describeFailure(retryError)}",
                            retryError,
                        )
                        combined.addSuppressed(firstError)
                        android.util.Log.e(
                            "TVBoxImage",
                            "poster_connection_reset_retry_failed host=$host",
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

    private fun createConscryptTlsContext(): SSLContext {
        val context = SSLContext.getInstance("TLS", Conscrypt.newProvider())
        context.init(null, null, SecureRandom())
        return context
    }

    private fun platformTrustManager(): X509TrustManager {
        val factory = javax.net.ssl.TrustManagerFactory.getInstance(
            javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm(),
        )
        factory.init(null as java.security.KeyStore?)
        return factory.trustManagers.filterIsInstance<X509TrustManager>().first()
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
            val message = current.message?.replace('\n', ' ')?.take(180).orEmpty()
            parts += current.javaClass.simpleName + if (message.isNotBlank()) ": $message" else ""
            current = current.cause
            depth++
        }
        return parts.joinToString(" <- ")
    }
}
