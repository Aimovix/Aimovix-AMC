package com.agent.mobile.ui.chat

import android.content.Context
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import com.agent.mobile.data.model.PromptTemplate
import com.agent.mobile.data.storage.PreferenceManager
import com.agent.mobile.ui.chat.components.PromptTemplateDialog
import com.agent.mobile.ui.chat.components.QuickActionToolbar
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PromptTemplatesTest {

    @get:Rule
    val compose = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val standup = PromptTemplate("Standup", "Summarize \"yesterday\"\nin 3 lines")

    @Test
    fun savedPromptsSurviveARestart() {
        val store = context.getSharedPreferences("templates-test", Context.MODE_PRIVATE)
        assertTrue(PreferenceManager(context, store).loadPromptTemplates().isEmpty())
        PreferenceManager(context, store).savePromptTemplates(listOf(standup))
        assertEquals(listOf(standup), PreferenceManager(context, store).loadPromptTemplates())
        assertTrue("Damaged data is ignored", PromptTemplate.parse("{broken").isEmpty())
        assertEquals(listOf("a"), PromptTemplate.parse("""[{"name":"a","prompt":"p"},{"name":"a","prompt":"q"},{"name":"","prompt":"x"},7]""").map { it.name })
    }

    @Test
    fun ownPromptsFillTheInputAndALongPressEditsThem() {
        val picked = mutableListOf<String>()
        val edited = mutableListOf<PromptTemplate>()
        var added = 0
        compose.setContent {
            QuickActionToolbar(
                onActionSelected = { picked += it },
                templates = listOf(standup),
                onAddTemplate = { added++ },
                onEditTemplate = { edited += it }
            )
        }
        compose.onNodeWithText("Standup").performClick()
        compose.onNodeWithText("Standup").performSemanticsAction(SemanticsActions.OnLongClick)
        compose.onNodeWithContentDescription("Add prompt").performClick()
        compose.onNodeWithText("Battery").assertExists()
        assertEquals(listOf(standup.prompt), picked)
        assertEquals(listOf(standup), edited)
        assertEquals(1, added)
    }

    @Test
    fun aNameIsNeededAndMustBeNew() {
        var saved: PromptTemplate? = null
        compose.setContent {
            PromptTemplateDialog(
                initial = PromptTemplate("", "Do it"), takenNames = listOf("Standup"),
                onSave = { saved = it }, onDelete = null, onDismiss = {}
            )
        }
        compose.onNodeWithText("Save").assertIsNotEnabled()
        compose.onNodeWithText("Name").performTextInput("standup")
        compose.onNodeWithText("This name is already used.").assertExists()
        compose.onNodeWithText("Save").assertIsNotEnabled()
        compose.onNodeWithText("Name").performTextReplacement("Backup ")
        compose.onNodeWithText("Save").performClick()
        assertEquals(PromptTemplate("Backup", "Do it"), saved)
    }
}
