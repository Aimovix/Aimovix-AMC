package com.agent.mobile.data.network

import com.agent.mobile.data.model.ModelConfig
import com.agent.mobile.data.model.ProviderType
import com.agent.mobile.data.network.ProviderCheck.Outcome
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ProviderCheckTest {

    private lateinit var server: MockWebServer
    private val check = ProviderCheck()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun config(provider: ProviderType, key: String = "test-key", model: String = provider.defaultModel) =
        ModelConfig(provider = provider, modelName = model, apiKey = key, baseUrl = server.url("/v1").toString().trimEnd('/'))

    private fun json(body: String, code: Int = 200) = MockResponse().setResponseCode(code).setBody(body)
    private fun openAiAnswer() = MockResponse().setHeader("Content-Type", "text/event-stream")
        .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"OK\"}}]}\n\ndata: [DONE]\n\n")

    @Test
    fun aWorkingKeyListsItsModelsAndSendsOneMessageWithoutTools() = runBlocking {
        server.enqueue(json("""{"data":[{"id":"gpt-4o-mini"},{"id":"text-embedding-3-small"},{"id":"gpt-5"}]}"""))
        server.enqueue(openAiAnswer())
        val result = check.check(config(ProviderType.OPENAI))
        assertTrue(result.message, result.ok)
        assertEquals("Embedding models cannot chat", listOf("gpt-4o-mini", "gpt-5"), result.models)
        val list = server.takeRequest()
        assertEquals("GET /v1/models HTTP/1.1", list.requestLine)
        assertEquals("Bearer test-key", list.getHeader("Authorization"))
        val message = server.takeRequest()
        assertEquals("/v1/chat/completions", message.path)
        assertFalse("A test must not offer tools", message.body.readUtf8().contains("\"tools\""))
    }

    @Test
    fun aWrongKeyIsReportedWithoutASecondRequest() = runBlocking {
        server.enqueue(json("""{"error":{"message":"Incorrect API key provided"}}""", 401))
        val result = check.check(config(ProviderType.OPENAI))
        assertEquals(Outcome.WRONG_KEY, result.outcome)
        assertFalse(result.keyAccepted)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun geminiReportsAWrongKeyAsBadRequest() = runBlocking {
        server.enqueue(json("""{"error":{"code":400,"message":"API key not valid. Please pass a valid API key.","details":[{"reason":"API_KEY_INVALID"}]}}""", 400))
        val result = check.check(config(ProviderType.GEMINI))
        assertEquals(Outcome.WRONG_KEY, result.outcome)
        val request = server.takeRequest()
        assertEquals("test-key", request.getHeader("x-goog-api-key"))
        assertFalse("The key must not be part of the address", request.path!!.contains("test-key"))
    }

    @Test
    fun openRouterAsksForTheKeyBecauseItsModelListIsPublic() = runBlocking {
        server.enqueue(json("""{"error":{"code":401,"message":"Missing Authentication header"}}""", 401))
        val result = check.check(config(ProviderType.OPENROUTER))
        assertEquals(Outcome.WRONG_KEY, result.outcome)
        assertEquals("/v1/key", server.takeRequest().path)
    }

    @Test
    fun claudeUsesItsOwnHeadersAndReportsAnEmptyBalance() = runBlocking {
        server.enqueue(json("""{"data":[{"id":"claude-opus-5-5"}]}"""))
        server.enqueue(json("""{"type":"error","error":{"type":"invalid_request_error","message":"Your credit balance is too low to access the API."}}""", 400))
        val result = check.check(config(ProviderType.CLAUDE))
        assertEquals(Outcome.NO_CREDIT, result.outcome)
        assertTrue("The key itself is fine and is kept", result.keyAccepted)
        val list = server.takeRequest()
        assertEquals("test-key", list.getHeader("x-api-key"))
        assertNotNull(list.getHeader("anthropic-version"))
    }

    @Test
    fun aModelTheKeyMayNotUseOffersTheOnesItMay() = runBlocking {
        server.enqueue(json("""{"data":[{"id":"llama-3.1-8b-instant"},{"id":"whisper-large-v3"}]}"""))
        server.enqueue(json("""{"error":{"message":"The model `old` does not exist","code":"model_not_found"}}""", 404))
        val result = check.check(config(ProviderType.GROQ, model = "old"))
        assertEquals(Outcome.UNKNOWN_MODEL, result.outcome)
        assertEquals(listOf("llama-3.1-8b-instant"), result.models)
    }

    @Test
    fun ownServersWithoutAModelListAreTestedWithTheRealRequest() = runBlocking {
        server.enqueue(json("not found", 404))
        server.enqueue(openAiAnswer())
        assertTrue(check.check(config(ProviderType.OPENAI)).ok)
    }

    @Test
    fun aKeyOfAnotherProviderIsNeverSent() = runBlocking {
        val result = check.check(ModelConfig(provider = ProviderType.OPENAI, apiKey = "gsk_abc"))
        assertEquals(Outcome.OTHER_PROVIDER, result.outcome)
        assertEquals(ProviderType.GROQ, result.suggestedProvider)
    }

    @Test
    fun missingAndDamagedKeysAreCaughtBeforeAnyRequest() = runBlocking {
        assertEquals(Outcome.NO_KEY, check.check(config(ProviderType.OPENAI, key = "")).outcome)
        assertEquals(Outcome.WRONG_KEY, check.check(config(ProviderType.OPENAI, key = "sk-abc…")).outcome)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun theLocalServerNeedsNoKeyAndSaysWhenItIsNotRunning() = runBlocking {
        server.enqueue(json("""{"data":[{"id":"qwen.gguf"}]}"""))
        val running = check.check(config(ProviderType.LOCAL, key = ""))
        assertTrue(running.ok)
        assertTrue(running.message.contains("qwen.gguf"))
        val stopped = check.check(ModelConfig(provider = ProviderType.LOCAL, baseUrl = "http://127.0.0.1:1/v1"))
        assertEquals(Outcome.OFFLINE, stopped.outcome)
    }

    @Test
    fun limitsAndOutagesAreToldApart() {
        val groq = config(ProviderType.GROQ)
        assertEquals(
            "A link to a billing page is not a billing problem", Outcome.RATE_LIMIT,
            ProviderCheck.classify(groq, 429, "Rate limit reached. Upgrade at https://console.groq.com/settings/billing").outcome
        )
        assertEquals(Outcome.NO_CREDIT, ProviderCheck.classify(groq, 429, "You exceeded your current quota").outcome)
        assertEquals(Outcome.NO_CREDIT, ProviderCheck.classify(groq, 402, "").outcome)
        assertEquals(Outcome.PROVIDER_DOWN, ProviderCheck.classify(groq, 503, "overloaded").outcome)
        assertEquals(Outcome.NOT_ALLOWED, ProviderCheck.classify(groq, 403, "Country not supported").outcome)
        val other = ProviderCheck.classify(groq, 422, """OpenAI API error (422): {"error":{"message":"bad\n input"}}""")
        assertEquals("Groq (Ultra-Fast) reported an error (422): bad input", other.message)
    }

    @Test
    fun geminiModelsThatCannotChatAreLeftOut() {
        val models = ProviderCheck.parseModels(
            ProviderType.GEMINI,
            """{"models":[{"name":"models/gemini-2.5-flash","supportedGenerationMethods":["generateContent"]},
                {"name":"models/aqa","supportedGenerationMethods":["generateAnswer"]}]}"""
        )
        assertEquals(listOf("gemini-2.5-flash"), models)
    }

    @Test
    fun keysAreCleanedAndRecognised() {
        assertEquals("sk-ant-abc", ProviderKeys.clean(" \"Bearer sk-ant-\nabc\" "))
        assertEquals(ProviderType.CLAUDE, ProviderKeys.detect("sk-ant-abc"))
        assertEquals(ProviderType.OPENROUTER, ProviderKeys.detect("sk-or-v1-abc"))
        assertEquals(ProviderType.OPENAI, ProviderKeys.detect("sk-proj-abc"))
        assertEquals(ProviderType.GEMINI, ProviderKeys.detect("AIzaSy"))
        assertNull("Many providers use a plain sk- key", ProviderKeys.detect("sk-abc"))
        for (p in ProviderType.entries) {
            assertEquals(p == ProviderType.LOCAL, ProviderKeys.keyPageUrl(p) == null)
            assertEquals(p != ProviderType.LOCAL, ProviderKeys.isMissing(p, " "))
        }
    }
}
