package com.agent.mobile.ui.setup

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.agent.mobile.data.model.ModelConfig
import com.agent.mobile.data.model.ProviderType
import com.agent.mobile.data.network.ProviderCheck
import com.agent.mobile.data.network.ProviderCheck.Outcome
import com.agent.mobile.data.storage.PreferenceManager
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AiModelCardTest {

    @get:Rule
    val compose = createComposeRule()

    private var config by mutableStateOf(ModelConfig())
    private val opened = mutableListOf<String>()
    private val tested = mutableListOf<ModelConfig>()

    private fun show(outcome: Outcome, models: List<String> = emptyList()) = compose.setContent {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            AiModelCard(
                config = config,
                loadProfile = { PreferenceManager.ProviderProfile("", it.defaultBaseUrl, it.defaultModel) },
                onSave = { config = it },
                check = { tested += it; ProviderCheck.Result(outcome, "Outcome text", models) },
                onOpenUrl = { opened += it },
                onOpenSettings = {}
            )
        }
    }

    @Test
    fun firstStartLeadsFromKeyPageToAWorkingModel() {
        show(Outcome.OK)
        compose.onNodeWithText("Get a key from Google Gemini").performScrollTo().performClick()
        assertEquals(listOf("https://aistudio.google.com/apikey"), opened)
        compose.onNodeWithText("Save and test").assertIsNotEnabled()

        // A pasted key of another provider switches to that provider.
        compose.onNodeWithText("API key").performTextInput("gsk_abc")
        compose.onNodeWithText("Recognised a key for", substring = true).assertExists()
        compose.onNodeWithText("Save and test").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(ProviderType.GROQ, config.provider)
        assertEquals("gsk_abc", config.apiKey)
        assertEquals(ProviderType.GROQ.defaultBaseUrl, config.baseUrl)
        assertEquals(ProviderType.GROQ.defaultModel, config.modelName)
        compose.onNodeWithText("Outcome text").assertExists()
        // Done: the card shrinks to one line with Test and Change.
        compose.onNodeWithText("Change").assertExists()
        compose.onNodeWithText("Save and test").assertDoesNotExist()
    }

    @Test
    fun aRefusedKeyIsNotSaved() {
        config = ModelConfig(apiKey = "old-key")
        show(Outcome.WRONG_KEY)
        compose.onNodeWithText("Change").performClick()
        compose.onNodeWithText("API key").performTextReplacement("new-key")
        compose.onNodeWithText("Save and test").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals("new-key", tested.single().apiKey)
        assertEquals("The working key stays", "old-key", config.apiKey)
    }

    @Test
    fun anUnavailableModelCanBeReplacedWithOneTap() {
        config = ModelConfig(provider = ProviderType.GROQ, modelName = "old", apiKey = "gsk_abc")
        show(Outcome.UNKNOWN_MODEL, listOf("model-a", "model-b"))
        compose.onNodeWithText("Test").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("model-b").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals("model-b", config.modelName)
        assertEquals("gsk_abc", config.apiKey)
    }

    @Test
    fun everyProviderHasAHint() {
        ProviderType.entries.forEach { assertTrue(providerHint(it).length > 20) }
    }
}
