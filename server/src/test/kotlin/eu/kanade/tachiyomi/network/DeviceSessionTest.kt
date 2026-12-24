package eu.kanade.tachiyomi.network

import eu.kanade.tachiyomi.App
import mextensionserver.controller.DalvikHandler
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DeviceSessionTest {
    private val site = "https://www.example.org/".toHttpUrl()

    @Test
    fun deviceSessionIsLimitedToTheGrantedHost() {
        val network = NetworkHelper(App())
        val cookies = DalvikHandler.deviceCookies(site, "session=a=b; broken; token=t")
        network.replaceDeviceSession(cookies, "Login UA")
        assertEquals(listOf("a=b", "t"), network.cookieJar.loadForRequest(site).map { it.value })
        assertTrue(network.cookieJar.loadForRequest("https://example.org/".toHttpUrl()).isEmpty())
        assertTrue(network.cookieJar.loadForRequest("https://cdn.www.example.org/".toHttpUrl()).isEmpty())
        assertTrue(network.cookieJar.loadForRequest("http://www.example.org/".toHttpUrl()).isEmpty())
        assertEquals("Login UA", network.userAgentFor(site))
        network.useLegacySession()
        assertTrue(network.cookieJar.loadForRequest(site).isEmpty())
    }

    @Test
    fun revocationClearsDerivedCookiesAndRestoresTheSourceIdentity() {
        val network = NetworkHelper(App())
        val initial = network.userAgentFor(site)
        val cookies = DalvikHandler.deviceCookies(site, "session=a")
        network.replaceDeviceSession(cookies, "Login UA")
        network.cookieJar.addCookie(Cookie.parse(site, "derived=yes")!!)
        network.setSolvedUA(site.host, "Solved UA")
        network.replaceDeviceSession(cookies, "Login UA")
        assertEquals(2, network.cookieJar.loadForRequest(site).size)
        network.replaceDeviceSession(emptyList(), "Transport UA")
        assertTrue(network.cookieJar.loadForRequest(site).isEmpty())
        assertEquals(initial, network.userAgentFor(site))
    }
}
