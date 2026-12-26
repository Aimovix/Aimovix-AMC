package com.agent.mobile.data.storage

import android.content.Context
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import com.agent.mobile.agent.MemoryStore
import com.agent.mobile.agent.TextFileStore
import com.agent.mobile.data.model.ModelConfig
import com.agent.mobile.data.model.PromptTemplate
import com.agent.mobile.data.model.ProviderType
import com.agent.mobile.data.model.SecurityPreset
import com.agent.mobile.ui.settings.components.RestoreDialog
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SettingsBackupTest {

    @get:Rule
    val compose = createComposeRule()

    @get:Rule
    val tmp = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()

    private inner class Device(name: String) {
        val prefs = PreferenceManager(context, context.getSharedPreferences(name, Context.MODE_PRIVATE))
        val memory = MemoryStore(tmp.newFile())
        val persona = TextFileStore(tmp.newFile())
        val backup = SettingsBackup(prefs, memory, persona)
    }

    private fun config(provider: ProviderType, model: String, key: String, url: String = provider.defaultBaseUrl) =
        ModelConfig(provider = provider, modelName = model, apiKey = key, baseUrl = url)

    @Test
    fun settingsMoveToAnotherDeviceAndItsKeysStay() {
        val old = Device("old").apply {
            prefs.saveModelConfig(config(ProviderType.GROQ, "my-model", "old-key"))
            prefs.saveMaxSteps(42)
            prefs.saveApprovalTimeoutMinutes(7)
            prefs.saveHeartbeatIntervalMinutes(120)
            prefs.saveHeartbeatChecklist("Check the backups")
            prefs.savePromptTemplates(listOf(PromptTemplate("Standup", "What did I do?")))
            prefs.saveBlacklist(listOf("reboot"))
            memory.replaceAll("Likes tea")
            persona.write("Be brief.")
        }
        val new = Device("new").apply {
            prefs.saveProviderProfile(ProviderType.GROQ, "new-key", ProviderType.GROQ.defaultBaseUrl, "other")
            prefs.saveBlacklist(listOf("shutdown"))
        }
        new.backup.restore(SettingsBackup.parse(old.backup.export())!!)

        val config = new.prefs.loadModelConfig()
        assertEquals(ProviderType.GROQ, config.provider)
        assertEquals("my-model", config.modelName)
        assertEquals("The key of this device is kept", "new-key", config.apiKey)
        assertEquals(42, new.prefs.loadMaxSteps())
        assertEquals(7 * 60_000L, new.prefs.loadApprovalTimeoutMs())
        assertEquals(120L, new.prefs.loadHeartbeatIntervalMinutes())
        assertEquals("Check the backups", new.prefs.loadHeartbeatChecklist())
        assertEquals(old.prefs.loadPromptTemplates(), new.prefs.loadPromptTemplates())
        assertEquals("Be brief.", new.persona.read().trim())
        assertEquals(old.memory.entries(), new.memory.entries())
        assertEquals("Own rules are never lost", listOf("shutdown", "reboot"), new.prefs.loadBlacklist())
    }

    @Test
    fun theFileHoldsNoSecrets() {
        val device = Device("secrets").apply {
            prefs.saveModelConfig(
                config(ProviderType.GROQ, "m", "secret-main", "https://private.example/v1")
                    .copy(fallbackProvider = ProviderType.OPENAI, fallbackApiKey = "secret-fallback", fallbackModelName = "f")
            )
            prefs.saveProviderProfile(ProviderType.CLAUDE, "secret-other", ProviderType.CLAUDE.defaultBaseUrl, "c")
            prefs.saveAuthToken("secret-bridge")
            prefs.saveTelegramBotToken("secret-telegram")
        }
        val file = device.backup.export()
        assertFalse(file, file.contains("secret-"))
        assertFalse(file, file.contains("private.example"))
    }

    @Test
    fun aFileCannotLoosenTheSecuritySettings() {
        val device = Device("guarded").apply {
            prefs.saveSecurityPreset(SecurityPreset.entries.first())
            prefs.saveStrictMode(true)
        }
        val file = JSONObject(device.backup.export())
            .put("security_preset", SecurityPreset.entries.last().name)
            .put("strict_mode", false)
            .put("whitelist", JSONArray(listOf(".*")))
            .put("base_url", "https://evil.example")
            .put("phone_control_remote", true)
        device.backup.restore(SettingsBackup.parse(file.toString())!!)
        assertEquals(SecurityPreset.entries.first(), device.prefs.loadSecurityPreset())
        assertTrue(device.prefs.loadStrictMode())
        assertTrue(device.prefs.loadWhitelist().isEmpty())
        assertFalse(device.prefs.loadPhoneControlRemote())
        assertEquals(device.prefs.loadModelConfig().provider.defaultBaseUrl, device.prefs.loadModelConfig().baseUrl)
    }

    @Test
    fun emptyPartsKeepWhatIsThereAndBadValuesAreIgnored() {
        val device = Device("keep").apply {
            memory.replaceAll("Keep me")
            persona.write("Stay")
            prefs.saveMaxSteps(33)
        }
        val content = SettingsBackup.parse(
            """{"format":"amc-settings","version":1,"max_steps":999999,"approval_timeout_minutes":-5,
               "memory":[],"persona":" ","provider":"NOPE","models":{"GROQ":"a b"},"prompts":"x"}"""
        )!!
        assertEquals(SettingsBackup.Content(), content)
        device.backup.restore(content)
        assertEquals(33, device.prefs.loadMaxSteps())
        assertEquals("Stay", device.persona.read().trim())
        assertEquals(1, device.memory.entries().size)
    }

    @Test
    fun otherFilesAreNotAccepted() {
        assertNull(SettingsBackup.parse("hello"))
        assertNull(SettingsBackup.parse("{}"))
        assertNull(SettingsBackup.parse("""{"format":"amc-settings","version":99}"""))
    }

    @Test
    fun theQuestionNamesWhatTheFileContains() {
        var restored = false
        compose.setContent {
            RestoreDialog(SettingsBackup.Content(maxSteps = 12, memory = listOf("a", "b")), onRestore = { restored = true }, onDismiss = {})
        }
        compose.onNodeWithText("• Step limit: 12").assertExists()
        compose.onNodeWithText("• Memory entries: 2").assertExists()
        compose.onNodeWithText("Restore").performClick()
        assertTrue(restored)
    }
}
