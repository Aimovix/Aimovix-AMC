package com.agent.mobile.data.network

import android.net.Uri
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.agent.mobile.ui.settings.components.AboutCard
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
class UpdateCheckTest {

    @get:Rule
    val compose = createComposeRule()

    private var sent: Request? = null

    private fun check(code: Int, body: String, installed: String = "1.9.0") = runBlocking {
        UpdateCheck(OkHttpClient.Builder().addInterceptor { chain ->
            sent = chain.request()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("")
                .body(body.toResponseBody()).build()
        }.build()).check(installed)
    }

    @Test
    fun aNewerReleaseIsFound() {
        assertEquals(UpdateCheck.Result.Available("1.10.0"), check(200, """{"tag_name":"v1.10.0"}"""))
        assertEquals(UpdateCheck.Result.UpToDate("1.9.0"), check(200, """{"tag_name":"v1.9.0"}"""))
        assertEquals("A newer own build is no downgrade", UpdateCheck.Result.UpToDate("2.0"), check(200, """{"tag_name":"v1.9.0"}""", "2.0"))
        assertEquals("https://api.github.com/repos/Aimovix/Aimovix-AMC/releases/latest", sent!!.url.toString())
        assertEquals("The installed version is not sent", "AMC-Android", sent!!.header("User-Agent"))
    }

    @Test
    fun problemsAreExplained() {
        assertTrue(message(check(403, "")).contains("limiting"))
        assertTrue(message(check(404, "{}")).contains("404"))
        assertTrue(message(check(200, "<html>")).contains("does not understand"))
        val offline = OkHttpClient.Builder().addInterceptor { throw IOException("x") }.build()
        assertTrue(message(runBlocking { UpdateCheck(offline).check("1.9.0") }).contains("internet"))
    }

    private fun message(result: UpdateCheck.Result) = (result as UpdateCheck.Result.Failed).message

    @Test
    fun versionsAreComparedByNumber() {
        assertTrue(UpdateCheck.isNewer("1.9.1", "1.9"))
        assertFalse(UpdateCheck.isNewer("1.9", "1.9.0"))
        assertFalse(UpdateCheck.isNewer("nightly", "1.9.0"))
        assertTrue(UpdateCheck.isNewer("2.0.0", "1.9.0-debug"))
    }

    @Test
    fun theReportHoldsOnlyTheVersions() {
        val uri = Uri.parse(UpdateCheck.reportUrl("1.9.0", "15"))
        assertEquals("github.com", uri.host)
        assertTrue(uri.getQueryParameter("body")!!.contains("AMC 1.9.0, Android 15"))
    }

    @Test
    fun theCardOffersTheDownloadOfANewVersion() {
        val opened = mutableListOf<String>()
        compose.setContent { AboutCard("1.9.0", check = { UpdateCheck.Result.Available("1.10.0") }, onOpenUrl = { opened += it }) }
        compose.onNodeWithText("Version 1.9.0").assertExists()
        compose.onNodeWithText("Check for updates").performClick()
        compose.onNodeWithText("Version 1.10.0 is available. You have 1.9.0.").assertExists()
        compose.onNodeWithText("Download").performClick()
        assertEquals(listOf(UpdateCheck.RELEASE_URL), opened)
    }
}
