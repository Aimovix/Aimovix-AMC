package com.agent.mobile.data.network

import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class WebFetcherTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun htmlIsConvertedToText() {
        val text = WebFetcher.htmlToText(
            "<html><head><title>x</title><style>.a{}</style></head><body><h1>Hello</h1>" +
                "<script>alert(1)</script><p>Tom &amp; Jerry&nbsp;&#169;</p><a href=\"https://e.com\">Link</a></body></html>"
        )
        assertTrue(text.contains("Hello"))
        assertTrue(text.contains("Tom & Jerry ©"))
        assertTrue(text.contains("Link (https://e.com)"))
        assertFalse(text.contains("alert"))
        assertFalse(text.contains(".a{}"))
    }

    @Test
    fun fetchReturnsReadableBody() = runTest {
        server.enqueue(MockResponse().setHeader("Content-Type", "text/html").setBody("<p>Weather: sunny</p>"))
        val result = WebFetcher().fetch(server.url("/w").toString())
        assertTrue(result.ok)
        assertTrue(result.text.contains("Weather: sunny"))
    }

    @Test
    fun httpErrorsAreReported() = runTest {
        server.enqueue(MockResponse().setResponseCode(404).setBody("missing"))
        val result = WebFetcher().fetch(server.url("/x").toString())
        assertFalse(result.ok)
        assertEquals(404, result.statusCode)
    }

    @Test
    fun nonHttpUrlsAreRejected() = runTest {
        assertFalse(WebFetcher().fetch("file:///etc/passwd").ok)
    }

    /** #37: cleartext is only allowed to this device, so other hosts are fetched over https. */
    @Test
    fun httpToOtherHostsIsUpgradedToHttps() {
        assertEquals("https://example.com/a?b=1", WebFetcher.upgradeUrl("http://example.com/a?b=1"))
        assertEquals("https://user@example.com:8080/x", WebFetcher.upgradeUrl("http://user@example.com:8080/x"))
        assertEquals("http://localhost:8080/v1", WebFetcher.upgradeUrl("http://localhost:8080/v1"))
        assertEquals("http://127.0.0.1:8765", WebFetcher.upgradeUrl("http://127.0.0.1:8765"))
        assertEquals("https://example.com", WebFetcher.upgradeUrl("https://example.com"))
    }

    /** `<header>` starts like `<head>`; its content (often the page's headline) must not be cut out. */
    @Test
    fun headerElementsAreNotDroppedWithTheHead() {
        val text = WebFetcher.htmlToText(
            "<html><head><title>x</title></head><body><header><h1>Breaking news</h1></header><p>Story</p>" +
                "<header>Second</header></body></html>"
        )
        assertTrue(text, text.contains("Breaking news"))
        assertTrue(text, text.contains("Story"))
        assertTrue(text, text.contains("Second"))
    }

    @Test
    fun entitiesAreDecodedOnce() {
        assertEquals("It's 5 € – ä", HtmlEntities.decode("It&#x27;s 5 &euro; &ndash; &auml;"))
        assertEquals("An escaped entity stays readable", "&lt;b>", HtmlEntities.decode("&amp;lt;b&gt;"))
        assertEquals("&unknown; &#0; &#x110000;", HtmlEntities.decode("&unknown; &#0; &#x110000;"))
        assertEquals("😀", HtmlEntities.decode("&#x1F600;"))
    }

    @Test
    fun theCharsetNamedInThePageIsUsed() = runTest {
        val page = "<html><head><meta charset=\"iso-8859-1\"></head><body>Grüße</body></html>"
        val body = okio.Buffer().write(page.toByteArray(Charsets.ISO_8859_1))
        server.enqueue(MockResponse().setHeader("Content-Type", "text/html").setBody(body))
        assertTrue(WebFetcher().fetch(server.url("/old").toString()).text.contains("Grüße"))
    }
}
