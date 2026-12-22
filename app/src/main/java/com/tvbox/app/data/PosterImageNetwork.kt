package com.tvbox.app.data

import android.content.Context
import coil.Coil
import coil.ImageLoader
import okhttp3.OkHttpClient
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
    private const val HIMAgE_HOST = "himage.com"
    private const val FEILIAC_HOST = "web.feiliac.vip"
    private const val BROWSER_USER_AGENT =
        "Mozilla/5.0 (Linux; Android 7.0) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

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
                } catch (error: SSLHandshakeException) {
                    // Retry without chain validation only for the two confirmed poster hosts.
                    // OkHttp's default hostname verifier remains enabled.
                    val isHimage = host == HIMAgE_HOST || host.endsWith(".$HIMAgE_HOST")
                    val isFeiliac = host == FEILIAC_HOST || host.endsWith(".$FEILIAC_HOST")
                    if (!isHimage && !isFeiliac) throw error
                    android.util.Log.w("TVBoxImage", "Poster TLS chain validation failed; retrying $host with compatibility trust", error)
                    fallbackClient.newCall(compatibleRequest).execute()
                }
            }
            .build()

        Coil.setImageLoader(
            ImageLoader.Builder(context.applicationContext)
                .okHttpClient { imageClient }
                .build(),
        )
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
