package eu.kanade.tachiyomi.network

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

import android.content.Context
import eu.kanade.tachiyomi.network.interceptor.CloudflareInterceptor
import eu.kanade.tachiyomi.network.interceptor.MegaPlayCompatInterceptor
import eu.kanade.tachiyomi.network.interceptor.UncaughtExceptionInterceptor
import eu.kanade.tachiyomi.network.interceptor.UserAgentInterceptor
import eu.kanade.tachiyomi.network.interceptor.WebViewCloudflareSolver
import mextensionserver.BuildConfig
import okhttp3.Cache
import okhttp3.Cookie
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class NetworkHelper(
    val context: Context,
) {
    val cookieJar = MemoryCookieJar()

    private val clientDelegate =
        lazy {
            val builder =
                OkHttpClient
                    .Builder()
                    .cookieJar(cookieJar)
                    .addInterceptor(UncaughtExceptionInterceptor())
                    .addInterceptor(UserAgentInterceptor(::userAgentFor))
                    .addInterceptor(
                        CloudflareInterceptor(
                            ::cloudflareProxyUrlProvider,
                            ::setSolvedUA,
                            cookieJar::addAll,
                            WebViewCloudflareSolver(context, cookieJar),
                        ),
                    ).addInterceptor(MegaPlayCompatInterceptor())
                    .connectTimeout(30, TimeUnit.SECONDS)
                    .readTimeout(30, TimeUnit.SECONDS)
                    .callTimeout(2, TimeUnit.MINUTES)
                    .cache(
                        Cache(
                            directory = Files.createTempDirectory("m_network_cache").toFile(),
                            maxSize = 5L * 1024 * 1024, // 5 MiB
                        ),
                    )
            // APKs add compression interceptors after this client is created. Only a
            // network interceptor sees the final list of encodings sent to the site.
            if (BuildConfig.IOS_RUNTIME) {
                builder.addNetworkInterceptor { chain ->
                    val request = chain.request()
                    val accepted = request.headers("Accept-Encoding")
                    if (accepted.isEmpty()) {
                        chain.proceed(request)
                    } else {
                        chain.proceed(request.newBuilder().header("Accept-Encoding", iosEncodings(accepted)).build())
                    }
                }
            }
            builder.addInterceptor { chain ->
                val response = chain.proceed(chain.request())
                if (isVerificationPage(response.request.url, response.header("Content-Type"))) {
                    response.close()
                    throw VerificationRequired(response.request.url.toString())
                }
                response
            }
            builder.build()
        }

    val client by clientDelegate

    val cloudflareClient by lazy {
        client
    }

    private val initialUserAgent: String =
        System.getProperty("http.agent").takeUnless { it.isNullOrBlank() }
            ?: DEFAULT_USER_AGENT

    @Volatile
    private var defaultUserAgent = initialUserAgent
    private var deviceCookies: List<Cookie>? = null

    // ExtensionInstanceCache serializes calls to a source. Keep site-issued
    // cookies between pages, but discard derived sessions on logout/account change.
    internal fun replaceDeviceSession(
        cookies: List<Cookie>,
        userAgent: String?,
    ) {
        if (cookies != deviceCookies) {
            cookieJar.clear()
            solvedUserAgents.clear()
            if (clientDelegate.isInitialized()) client.cache?.evictAll()
            cookies.forEach(cookieJar::addCookie)
            deviceCookies = cookies
        }
        defaultUserAgent = initialUserAgent
        if (cookies.isNotEmpty() && userAgent != null) setUA(userAgent)
    }

    internal fun useLegacySession() {
        if (deviceCookies == null) return
        replaceDeviceSession(emptyList(), null)
        deviceCookies = null
    }

    fun setUA(ua: String) {
        val trimmed = ua.trim()
        if (trimmed.isNotEmpty() && !trimmed.startsWith("Dart/", ignoreCase = true)) {
            defaultUserAgent = trimmed
        }
    }

    fun defaultUserAgentProvider() = defaultUserAgent

    // A Cloudflare clearance cookie is only accepted with the user-agent that
    // solved the challenge, while clients send their own with every call. A
    // solved host keeps the solver's, or each request is challenged again.
    private val solvedUserAgents = ConcurrentHashMap<String, String>()

    fun setSolvedUA(
        host: String,
        ua: String,
    ) {
        solvedUserAgents[host] = ua
    }

    fun userAgentFor(url: HttpUrl) = solvedUserAgents[url.host] ?: defaultUserAgent

    fun hasSolvedClearance(host: String): Boolean = solvedUserAgents.containsKey(host)

    private var cloudflareProxyUrl: String = ""

    /** URL of a FlareSolverr- / Byparr-compatible proxy, or "" to disable. */
    fun setCloudflareProxyUrl(url: String) {
        cloudflareProxyUrl = url
    }

    fun cloudflareProxyUrlProvider() = cloudflareProxyUrl

    companion object {
        const val DEFAULT_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:136.0) Gecko/20100101 Firefox/136.0"
    }
}

// Zstd needs a JNI library excluded from the iOS archive. Keep the APK's other
// codecs and quality weights, including an explicit opt-out for wildcards.
internal fun iosEncodings(headers: List<String>): String {
    val entries = headers.flatMap { it.split(',') }.map { it.trim() }.filter { it.isNotEmpty() }
    val supported = entries.filterNot { it.substringBefore(';').trim().equals("zstd", ignoreCase = true) }
    if (supported.any { it.substringBefore(';').trim() == "*" }) {
        return (supported + "zstd;q=0").joinToString(", ")
    }
    return supported.joinToString(", ").ifEmpty { "identity" }
}

// A successful HTML challenge redirect is not catalogue JSON. Let the reader
// offer the site's own verification page and wait for an explicit user action.
internal fun isVerificationPage(
    url: HttpUrl,
    contentType: String?,
): Boolean =
    url.isHttps &&
        url.host == "mangadex.org" &&
        url.encodedPath == "/edge/challenge" &&
        contentType?.substringBefore(';')?.trim().equals("text/html", ignoreCase = true)

internal class VerificationRequired(
    val page: String,
) : java.io.IOException("MangaDex requires verification. Open the site to continue.")
