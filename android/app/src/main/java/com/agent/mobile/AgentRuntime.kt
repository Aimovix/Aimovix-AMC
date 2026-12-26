package com.agent.mobile

import android.content.Context
import com.agent.mobile.agent.AgentPlatform
import com.agent.mobile.agent.MemoryStore
import com.agent.mobile.agent.TextFileStore
import com.agent.mobile.channel.TelegramChannelManager
import com.agent.mobile.data.repository.ChatRepository
import com.agent.mobile.data.storage.PreferenceManager
import com.agent.mobile.data.storage.db.AppDatabase
import com.agent.mobile.service.AgentNotifier
import com.agent.mobile.service.scheduler.SchedulerManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Process-wide singletons shared by the UI and background workers (scheduled agent tasks,
 * heartbeat). Creating it throws [IllegalStateException] while encrypted storage is locked.
 */
class AgentRuntime private constructor(context: Context) {
    val appContext: Context = context.applicationContext
    val preferenceManager = PreferenceManager(appContext)
    val database: AppDatabase = AppDatabase.getInstance(appContext)
    val chatRepository = ChatRepository(database)
    val memoryStore = MemoryStore(File(appContext.filesDir, "agent/MEMORY.md"))
    /** The user's persona and standing instructions for the agent (like OpenClaw's SOUL.md). */
    val personaStore = TextFileStore(File(appContext.filesDir, "agent/SOUL.md"))
    val scheduler = SchedulerManager(appContext)
    val platform: AgentPlatform = AndroidAgentPlatform(appContext, scheduler, database, { title, message ->
        telegram.deliver(title, message)
    })
    /** Phone control layer (screen, notifications, intents, Shizuku) shared by every engine. */
    val phoneController: com.agent.mobile.agent.PhoneController =
        com.agent.mobile.phone.AndroidPhoneController(appContext, preferenceManager) { title, prompt ->
            scheduler.scheduleAgentTask(title, prompt, delayMinutes = 0, repeatEveryMinutes = 0, trigger = com.agent.mobile.agent.RunTrigger.NOTIFICATION)
        }
    val telegram: TelegramChannelManager by lazy { TelegramChannelManager(this) }
    /** Background-run approvals waiting for the user; answering one resumes its task. */
    val approvalQueue = com.agent.mobile.service.approval.ApprovalQueueManager(
        appContext, database.agentQueueDao()
    ) { approvalId -> scheduler.enqueueResume(approvalId) }.also { queue ->
        queue.remoteAsker = { entity -> telegram.askParkedApproval(entity) }
    }
    /** Checkpoints of chat runs: hand-off when the app closes, continuation after a restart (#7). */
    val runCheckpointer = com.agent.mobile.agent.RoomRunCheckpointer(database.agentQueueDao()) { sessionId, title, note ->
        scheduler.enqueueContinuation(
            sessionId, title, chain = 1, originKind = com.agent.mobile.agent.RoomRunCheckpointer.KIND,
            trigger = com.agent.mobile.agent.RunTrigger.RESUME, note = note
        )
    }

    /** Starts the Termux bridge through RUN_COMMAND when it is not reachable. */
    val bridgeStarter = com.agent.mobile.core.termux.BridgeStarter(appContext)

    init {
        com.agent.mobile.entry.AskAmcWidget.follow(
            appContext, kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Default)
        )
    }

    companion object {
        @Volatile
        private var instance: AgentRuntime? = null

        fun get(context: Context): AgentRuntime =
            instance ?: synchronized(this) {
                instance ?: AgentRuntime(context).also { instance = it }
            }
    }
}

class AndroidAgentPlatform(
    private val context: Context,
    private val scheduler: SchedulerManager,
    private val database: AppDatabase? = null,
    /** Second place for agent messages (paired Telegram accounts, when switched on). */
    private val alsoDeliver: (title: String, message: String) -> Unit = { _, _ -> }
) : AgentPlatform {
    override fun notifyUser(title: String, message: String) {
        AgentNotifier.notify(context, title, message)
        try {
            alsoDeliver(title, message)
        } catch (e: Exception) {
            android.util.Log.w("AgentPlatform", "Extra delivery failed: ${e.message}")
        }
    }

    override fun notifyApprovalNeeded(callId: String, description: String) {
        AgentNotifier.notifyApproval(context, callId, description)
    }

    override fun cancelApprovalNotification(callId: String) {
        AgentNotifier.cancelApproval(context, callId)
    }

    override fun isAppInForeground(): Boolean {
        val info = android.app.ActivityManager.RunningAppProcessInfo()
        android.app.ActivityManager.getMyMemoryState(info)
        // Only the app on screen counts. A running foreground service (importance 125) or a bound one
        // (e.g. phone control) also makes the process "important", but nobody sees the approval card.
        return info.importance == android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }

    override fun scheduleAgentTask(title: String, prompt: String, delayMinutes: Long, repeatEveryMinutes: Long): String =
        scheduler.scheduleAgentTask(title, prompt, delayMinutes, repeatEveryMinutes)

    override fun scheduleAgentTask(
        title: String, prompt: String, delayMinutes: Long, repeatEveryMinutes: Long, conditions: com.agent.mobile.agent.TaskConditions
    ): String = scheduler.scheduleAgentTask(title, prompt, delayMinutes, repeatEveryMinutes, conditions = conditions)

    override suspend fun listRecentRuns(limit: Int): String = withContext(Dispatchers.IO) {
        val db = database ?: return@withContext ""
        com.agent.mobile.agent.RunHistory.format(db, limit)
    }

    override suspend fun listAgentTasks(): String = withContext(Dispatchers.IO) { scheduler.describeAgentTasks() }

    override suspend fun cancelAgentTask(taskId: String): Boolean = withContext(Dispatchers.IO) { scheduler.cancelAgentTask(taskId) }
}
