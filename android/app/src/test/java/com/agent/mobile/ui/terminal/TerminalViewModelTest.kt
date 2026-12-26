package com.agent.mobile.ui.terminal

import com.agent.mobile.data.network.TermuxBridgeClient
import com.agent.mobile.testutil.FakeBridgeDaemon
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.Executors

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class TerminalViewModelTest {

    private lateinit var daemon: FakeBridgeDaemon
    private lateinit var client: TermuxBridgeClient
    private lateinit var main: ExecutorCoroutineDispatcher

    @Before
    fun setUp() = runBlocking {
        main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        Dispatchers.setMain(main)
        daemon = FakeBridgeDaemon(onExecute = { if (it.startsWith("sleep")) null else "ok\n" to 0 }).start()
        client = TermuxBridgeClient(host = daemon.host, port = daemon.port, token = "test-token")
        client.connect()
        assertTrue(client.awaitConnected(5_000L))
    }

    @After
    fun tearDown() {
        client.disconnect()
        daemon.shutdown()
        Dispatchers.resetMain()
        main.close()
    }

    private suspend fun until(condition: () -> Boolean) = withTimeout(5_000) { while (!condition()) delay(20) }

    /** Ctrl-C in the terminal stops the typed command only; the agent shares the connection. */
    @Test
    fun ctrlCStopsOnlyTheTypedCommandAndPrintsOnePrompt() = runBlocking {
        val agent = async(Dispatchers.IO) { client.executeCommand("sleep 200", timeoutMs = 20_000L) }
        until { daemon.running.containsValue("sleep 200") }
        val vm = TerminalViewModel()
        vm.runCommand("sleep 100", client)
        until { daemon.running.containsValue("sleep 100") }
        vm.interrupt()
        until { !vm.isRunning.value && daemon.interrupts().isNotEmpty() }
        delay(200)
        val typed = daemon.running.entries.first { it.value == "sleep 100" }.key
        assertEquals(listOf(typed), daemon.interrupts().map { it.optString("execution_id") })
        assertEquals("One ^C", 1, vm.terminalHistory.value.split("^C").size - 1)
        assertTrue("The agent's command goes on", agent.isActive)
        agent.cancel()
    }

    @Test
    fun earlierCommandsCanBeRecalled() = runBlocking {
        val vm = TerminalViewModel()
        assertNull(vm.previousCommand())
        for (cmd in listOf("ls", "pwd", "pwd")) {
            vm.runCommand(cmd, client)
            until { !vm.isRunning.value }
        }
        assertEquals("pwd", vm.previousCommand())
        assertEquals("Repeats are kept once", "ls", vm.previousCommand())
        assertEquals("ls", vm.previousCommand())
        assertEquals("pwd", vm.nextCommand())
        assertEquals("", vm.nextCommand())
    }
}
