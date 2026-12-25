package eu.kanade.tachiyomi.network

import eu.kanade.tachiyomi.App
import okhttp3.brotli.BrotliInterceptor
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NetworkHelperTest {
    @Test
    fun `default client matches current Mihon extension contract`() {
        val client = NetworkHelper(App()).client
        val interceptors = client.interceptors.map { it.javaClass.simpleName }
        val networkInterceptors = client.networkInterceptors

        assertTrue("UncaughtExceptionInterceptor" in interceptors)
        assertTrue("UserAgentInterceptor" in interceptors)
        assertTrue("CloudflareInterceptor" in interceptors)
        assertFalse("MangaFireProtectionInterceptor" in interceptors)
        assertFalse(
            networkInterceptors.any {
                it.javaClass.simpleName == "IgnoreGzipInterceptor"
            },
        )
        assertFalse(networkInterceptors.any { it is BrotliInterceptor })
    }
}

class IosEncodingsTest {
    @Test
    fun stripsOnlyUnavailableNativeCompression() {
        kotlin.test.assertEquals("gzip, br;q=0.9", iosEncodings(listOf("gzip, Zstd", "br;q=0.9")))
        kotlin.test.assertEquals("identity", iosEncodings(listOf("zstd;q=1")))
        kotlin.test.assertEquals("*, zstd;q=0", iosEncodings(listOf("*")))
    }
}

class VerificationPageTest {
    @Test
    fun onlyTheSiteVerificationPageTriggersSignIn() {
        val url =
            okhttp3.HttpUrl
                .Builder()
                .scheme("https")
                .host("mangadex.org")
                .addPathSegments("edge/challenge")
                .build()
        assertTrue(isVerificationPage(url, "text/html; charset=utf-8"))
        assertFalse(isVerificationPage(url, "application/json"))
        assertFalse(isVerificationPage(url.newBuilder().host("other.test").build(), "text/html"))
        assertFalse(isVerificationPage(url.newBuilder().encodedPath("/").build(), "text/html"))
    }
}
