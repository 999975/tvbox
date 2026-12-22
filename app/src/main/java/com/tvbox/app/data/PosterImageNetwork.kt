package com.tvbox.app.data

import android.content.Context
import coil.Coil
import coil.ImageLoader
import okhttp3.OkHttpClient
import java.io.IOException
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Network compatibility for poster downloads only. Video, API and room clients are untouched.
 */
internal object PosterImageNetwork {
    private const val JYFT_HOST = "static.jyft.tv"
    private const val JYFT_REFERER = "https://jyft.tv/"
    private const val BROWSER_USER_AGENT =
        "Mozilla/5.0 (Linux; Android 7.0) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

    lateinit var imageLoader: ImageLoader
        private set

    fun install(context: Context) {
        val fallbackClient = buildLegacyCertificateFallbackClient()
        val imageClient = OkHttpClient.Builder()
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
                } catch (firstError: SSLHandshakeException) {
                    // Retry only poster-image requests. Video, API and room clients are separate.
                    android.util.Log.e(
                        "TVBoxImage",
                        "poster_tls_first_failed host=$host ${describeFailure(firstError)}",
                        firstError,
                    )
                    try {
                        fallbackClient.newCall(compatibleRequest).execute()
                    } catch (retryError: Exception) {
                        val first = describeFailure(firstError)
                        val retry = describeFailure(retryError)
                        val combined = IOException(
                            "首次TLS握手失败：$first\\n兼容重试失败：$retry",
                            retryError,
                        )
                        combined.addSuppressed(firstError)
                        android.util.Log.e(
                            "TVBoxImage",
                            "poster_tls_retry_failed host=$host first=[$first] retry=[$retry]",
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


    private fun describeFailure(error: Throwable): String {
        var current: Throwable? = error
        var depth = 0
        val parts = mutableListOf<String>()
        while (current != null && depth < 6) {
            val message = current.message?.replace('\\n', ' ')?.take(180).orEmpty()
            parts += current.javaClass.simpleName + if (message.isNotBlank()) ": $message" else ""
            current = current.cause
            depth++
        }
        return parts.joinToString(" <- ")
    }

    private fun buildLegacyCertificateFallbackClient(): OkHttpClient {
        val trustManager = object : X509TrustManager {
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        }
        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(null, arrayOf<TrustManager>(trustManager), SecureRandom())
        return OkHttpClient.Builder()
            .sslSocketFactory(sslContext.socketFactory, trustManager)
            // Keep the platform's default hostname verification.
            .build()
    }
}
