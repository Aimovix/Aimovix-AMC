package com.agent.mobile.agent

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.agent.mobile.data.model.MessageRole
import com.agent.mobile.data.model.ModelConfig
import com.agent.mobile.data.model.ProviderType
import com.agent.mobile.data.model.SecurityPreset
import com.agent.mobile.data.network.TermuxBridgeClient
import com.agent.mobile.data.repository.ChatRepository
import com.agent.mobile.data.storage.PreferenceManager
import com.agent.mobile.data.storage.db.AppDatabase
import com.agent.mobile.security.CommandSecurityFilter
import com.agent.mobile.testutil.FakeBridgeDaemon
import com.agent.mobile.testutil.ScriptedLlm
import com.agent.mobile.unattended.UnattendedCategory
import com.agent.mobile.unattended.UnattendedLimits
import com.agent.mobile.unattended.UnattendedPolicy
import com.agent.mobile.unattended.UnattendedSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.Executors

/** Autonomous in the app's chat: never asks, keeps going until the plan is done, stays quiet otherwise. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class AutonomousModeTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var llm: ScriptedLlm
    private lateinit var daemon: FakeBridgeDaemon
    private lateinit var db: AppDatabase
    private lateinit var prefs: PreferenceManager
    private lateinit var bridge: TermuxBridgeClient
    private lateinit var engine: AutonomousAgentEngine
    private lateinit var mainDispatcher: ExecutorCoroutineDispatcher
    private var asked = 0
    private lateinit var writes: java.util.concurrent.ExecutorService
    /** Makes every database write take this long (a busy phone). */
    @Volatile private var slowWritesMs = 0L

    @Before
    fun setUp() = runBlocking {
        mainDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        Dispatchers.setMain(mainDispatcher)
        llm = ScriptedLlm().start()
        daemon = FakeBridgeDaemon().start()
        CommandSecurityFilter.setCustomRules(emptyList(), emptyList(), false)
        val context = ApplicationProvider.getApplicationContext<Context>()
        writes = Executors.newSingleThreadExecutor()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries()
            .setQueryExecutor(Executors.newSingleThreadExecutor())
            .setTransactionExecutor { work -> writes.execute { Thread.sleep(slowWritesMs); work.run() } }
            .build()
        val store = context.getSharedPreferences("autonomous_mode_test", Context.MODE_PRIVATE)
        store.edit().clear().commit()
        prefs = PreferenceManager(context, store)
        bridge = TermuxBridgeClient(host = daemon.host, port = daemon.port, token = "test-token")
        bridge.connect()
        assertTrue(bridge.awaitConnected(5_000L))
        engine = AutonomousAgentEngine(
            bridgeClient = bridge, preferenceManager = prefs, chatRepository = ChatRepository(db),
            memoryStore = MemoryStore(tmp.newFile()), personaStore = TextFileStore(tmp.newFile())
        )
        engine.setModelConfig(ModelConfig(ProviderType.OPENAI, "m", "k", llm.baseUrl))
        withTimeout(5_000) { while (!engine.isInitialized.value || engine.currentSession.value == null) delay(10) }
    }

    @After
    fun tearDown() {
        engine.closeAndAwait()
        bridge.disconnect()
        daemon.shutdown()
        llm.shutdown()
        db.close()
        Dispatchers.resetMain()
        mainDispatcher.close()
        writes.shutdown()
    }

    /** Runs [prompt] in the chat and waits for the end; an approval question would be counted and refused. */
    private suspend fun chat(prompt: String) {
        assertTrue(engine.startTask(prompt))
        withTimeout(30_000) {
            while (engine.isBusy.value) {
                engine.pendingApproval.value?.let { asked++; engine.rejectPendingAction() }
                delay(10)
            }
        }
    }

    private fun texts() = engine.messages.value.map { it.text }
    private fun shell(cmd: String) = JSONObject().put("command", cmd)
    private fun plan(text: String) = JSONObject().put("plan", text)

    @Test
    fun itAsksUntilTheUserConfirmedAndNeverAfterwards() = runBlocking {
        assertEquals(SecurityPreset.AUTONOMOUS, engine.securityPreset.value)
        assertFalse(engine.autonomyConfirmed.value)
        llm.tool("execute_command", shell("termux-sms-send -n 0123 hi"))
        llm.reply("Not sent.")
        chat("Text 0123 hi")
        assertEquals("Not confirmed yet: asks like Balanced", 1, asked)
        assertTrue(daemon.executed().none { it.startsWith("termux-sms-send") })

        engine.confirmAutonomy()
        assertTrue(engine.autonomyConfirmed.value)
        assertTrue(prefs.isUnattendedActive())
        llm.tool("execute_command", shell("termux-sms-send -n 0123 hi"))
        llm.reply("Sent.")
        chat("Text 0123 hi")
        assertEquals("No further question", 1, asked)
        assertTrue(daemon.executed().any { it.startsWith("termux-sms-send") })
        assertTrue("What ran without asking is reported", texts().any { it.startsWith("📋 Run report") })
    }

    @Test
    fun theLastMessageNeverVanishesWhileTheDatabaseIsSlow() = runBlocking {
        engine.confirmAutonomy()
        llm.tool("execute_command", shell("termux-sms-send -n 0123 hi"))
        llm.reply("Sent.")
        slowWritesMs = 60
        fun hasReport(list: List<com.agent.mobile.data.model.ChatMessage>) = list.any { it.text.startsWith("📋 Run report") }
        val shown = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
        val watcher = launch(Dispatchers.Default) { engine.messages.collect { shown += hasReport(it) } }
        chat("Text 0123 hi")
        delay(600) // the chat is read back from the database now
        watcher.cancel()
        assertTrue("The report is shown", shown.contains(true))
        assertFalse("It never disappears again", shown.dropWhile { !it }.contains(false))
    }

    @Test
    fun anOrdinaryAnswerCostsOneModelCallAndHasNoReport() = runBlocking {
        engine.confirmAutonomy()
        llm.reply("4")
        chat("What is 2 + 2?")
        assertEquals(1, llm.requests.count { it.has("tools") })
        assertTrue(texts().none { it.contains("Run report") || it.contains("[AMC]") })
        val tools = llm.requests.first().getJSONArray("tools").toString()
        assertFalse("A chat ends with a normal reply", tools.contains("finish_task") || tools.contains("ask_user"))
        val system = llm.requests.first().getJSONArray("messages").getJSONObject(0).getString("content")
        assertTrue(system.contains("AUTONOMOUS MODE"))
    }

    @Test
    fun refusedActionsAreSkippedWithoutAQuestionAndUnlockingThemWorks() = runBlocking {
        engine.confirmAutonomy()
        llm.tool("execute_command", shell("termux-telephony-call 0123"))
        llm.reply("Calls are switched off.")
        chat("Call 0123")
        assertTrue(daemon.executed().none { it.contains("telephony-call") })
        assertTrue(texts().any { it.startsWith("🚫 Not run (your rules)") })

        prefs.saveUnattendedSettings(UnattendedSettings(allowed = UnattendedCategory.entries.toSet()))
        llm.tool("execute_command", shell("termux-telephony-call 0123"))
        llm.reply("Calling.")
        chat("Call 0123")
        assertTrue(daemon.executed().any { it.contains("telephony-call") })
        assertEquals(0, asked)
    }

    @Test
    fun itKeepsGoingWhilePlanStepsAreOpenButNotForever() = runBlocking {
        engine.confirmAutonomy()
        llm.tool("update_plan", plan("[x] Look\n[ ] Write the file\n[ ] Check it"))
        llm.reply("Shall I write the file now?")
        llm.step { body ->
            assertTrue(body.toString().contains("2 step(s) of your plan are still open"))
            ScriptedLlm.sse(ScriptedLlm.toolChunk("p2", "update_plan", plan("[x] Look\n[x] Write the file\n[ ] Check it")))
        }
        llm.reply("Should I check it?")
        llm.step { body ->
            assertTrue(body.toString().contains("1 step(s) of your plan are still open"))
            ScriptedLlm.sse(ScriptedLlm.textChunk("I cannot check it: the file is not readable."))
        }
        chat("Write the file and check it")
        assertEquals("Every scripted answer was used, and no reminder without progress", 0, llm.remaining())
        assertEquals(2, engine.messages.value.count { it.role == MessageRole.USER && it.text.contains("Autonomous mode:") })
        assertTrue(texts().any { it.contains("the file is not readable") })
    }

    @Test
    fun aLongChatTaskContinuesOverTheStepLimitOnItsOwn() = runBlocking {
        engine.confirmAutonomy()
        engine.setMaxSteps(5)
        repeat(7) { llm.tool("remember", JSONObject().put("note", "note number $it")) }
        llm.reply("All seven saved.")
        chat("Save seven notes")
        assertTrue(texts().any { it.contains("All seven saved.") })
        assertEquals(1, texts().count { it == RemoteContinuation.progressText(1) })
        assertTrue(texts().none { it.contains("Step limit of") })
    }

    @Test
    fun theOtherModesStillStopAtTheStepLimit() = runBlocking {
        engine.setSecurityPreset(SecurityPreset.BALANCED)
        engine.setMaxSteps(5)
        repeat(7) { llm.tool("remember", JSONObject().put("note", "note number $it")) }
        chat("Save seven notes")
        assertTrue(texts().any { it.contains("Step limit of 5 reached") })
    }

    @Test
    fun aLimitStillEndsTheRun() = runBlocking {
        engine.confirmAutonomy()
        prefs.saveUnattendedSettings(UnattendedSettings(limits = UnattendedLimits(maxMessagesSent = 1)))
        llm.tool("execute_command", shell("termux-sms-send -n 1 one"))
        llm.tool("execute_command", shell("termux-sms-send -n 2 two"))
        llm.reply("should not be reached")
        chat("Text 1 and 2")
        assertEquals(1, daemon.executed().count { it.startsWith("termux-sms-send") })
        assertTrue(texts().any { it.startsWith("⏹️ Limit reached") })
    }

    @Test
    fun theFormerTurboPresetBecomesAutonomousAndKeepsItsConsent() {
        val store = ApplicationProvider.getApplicationContext<Context>().getSharedPreferences("turbo_migration", Context.MODE_PRIVATE)
        fun load(preset: String, consent: Int): PreferenceManager {
            store.edit().clear().putString("key_security_preset", preset).putInt("key_unattended_consent_version", consent).commit()
            return PreferenceManager(ApplicationProvider.getApplicationContext(), store)
        }
        load("TURBO", 1).let {
            assertEquals(SecurityPreset.AUTONOMOUS, it.loadSecurityPreset())
            assertTrue("Turbo with the opt-in already never asked", it.isUnattendedActive())
            assertEquals(UnattendedPolicy.CONSENT_VERSION, it.loadUnattendedConsentVersion())
        }
        load("TURBO", 0).let {
            assertEquals(SecurityPreset.AUTONOMOUS, it.loadSecurityPreset())
            assertFalse(it.isUnattendedActive())
        }
        // Autonomous used to ask, so an old opt-in for Turbo is no consent for it.
        load("AUTONOMOUS", 1).let {
            assertEquals(SecurityPreset.AUTONOMOUS, it.loadSecurityPreset())
            assertFalse(it.isUnattendedActive())
        }
    }
}
