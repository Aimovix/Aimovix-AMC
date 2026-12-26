package com.agent.mobile.ui.chat

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.agent.mobile.data.storage.db.entity.ChatSession
import com.agent.mobile.ui.chat.components.RenameChatDialog
import com.agent.mobile.ui.chat.components.SessionRow
import com.agent.mobile.ui.chat.components.excerpt
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.text.SimpleDateFormat
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
class SessionDrawerTest {

    @get:Rule
    val compose = createComposeRule()

    private fun row(pinned: Boolean, log: MutableList<String>) = compose.setContent {
        SessionRow(
            session = ChatSession(id = "s", title = "Backup", pinned = pinned),
            selected = false,
            dateFormat = SimpleDateFormat("dd.MM.yyyy", Locale.ENGLISH),
            onOpen = { log += "open" },
            onRename = { log += "rename" },
            onPin = { log += "pin" },
            onExport = { log += "export" },
            onDelete = { log += "delete"; true }
        )
    }

    private fun choose(entry: String) {
        compose.onNodeWithContentDescription("Options for Backup").performClick()
        compose.onNode(hasText(entry) and hasClickAction()).performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
    }

    @Test
    fun theMenuOffersEveryAction() {
        val log = mutableListOf<String>()
        row(pinned = false, log)
        compose.onNodeWithContentDescription("Pinned").assertDoesNotExist()
        listOf("Pin to top", "Rename", "Export", "Delete").forEach { choose(it) }
        compose.onNodeWithText("Backup").performClick()
        assertEquals(listOf("pin", "rename", "export", "delete", "open"), log)
    }

    @Test
    fun pinnedChatsAreMarkedAndCanBeUnpinned() {
        val log = mutableListOf<String>()
        row(pinned = true, log)
        compose.onNodeWithContentDescription("Pinned", useUnmergedTree = true).assertExists()
        choose("Unpin")
        assertEquals(listOf("pin"), log)
    }

    @Test
    fun aNameIsRequiredToRename() {
        var name = ""
        compose.setContent { RenameChatDialog(title = "Backup", onRename = { name = it }, onDismiss = {}) }
        compose.onNodeWithText("Backup").performTextReplacement(" ")
        compose.onNodeWithText("Save").assertIsNotEnabled()
        compose.onNode(hasSetTextAction()).performTextReplacement("Photos")
        compose.onNodeWithText("Save").performClick()
        assertEquals("Photos", name)
    }

    @Test
    fun leavingAChatWithARunningTaskIsAskedFirst() {
        var answer = ""
        compose.setContent { StopTaskDialog(onStop = { answer = "stop" }, onDismiss = { answer = "keep" }) }
        compose.onNodeWithText("Keep working").performClick()
        assertEquals("keep", answer)
        compose.onNodeWithText("Stop and leave").performClick()
        assertEquals("stop", answer)
    }

    @Test
    fun excerptsShowThePartWithTheMatch() {
        assertEquals("Find the needle", excerpt("Find the\n needle", "needle"))
        val long = "x".repeat(300) + " needle " + "y".repeat(300)
        val shown = excerpt(long, "NEEDLE")
        assertTrue(shown.startsWith("…") && shown.contains("needle"))
        assertTrue(shown.length <= 151)
    }
}
