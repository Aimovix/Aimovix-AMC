package com.agent.mobile.data.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Asks GitHub for the latest release. Runs only when the user taps "Check for updates". */
class UpdateCheck(
    private val client: OkHttpClient = OkHttpClient.Builder().callTimeout(20, TimeUnit.SECONDS).build(),
    private val url: String = "https://api.github.com/repos/$REPOSITORY/releases/latest"
) {
    sealed interface Result {
        data class UpToDate(val version: String) : Result
        data class Available(val version: String) : Result
        data class Failed(val message: String) : Result
    }

    suspend fun check(installed: String): Result = try {
        val request = Request.Builder().url(url)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "AMC-Android")
            .build()
        val (code, body) = runInterruptible(Dispatchers.IO) {
            client.newCall(request).execute().use { it.code to it.body?.string().orEmpty() }
        }
        val latest = if (code == 200) JSONObject(body).optString("tag_name").trim().removePrefix("v") else ""
        when {
            code == 403 || code == 429 -> Result.Failed("GitHub is limiting requests right now. Try again later.")
            parts(latest) == null -> Result.Failed("GitHub did not return a release (error $code).")
            isNewer(latest, installed) -> Result.Available(latest)
            else -> Result.UpToDate(installed)
        }
    } catch (e: IOException) {
        Result.Failed("GitHub could not be reached. Check your internet connection.")
    } catch (e: JSONException) {
        Result.Failed("GitHub sent an answer AMC does not understand.")
    }

    companion object {
        private const val REPOSITORY = "Aimovix/Aimovix-AMC"
        const val SOURCE_URL = "https://github.com/$REPOSITORY"
        const val RELEASE_URL = "$SOURCE_URL/releases/latest"

        /** A new issue with the versions filled in. The user sees and sends it on GitHub. */
        fun reportUrl(appVersion: String, androidVersion: String): String {
            val body = "What happened?\n\n\nWhat did you expect?\n\n\nAMC $appVersion, Android $androidVersion\n" +
                "(Please do not post API keys or personal data.)"
            return "$SOURCE_URL/issues/new?body=" + java.net.URLEncoder.encode(body, "UTF-8").replace("+", "%20")
        }

        private fun parts(version: String): List<Int>? =
            version.substringBefore('-').split('.').map { it.toIntOrNull() ?: return null }

        internal fun isNewer(latest: String, installed: String): Boolean {
            val a = parts(latest) ?: return false
            val b = parts(installed) ?: return false
            for (i in 0 until maxOf(a.size, b.size)) {
                val diff = (a.getOrNull(i) ?: 0) - (b.getOrNull(i) ?: 0)
                if (diff != 0) return diff > 0
            }
            return false
        }
    }
}
