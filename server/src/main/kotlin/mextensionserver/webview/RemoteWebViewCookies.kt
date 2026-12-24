package mextensionserver.webview

import android.webkit.CookieManager
import android.webkit.WebView
import eu.kanade.tachiyomi.network.NetworkHelper
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.put
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.Collections
import java.util.WeakHashMap

/**
 * Keeps the remote WebView's cookies and the extension's cookies the same
 * store, as on Android where the WebView `CookieManager` backs OkHttp too.
 *
 * Here they are two stores — `android.webkit.CookieManager` and the network
 * cookie jar — so both are pushed to the WebView before a load and both
 * receive what the WebView ends up with.
 */
internal object RemoteWebViewCookies {
    private val logger = KotlinLogging.logger {}

    // Cookies belong to the WebView's source session, not to whichever source
    // happens to be active on the thread that receives a host event.
    private val boundJars: MutableMap<WebView, CookieJar> =
        Collections.synchronizedMap(WeakHashMap())
    private val creationJar = ThreadLocal<CookieJar?>()

    /** Routes [view]'s outgoing loads and returned cookies through [cookieJar]. */
    fun bind(
        view: WebView,
        cookieJar: CookieJar,
    ) {
        boundJars[view] = cookieJar
    }

    /**
     * Runs [block] while WebViews it creates are bound to [cookieJar]. Used
     * around a source invocation so extension-created login WebViews share
     * that source's session too.
     */
    fun <T> withJar(
        cookieJar: CookieJar?,
        block: () -> T,
    ): T {
        if (cookieJar == null) return block()
        val previous = creationJar.get()
        creationJar.set(cookieJar)
        try {
            return block()
        } finally {
            if (previous == null) creationJar.remove() else creationJar.set(previous)
        }
    }

    /** Binds a newly created remote WebView to the invocation's session. */
    fun bindNew(view: WebView) {
        creationJar.get()?.let { boundJars[view] = it }
    }

    private fun jarFor(view: WebView?): CookieJar? =
        view?.let { boundJars[it] }
            ?: runCatching { Injekt.get<NetworkHelper>().cookieJar }.getOrNull()

    /** Cookies to install in the WebView before it loads [url]. */
    fun forUrl(
        url: String?,
        view: WebView? = null,
    ): JsonArray {
        val httpUrl = url?.toHttpUrlOrNull() ?: return JsonArray(emptyList())
        val cookies = linkedMapOf<String, Cookie>()

        // CookieManager only keeps name=value pairs for a URL; treat them as
        // host cookies so the WebView sends them back to the same site.
        runCatching { CookieManager.getInstance().getCookie(httpUrl.toString()) }
            .getOrNull()
            ?.split(";")
            ?.mapNotNull { pair ->
                val parts = pair.trim().split("=", limit = 2)
                val name = parts[0].trim()
                if (name.isEmpty()) return@mapNotNull null
                runCatching {
                    Cookie
                        .Builder()
                        .name(name)
                        .value(parts.getOrElse(1) { "" }.trim())
                        .hostOnlyDomain(httpUrl.host)
                        .path("/")
                        .build()
                }.getOrNull()
            }?.forEach { cookies[it.name] = it }

        // The jar's cookies carry their real attributes and win on conflicts.
        jarFor(view)?.loadForRequest(httpUrl)?.forEach { cookies[it.name] = it }

        return buildJsonArray {
            cookies.values.forEach { cookie ->
                addJsonObject {
                    put("name", cookie.name)
                    put("value", cookie.value)
                    put("domain", if (cookie.hostOnly) cookie.domain else ".${cookie.domain}")
                    put("path", cookie.path)
                    if (cookie.persistent) put("expiresDate", cookie.expiresAt)
                    put("isSecure", cookie.secure)
                    put("isHttpOnly", cookie.httpOnly)
                }
            }
        }
    }

    /** Stores cookies the WebView reported for [url] in both stores. */
    fun apply(
        url: String?,
        cookies: JsonArray?,
        view: WebView? = null,
    ) {
        if (cookies.isNullOrEmpty()) return
        val httpUrl = url?.toHttpUrlOrNull() ?: return
        val parsed = cookies.mapNotNull { (it as? JsonObject)?.toCookie(httpUrl) }
        if (parsed.isEmpty()) return

        jarFor(view)?.saveFromResponse(httpUrl, parsed)
        val cookieManager = runCatching { CookieManager.getInstance() }.getOrNull() ?: return
        parsed.forEach { cookie ->
            try {
                cookieManager.setCookie(httpUrl.toString(), cookie.toString())
            } catch (error: Exception) {
                logger.debug(error) { "CookieManager rejected ${cookie.name} for ${httpUrl.host}" }
            }
        }
    }

    private fun JsonObject.toCookie(url: HttpUrl): Cookie? {
        val name = string("name")?.takeIf { it.isNotEmpty() } ?: return null
        val domain = string("domain")?.trim()?.takeIf { it.isNotEmpty() }
        return try {
            Cookie
                .Builder()
                .name(name)
                .value(string("value") ?: "")
                .apply {
                    val host = domain?.removePrefix(".")
                    when {
                        host == null -> hostOnlyDomain(url.host)
                        domain.startsWith(".") -> domain(host)
                        else -> hostOnlyDomain(host)
                    }
                    path(string("path")?.takeIf { it.startsWith("/") } ?: "/")
                    long("expiresDate")?.takeIf { it > 0 }?.let(::expiresAt)
                    if (boolean("isSecure") == true) secure()
                    if (boolean("isHttpOnly") == true) httpOnly()
                }.build()
        } catch (error: IllegalArgumentException) {
            logger.debug(error) { "Ignoring malformed cookie $name from the WebView host" }
            null
        }
    }
}
