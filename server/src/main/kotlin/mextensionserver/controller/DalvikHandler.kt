package mextensionserver.controller

import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.network.VerificationRequired
import eu.kanade.tachiyomi.source.online.HttpSource
import fi.iki.elonen.NanoHTTPD
import io.github.oshai.kotlinlogging.KotlinLogging
import mextensionserver.impl.MExtensionServerLoader
import mextensionserver.impl.MihonInvoker
import mextensionserver.model.DataBody
import mextensionserver.webview.RemoteWebViewBridge
import mextensionserver.webview.RemoteWebViewCookies
import okhttp3.Cookie
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import xyz.nulldev.androidcompat.ToastQueue
import java.util.Base64

class DalvikHandler {
    private val objectMapper get() = JsonResponses.mapper

    fun serve(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response =
        try {
            // Parse JSON body first to get extension data
            val body = mutableMapOf<String, String>()
            session.parseBody(body)
            val json = body["postData"] ?: throw IllegalArgumentException("No JSON body")

            // Deserialize DataBody
            val dataBody = objectMapper.readValue(json, DataBody::class.java)

            // NanoHTTPD lower-cases header names.
            RemoteWebViewBridge.configure(
                port = session.headers[RemoteWebViewBridge.PORT_HEADER]?.toIntOrNull(),
                token = session.headers[RemoteWebViewBridge.TOKEN_HEADER],
            )

            val invocation =
                MExtensionServerLoader.invokeWithExtension(dataBody.data, dataBody.extensionId) { loadedExtension ->
                    val selectedSource = MihonInvoker.selectSource(loadedExtension.sources, dataBody)
                    MihonInvoker.preparePreferences(dataBody, selectedSource)

                    // Get domain from source
                    val domain =
                        selectedSource.let { source ->
                            try {
                                val baseUrl = source.javaClass.getMethod("getBaseUrl").invoke(source) as String
                                java.net.URI(baseUrl).host
                            } catch (e: Exception) {
                                logger.error(e) { "Error getting domain from source" }
                                null
                            }
                        } ?: "localhost"
                    val cleanDomain = domain.removePrefix("www.").removePrefix(".")

                    val network =
                        selectedSource.let { source ->
                            when (source) {
                                is HttpSource -> source.network
                                is AnimeHttpSource -> source.network
                                else -> null
                            }
                        }

                    if (session.headers["x-hardlytracking-session"] == "1") {
                        if (selectedSource is HttpSource && dataBody.sourceId != null) {
                            require(dataBody.sourceId == selectedSource.id.toString()) { "Source ID mismatch" }
                            val site = session.headers[SOURCE_BASE_URL_HEADER]?.toHttpUrlOrNull()
                            val cookies =
                                if (site != null && site.host == selectedSource.baseUrl.toHttpUrlOrNull()?.host) {
                                    deviceCookies(site, session.headers["x-hardlytracking-cookies"])
                                } else {
                                    emptyList()
                                }
                            selectedSource.network.replaceDeviceSession(cookies, session.headers["x-hardlytracking-user-agent"])
                        }
                    } else {
                        network?.useLegacySession()
                        val ua = (session.headers["user-agent"] ?: session.headers["User-Agent"])?.trim()
                        if (!ua.isNullOrEmpty() && !ua.startsWith("Dart/", ignoreCase = true)) {
                            network?.setUA(ua)
                        }

                        // Intercept Cookie header and save to the legacy client jar
                        val cookies =
                            (session.headers["cookie"] ?: session.headers["Cookie"])
                                ?.let { cookieHeader ->
                                    cookieHeader
                                        .split(";")
                                        .mapNotNull { cookieStr ->
                                            val trimmed = cookieStr.trim()
                                            val parts = trimmed.split("=", limit = 2)
                                            if (parts.size == 2) {
                                                val name = parts[0].trim()
                                                val value = parts[1].trim()
                                                try {
                                                    Cookie
                                                        .Builder()
                                                        .name(name)
                                                        .value(value)
                                                        .domain(cleanDomain)
                                                        .path("/")
                                                        .build()
                                                } catch (_: Exception) {
                                                    null
                                                }
                                            } else {
                                                null
                                            }
                                        }.distinctBy { it.name }
                                }?.toList()

                        if (!cookies.isNullOrEmpty() && cleanDomain != "localhost") {
                            val httpUrl =
                                try {
                                    HttpUrl
                                        .Builder()
                                        .scheme("https")
                                        .host(cleanDomain)
                                        .build()
                                } catch (_: Exception) {
                                    null
                                }
                            if (httpUrl != null) {
                                network?.cookieJar?.addAll(httpUrl, cookies)
                            }
                        }
                    }

                    val cloudflareProxy =
                        (session.headers[CF_PROXY_HEADER] ?: session.headers["Cf-Proxy-Url"])
                    if (cloudflareProxy != null) {
                        network?.setCloudflareProxyUrl(cloudflareProxy)
                    }

                    val baseUrlHeader =
                        (session.headers[SOURCE_BASE_URL_HEADER] ?: session.headers["Source-Base-Url"])
                    val invocationBody =
                        if (baseUrlHeader.isNullOrBlank() || !dataBody.sourceBaseUrl.isNullOrBlank()) {
                            dataBody
                        } else {
                            dataBody.copy(sourceBaseUrl = baseUrlHeader)
                        }

                    RemoteWebViewCookies.withJar(network?.cookieJar) {
                        MihonInvoker.invokeMethod(loadedExtension, invocationBody)
                    }
                }

            // Serialize response
            val responseJson = objectMapper.writeValueAsString(invocation.result)

            JsonResponses
                .fixedLength(
                    NanoHTTPD.Response.Status.OK,
                    "application/json",
                    responseJson,
                ).apply {
                    addHeader("X-Mangayomi-Extension-Id", invocation.extensionId)
                    // Mangatan clients before 2026-11 read only this name.
                    addHeader("X-Mangatan-Extension-Id", invocation.extensionId)
                }
        } catch (e: LinkageError) {
            errorResponse(e)
        } catch (e: Exception) {
            errorResponse(e)
        }.withQueuedToasts()

    /** Headers are ASCII, so the JSON list of toasts travels as base64. */
    private fun NanoHTTPD.Response.withQueuedToasts(): NanoHTTPD.Response =
        apply {
            val toasts = ToastQueue.drain()
            if (toasts.isEmpty()) return@apply
            val json = objectMapper.writeValueAsString(toasts)
            addHeader(
                "X-Mangatan-Toasts",
                Base64.getEncoder().encodeToString(json.toByteArray(Charsets.UTF_8)),
            )
        }

    private fun errorResponse(error: Throwable): NanoHTTPD.Response {
        val verification = generateSequence(error) { it.cause }.take(12).filterIsInstance<VerificationRequired>().firstOrNull()
        if (verification != null) {
            val detail = mapOf("error" to verification.message, "code" to 401, "loginUrl" to verification.page)
            return JsonResponses.fixedLength(
                NanoHTTPD.Response.Status.UNAUTHORIZED,
                "application/json",
                objectMapper.writeValueAsString(detail),
            )
        }
        logger.error(error) { "Error handling request" }
        val status =
            when (error) {
                is MExtensionServerLoader.ExtensionNotLoadedException -> NanoHTTPD.Response.Status.CONFLICT
                is eu.kanade.tachiyomi.network.HttpException -> {
                    when (error.code) {
                        400 -> NanoHTTPD.Response.Status.BAD_REQUEST
                        401 -> NanoHTTPD.Response.Status.UNAUTHORIZED
                        403 -> NanoHTTPD.Response.Status.FORBIDDEN
                        404 -> NanoHTTPD.Response.Status.NOT_FOUND
                        429 -> NanoHTTPD.Response.Status.INTERNAL_ERROR
                        500 -> NanoHTTPD.Response.Status.INTERNAL_ERROR
                        else -> NanoHTTPD.Response.Status.INTERNAL_ERROR
                    }
                }
                else -> NanoHTTPD.Response.Status.INTERNAL_ERROR
            }
        val errorResponse =
            mapOf(
                "error" to (error.message ?: error.javaClass.simpleName),
                "code" to
                    when (error) {
                        is MExtensionServerLoader.ExtensionNotLoadedException -> 409
                        is eu.kanade.tachiyomi.network.HttpException -> error.code
                        else -> 500
                    },
            )
        val errorJson = objectMapper.writeValueAsString(errorResponse)
        return JsonResponses.fixedLength(
            status,
            "application/json",
            errorJson,
        )
    }

    companion object {
        // Created once: KotlinLogging derives the name from this lambda's class.
        private val logger = KotlinLogging.logger {}

        // A Cookie header carries no Domain/Path attributes. Never widen a grant
        // from www.example.com to example.com or forward HTTPS cookies over HTTP.
        internal fun deviceCookies(
            site: HttpUrl,
            header: String?,
        ): List<Cookie> =
            header
                .orEmpty()
                .split(';')
                .mapNotNull { pair ->
                    if ('=' !in pair) return@mapNotNull null
                    runCatching {
                        Cookie
                            .Builder()
                            .name(pair.substringBefore('=').trim())
                            .value(pair.substringAfter('=').trim())
                            .hostOnlyDomain(site.host)
                            .apply { if (site.isHttps) secure() }
                            .build()
                    }.getOrNull()
                }.distinctBy { it.name }

        /** Optional per-request FlareSolverr / Byparr URL, sent by the client. */
        const val CF_PROXY_HEADER = "cf-proxy-url"

        /** Identifies which source of a multi-source extension the call is for. */
        const val SOURCE_BASE_URL_HEADER = "source-base-url"
    }
}
