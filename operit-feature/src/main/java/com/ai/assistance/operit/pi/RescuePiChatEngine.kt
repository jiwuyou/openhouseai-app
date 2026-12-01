package com.ai.assistance.operit.pi

import android.content.Context
import android.util.Base64
import com.ai.assistance.operit.api.chat.enhance.ConversationMarkupManager
import com.ai.assistance.operit.data.model.ApiKeyAvailabilityStatus
import com.ai.assistance.operit.data.model.ApiProviderType
import com.ai.assistance.operit.data.model.InputProcessingState
import com.ai.assistance.operit.data.model.ModelConfigData
import com.ai.assistance.operit.data.model.ToolResult
import com.ai.assistance.operit.host.setup.WuxianPiSetupContract
import com.ai.assistance.operit.rescue.account.RescueDeepSeekAccountAuth
import com.ai.assistance.operit.rescue.account.RescueDeepSeekAccountException
import com.ai.assistance.operit.rescue.account.RescueRustAccountTransport
import com.ai.assistance.operit.rescue.account.RESCUE_DEEPSEEK_ACCOUNT_PROVIDER_ID
import com.ai.assistance.operit.rescue.account.RescueAccountModelProvider
import com.ai.assistance.operit.rescue.account.RescueAccountTurnModel
import com.ai.assistance.operit.rescue.pi.RescueToolCatalog
import com.ai.assistance.operit.rescue.pi.RescueToolDispatcher
import com.ai.assistance.operit.rescue.pi.RescueModelConfigStore
import com.ai.assistance.operit.rescue.pi.RescueImageCapability
import com.ai.assistance.operit.rescue.pi.RescueImageCapabilityStore
import com.ai.assistance.operit.rescue.plugins.RescuePluginContract
import com.ai.assistance.operit.rescue.plugins.RescuePluginManager
import com.ai.assistance.operit.rescue.ui.RescueActionConversationStore
import com.ai.assistance.operit.rescue.remote.RescuePiRemoteEvent
import com.ai.assistance.operit.rescue.remote.RescuePiRemoteEventHub
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.util.ChatMarkupRegex
import com.ai.assistance.operit.util.stream.SharedStream
import com.ai.assistance.operit.util.stream.share
import com.ai.assistance.operit.util.stream.stream
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.SharedFlow
import org.json.JSONArray
import org.json.JSONObject

/**
 * Operit's single main-chat adapter for pi_agent_rust.
 *
 * Rust owns the provider request, agent loop and JSONL session. Kotlin owns Android tool execution,
 * permission prompts, lifecycle hooks and the existing UI stream.
 */
class RescuePiChatEngine private constructor(context: Context) {
    data class TurnRequest(
        val chatId: String,
        val sessionKey: String = chatId,
        val message: String,
        val images: List<ImageInput> = emptyList(),
        val userMessageTimestamp: Long? = null,
        val workingDirectory: String? = null,
        val forkFromSessionKey: String? = null,
        val forkUserMessage: String? = null,
        val onState: suspend (InputProcessingState) -> Unit,
        val onToolInvocation: suspend (String) -> Unit = {},
        val legacyAccountHistory: List<LegacyRescueAccountMessage> = emptyList(),
    )

    data class ImageInput(
        val filePath: String,
        val mimeType: String,
    )

    private data class EncodedImage(
        val data: String,
        val mimeType: String,
    )

    data class Usage(
        val inputTokens: Int = 0,
        val outputTokens: Int = 0,
        val cachedInputTokens: Int = 0,
    )

    private data class PendingTurn(
        val chatId: String,
        val sessionKey: String,
        val requestId: String,
        val events: Channel<JSONObject>,
        val onState: suspend (InputProcessingState) -> Unit,
        val onToolInvocation: suspend (String) -> Unit,
        val request: TurnRequest,
        val toolCatalog: RescueToolCatalog,
        val dispatchedTools: MutableSet<String> = ConcurrentHashMap.newKeySet(),
    )

    private data class PendingCompaction(
        val chatId: String,
        val sessionKey: String,
        val requestId: String,
        val events: Channel<JSONObject>,
    )

    companion object {
        private const val TAG = "RescuePiChatEngine"
        private const val NATIVE_APPLICATION_ID = "com.wuxianpi"
        private const val POLL_BATCH_SIZE = 128
        private const val IDLE_POLL_DELAY_MS = 20L
        private const val TURN_EVENT_CAPACITY = 1024
        private const val STREAM_REPLAY_CHUNKS = 65_536
        private const val MAX_IMAGES_PER_TURN = 4
        private const val MAX_IMAGE_BYTES = 10L * 1024L * 1024L
        private const val MAX_TOTAL_IMAGE_BYTES = 20L * 1024L * 1024L
        internal const val RESCUE_SYSTEM_PROMPT =
            """You are WuxianPi Rescue AI, a complete Android-resident assistant that remains available when the Termux Node Pi runtime is unavailable. Converse normally and use registered deterministic setup, Android, Termux, Ubuntu, file, HTTP, and repair tools when useful.

For first use or incomplete installation, first call start_rescue_plugin_workflow for the bundled wuxianpi.first-install plugin and follow its ordered workflow. Native setup calls request_termux_run_command_permission to check RUN_COMMAND permission, then configure_termux_external_apps to show the three-line Termux external-app configuration card. Wait for the user to run those commands, and then prove access with a side-effect-free command. SAF is not part of first installation. If any result has userActionRequired=true, explain it and end the current response without calling another setup tool or retrying. Opening a system page is not proof that permission or reload succeeded. Respect skipped/not-required stages reported by the host. Do not replace this flow with ad-hoc package or installation commands. If the online Hub is unavailable, the bundled first-install plugin remains authoritative.

prepare_persistent_termux owns only the minimal pre-tmux step. Before it succeeds, execute_termux_command may only diagnose or complete that preparation. After tmux is ready, complete the base Termux environment through termux_exec_command before calling start_wuxianpi_setup. That tool opens the short-lived APK bundle download and returns a foreground command; launch it with termux_exec_command and preserve its session_id. Poll content installation, run activation separately, then call store_service_manager_connection so the connection already posted through the OpenHouse loopback bridge is exposed to the current Rescue conversation and read directly from Android private storage. Complete the APK resource offer before installing Ubuntu as the final independent phase. A failed activation must not reinstall resources, and a failed Ubuntu phase must not invalidate the completed core environment. Do not write setup progress, tokens, or raw logs to Rescue memory. After the technical workflow is complete, follow the separate wuxianpi.setup-finish workflow; it may write one short verified completion summary, ask for explicit feedback consent, show the complete draft before publishing, and finally return a user-confirmed open_wuxianpi action. Do not install optional AionUI, standalone pi-web, Codex, Claude Code, or other non-core products during first use.

Keep execution environments explicit. execute_android_command is only for Android APK files, processes, and Android state. execute_termux_command is the pre-tmux fallback only and never falls back to Android or Ubuntu. termux_exec_command plus termux_write_stdin are the normal Termux shell after tmux is ready. create_terminal_session and Ubuntu terminal-session tools enter Ubuntu through Termux and tmux. Never substitute one environment after another fails. Diagnose before changing state, report tool failures, and never claim a tool ran unless you actually called it. Existing runtime repair jobs remain asynchronous; inspect them with repair_job_status before claiming recovery.

Rescue plugins provide updateable documents and ordered workflows, not new Android execution privileges. Use search_rescue_plugins and get_rescue_plugin_comments when current repair knowledge is useful. Agent comments must be created with draft_rescue_plugin_comment. publish_rescue_plugin_comment only creates a user-confirmation card; never claim publication until the user clicks it."""

        internal fun composeSystemPrompt(pluginContext: String): String {
            if (pluginContext.isBlank()) return RESCUE_SYSTEM_PROMPT
            return buildString {
                append(RESCUE_SYSTEM_PROMPT.trimEnd())
                append("\n\nInstalled and active Rescue plugin session context:\n\n")
                append(pluginContext.trim())
            }
        }

        internal fun composeTurnMessage(userMessage: String, pluginContext: String): String {
            if (pluginContext.isBlank()) return userMessage
            return "<assistant_context>\n${pluginContext.trim()}\n</assistant_context>\n\n$userMessage"
        }

        @Volatile private var INSTANCE: RescuePiChatEngine? = null

        fun getInstance(context: Context): RescuePiChatEngine {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: RescuePiChatEngine(context.applicationContext).also { INSTANCE = it }
            }
        }
    }

    private val appContext = context.applicationContext
    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val modelConfigStore = RescueModelConfigStore(appContext)
    private val accountAuth by lazy { RescueDeepSeekAccountAuth(appContext) }
    private val accountTransport by lazy { RescueRustAccountTransport(appContext) }

    internal suspend fun requireDeepSeekAccountGrant() = accountAuth.requireStoredGrantForChat()
    internal suspend fun prepareAccountModel() = RescueAccountModelProvider.get(appContext).prepareTurn()
    private val androidToolDispatcher = RescueToolDispatcher(appContext)
    private val rescuePluginManager by lazy { RescuePluginManager.get(appContext) }
    private val pendingTurns = ConcurrentHashMap<String, PendingTurn>()
    private val pendingCompactions = ConcurrentHashMap<String, PendingCompaction>()
    private val activeRequestByChatId = ConcurrentHashMap<String, String>()
    private val usageByChatId = ConcurrentHashMap<String, Usage>()
    private val openedSessionKeys = ConcurrentHashMap.newKeySet<String>()
    private val sessionPluginContexts = ConcurrentHashMap<String, String>()
    private val androidToolJobs = ConcurrentHashMap<String, Job>()
    private val remoteEventHub = RescuePiRemoteEventHub()
    val remoteEvents: SharedFlow<RescuePiRemoteEvent> = remoteEventHub.events
    private val sessionDirectory = File(appContext.filesDir, ".pi/agent/sessions-rescue")
    private val activeSessionPreferences =
        appContext.getSharedPreferences("pi_rescue_active_sessions", Context.MODE_PRIVATE)
    private val sessionLifecycleLock = Any()

    init {
        sessionDirectory.mkdirs()
        engineScope.launch { pollNativeEvents() }
    }

    fun getUsage(chatId: String): Usage = usageByChatId[chatId] ?: Usage()

    /** Persist an Android-private Rescue model configuration without changing the active ID. */
    suspend fun configureModel(config: ModelConfigData) {
        modelConfigStore.save(config)
    }

    suspend fun defaultModelDisplay(accountModel: RescueAccountTurnModel?): Pair<String, String> {
        if (accountModel != null) return RESCUE_DEEPSEEK_ACCOUNT_PROVIDER_ID to accountModel.modelId
        val config = modelConfigStore.load()
        return config.apiProviderTypeId to config.modelName.substringBefore(',').trim()
    }

    internal fun needsLegacyAccountSeed(chatId: String, sessionKey: String): Boolean =
        chatId == sessionKey && !stableSessionPath(sessionKey).exists()

    fun getActiveSessionKey(chatId: String): String {
        return activeSessionPreferences.getString(chatId, null) ?: chatId
    }

    fun createVariantSessionKey(chatId: String, targetMessageTimestamp: Long): String {
        return "$chatId::variant::$targetMessageTimestamp::${UUID.randomUUID()}"
    }

    fun activateSession(chatId: String, sessionKey: String) {
        activeSessionPreferences.edit().putString(chatId, sessionKey).apply()
    }

    fun replaceActiveSession(chatId: String, newSessionKey: String) {
        synchronized(sessionLifecycleLock) {
            val previousSessionKey = getActiveSessionKey(chatId)
            if (previousSessionKey == newSessionKey) return
            RescueNativeBridge.nativeCancel(previousSessionKey)
            RescueNativeBridge.nativeCloseSession(previousSessionKey)
            openedSessionKeys.remove(previousSessionKey)
            sessionPluginContexts.remove(previousSessionKey)
            activeSessionPreferences.edit().putString(chatId, newSessionKey).commit()
        }
    }

    fun discardSession(chatId: String, sessionKey: String) {
        synchronized(sessionLifecycleLock) {
            pendingTurns.values
                .filter { it.sessionKey == sessionKey }
                .forEach { pending ->
                    pendingTurns.remove(pending.requestId, pending)
                    activeRequestByChatId.remove(chatId, pending.requestId)
                    pending.events.close(CancellationException("Variant session discarded"))
                }
            pendingCompactions.values
                .filter { it.sessionKey == sessionKey }
                .forEach { pending ->
                    pendingCompactions.remove(pending.requestId, pending)
                    pending.events.close(CancellationException("Variant session discarded"))
                }
            cancelAndroidToolWork(chatId)
            RescueNativeBridge.nativeCancel(sessionKey)
            RescueNativeBridge.nativeCloseSession(sessionKey)
            openedSessionKeys.remove(sessionKey)
            sessionPluginContexts.remove(sessionKey)
            if (getActiveSessionKey(chatId) == sessionKey) {
                activeSessionPreferences.edit().remove(chatId).commit()
            }
        }
    }

    fun rotateSession(chatId: String): String {
        val previousSessionKey = getActiveSessionKey(chatId)
        cancel(chatId)
        RescueNativeBridge.nativeCloseSession(previousSessionKey)
        openedSessionKeys.remove(previousSessionKey)
        sessionPluginContexts.remove(previousSessionKey)
        val sessionKey = "$chatId::room::${UUID.randomUUID()}"
        activateSession(chatId, sessionKey)
        return sessionKey
    }

    suspend fun compact(
        chatId: String,
        instructions: String,
        onState: suspend (InputProcessingState) -> Unit,
    ): Boolean {
        val sessionKey = getActiveSessionKey(chatId)
        if (!openedSessionKeys.contains(sessionKey)) return false
        val requestId = UUID.randomUUID().toString()
        val eventChannel = Channel<JSONObject>(32)
        val pending = PendingCompaction(chatId, sessionKey, requestId, eventChannel)
        pendingCompactions[requestId] = pending

        try {
            val accepted =
                JSONObject(RescueNativeBridge.nativeCompact(sessionKey, instructions, requestId))
            check(accepted.optBoolean("ok", false)) {
                accepted.optString("error", "Pi Agent rejected manual compaction")
            }
            while (true) {
                val event = eventChannel.receive()
                when (event.getString("type")) {
                    "auto_compaction_start" -> {
                        onState(
                            InputProcessingState.Summarizing(
                                "Rescue Pi 正在压缩上下文"
                            )
                        )
                    }
                    "auto_compaction_end" -> {
                        check(event.optBoolean("success", false)) {
                            event.optString("error", "Pi Agent compaction failed")
                        }
                        onState(InputProcessingState.Idle)
                        return true
                    }
                    "error" -> {
                        throw IllegalStateException(
                            event.optString("message", "Pi Agent compaction failed")
                        )
                    }
                }
            }
        } catch (error: CancellationException) {
            RescueNativeBridge.nativeCancel(sessionKey)
            throw error
        } catch (error: Exception) {
            RescueNativeBridge.nativeCancel(sessionKey)
            throw error
        } finally {
            pendingCompactions.remove(requestId, pending)
            eventChannel.close()
        }
    }

    fun send(request: TurnRequest, streamScope: CoroutineScope, accountModel: RescueAccountTurnModel?): SharedStream<String> {
        val requestId = UUID.randomUUID().toString()
        val eventChannel = Channel<JSONObject>(TURN_EVENT_CAPACITY)
        val toolCatalog = RescueToolCatalog.default(
            useTermuxHomeRepository = appContext.packageName == NATIVE_APPLICATION_ID,
        )
        val pending =
            PendingTurn(
                chatId = request.chatId,
                sessionKey = request.sessionKey,
                requestId = requestId,
                events = eventChannel,
                onState = request.onState,
                onToolInvocation = request.onToolInvocation,
                request = request,
                toolCatalog = toolCatalog,
            )

        val output = stream<String> {
            val registered = synchronized(sessionLifecycleLock) {
                if (activeRequestByChatId.putIfAbsent(request.chatId, requestId) != null) false
                else { pendingTurns[requestId] = pending; true }
            }
            if (!registered) {
                request.onState(InputProcessingState.Error("上一轮尚未结束，请稍后再发。"))
                return@stream
            }
            usageByChatId[request.chatId] = Usage()

            var accountGrant: String? = null
            try {
                require(accountModel == null || request.images.isEmpty()) { "DeepSeek 账号模型不支持图片。" }
                request.onState(InputProcessingState.Connecting("Connecting to Pi Agent"))
                openSession(pending, accountModel)
                rescuePluginManager.markSessionExecuting(request.chatId)
                val turnContext =
                    try {
                        rescuePluginManager.assistantContext("turn", request.message)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        AppLogger.w(TAG, "Unable to load Rescue plugin turn context", failure)
                        ""
                    }
                val promptText = composeTurnMessage(request.message, turnContext)
                val encodedImages = encodeImages(request.images)
                val grant = accountModel?.let { accountAuth.grantForPiTurn(it) }
                accountGrant = grant
                val imagesJson = if (encodedImages.isEmpty()) null else JSONArray(encodedImages.map { image ->
                    JSONObject().put("data", image.data).put("mimeType", image.mimeType)
                }).toString()
                currentCoroutineContext().ensureActive()
                val accepted = JSONObject(withPendingTurn(pending) {
                    when {
                        grant != null -> RescueNativeBridge.nativePromptAccount(request.sessionKey, promptText, requestId, grant)
                        imagesJson == null -> RescueNativeBridge.nativePrompt(request.sessionKey, promptText, requestId)
                        else -> RescueNativeBridge.nativePromptWithContent(request.sessionKey, promptText, imagesJson, requestId)
                    }
                })
                check(accepted.optBoolean("ok", false)) {
                    accepted.optString("error", "Pi Agent rejected the prompt")
                }

                request.onState(InputProcessingState.Receiving("Receiving from Pi Agent"))
                val renderedToolCalls = mutableSetOf<String>()
                val renderedToolResults = mutableSetOf<String>()
                var thinkingOpen = false
                suspend fun closeThinkingMarkup() {
                    if (thinkingOpen) {
                        emit("</think>\n")
                        thinkingOpen = false
                    }
                }
                var completed = false
                while (!completed) {
                    val event = eventChannel.receive()
                    val eventType = event.getString("type")
                    when (eventType) {
                        "text_delta" -> {
                            closeThinkingMarkup()
                            emit(event.getString("delta"))
                        }
                        "thinking_delta" -> {
                            if (!thinkingOpen) {
                                emit("\n<think>")
                                thinkingOpen = true
                            }
                            emit(event.getString("delta"))
                        }
                        "tool_start", "host_tool_request" -> {
                            closeThinkingMarkup()
                            val toolCallId = event.getString("toolCallId")
                            if (renderedToolCalls.add(toolCallId)) {
                                emit(buildToolCallMarkup(event))
                            }
                        }
                        "tool_update" -> Unit
                        "auto_compaction_start" -> {
                            closeThinkingMarkup()
                            request.onState(
                                InputProcessingState.Summarizing(
                                    "Rescue Pi 正在压缩上下文"
                                )
                            )
                        }
                        "auto_compaction_end" -> {
                            check(event.optBoolean("success", false)) {
                                event.optString("error", "Pi Agent compaction failed")
                            }
                            request.onState(
                                InputProcessingState.Receiving("Receiving from Pi Agent")
                            )
                        }
                        "tool_end" -> {
                            closeThinkingMarkup()
                            val toolCallId = event.getString("toolCallId")
                            if (renderedToolResults.add(toolCallId)) {
                                emit(buildToolResultMarkup(event))
                            }
                        }
                        "usage" -> {
                            usageByChatId[request.chatId] =
                                Usage(
                                    inputTokens = event.optInt("inputTokens", 0),
                                    outputTokens = event.optInt("outputTokens", 0),
                                    cachedInputTokens = event.optInt("cachedInputTokens", 0),
                                )
                        }
                        "prompt_completed" -> {
                            closeThinkingMarkup()
                            rescuePluginManager.markSessionWritingMemory(request.chatId)
                            rescuePluginManager.markSessionComplete(request.chatId)
                            RescueActionConversationStore.markCompletedForChat(appContext, request.chatId)
                            completed = true
                        }
                        "prompt_cancelled" -> throw CancellationException("Pi turn cancelled")
                        "error", "prompt_failed" -> {
                            closeThinkingMarkup()
                            val message = event.optString("message", "Pi Agent failed")
                            val rejectedGrant = accountGrant
                            if (rejectedGrant != null && message.contains("rescue_account_session_expired:")) {
                                accountAuth.clearRejectedPiGrant(rejectedGrant)
                                throw RescueDeepSeekAccountException("DeepSeek 账号会话已失效，请重新登录。")
                            }
                            throw IllegalStateException(message)
                        }
                    }
                }
            } catch (error: CancellationException) {
                cancelPendingTurn(pending)
                throw error
            } catch (error: Exception) {
                cancelPendingTurn(pending)
                RescueActionConversationStore.markFailedForChat(appContext, request.chatId)
                AppLogger.e(TAG, "Pi Agent turn failed", error)

                // `send()` is shared through a hot stream whose upstream job is not allowed to
                // fail.  Returning the provider/agent failure as text keeps the current turn
                // readable and lets the stream complete normally, so a subsequent turn can be
                // retried.  Cancellation remains exceptional above and is still propagated.
                val errorMessages =
                    generateSequence<Throwable>(error) { it.cause }
                        .mapNotNull { it.message?.trim()?.takeIf(String::isNotEmpty) }
                        .toList()
                val originalMessage =
                    errorMessages.firstOrNull()
                        ?: error.javaClass.simpleName.takeIf(String::isNotEmpty)
                        ?: "Unknown Pi Agent error"
                val normalizedErrorChain = errorMessages.joinToString(" | ").replace(Regex("\\s+"), " ")
                val message =
                    if (request.images.isNotEmpty() &&
                        (normalizedErrorChain.contains("image", ignoreCase = true) ||
                            normalizedErrorChain.contains("vision", ignoreCase = true) ||
                            normalizedErrorChain.contains("multimodal", ignoreCase = true) ||
                            normalizedErrorChain.contains("modality", ignoreCase = true))
                    ) {
                        "当前模型可能不支持图片识别，请切换支持图片的模型后重试。"
                    } else if (normalizedErrorChain.contains("http 402", ignoreCase = true) ||
                        normalizedErrorChain.contains("insufficient balance", ignoreCase = true)
                    ) {
                        "API 余额不足（HTTP 402，Insufficient Balance）。请更换有额度的模型/API 配置后重试。"
                    } else {
                        "Pi Agent error: $originalMessage"
                    }
                request.onState(InputProcessingState.Error(message))
                emit("\n\n$message\n")
            } finally {
                pendingTurns.remove(requestId, pending)
                activeRequestByChatId.remove(request.chatId, requestId)
                eventChannel.close()
            }
        }

        return output.share(scope = streamScope, replay = STREAM_REPLAY_CHUNKS)
    }

    private fun <T> withPendingTurn(pending: PendingTurn, action: () -> T): T = synchronized(sessionLifecycleLock) {
        if (pendingTurns[pending.requestId] !== pending) throw CancellationException("Pi turn cancelled")
        action()
    }

    private fun cancelPendingTurn(pending: PendingTurn) = synchronized(sessionLifecycleLock) {
        if (pendingTurns[pending.requestId] === pending) {
            RescueNativeBridge.nativeCancel(pending.sessionKey)
            cancelAndroidToolWork(pending.chatId)
        }
    }

    fun cancel(chatId: String): Boolean = synchronized(sessionLifecycleLock) {
        cancelCompactions(chatId)
        val requestId = activeRequestByChatId[chatId]
        val pending = requestId?.let { pendingTurns.remove(it) }
        pending?.events?.close(CancellationException("User cancelled"))
        cancelAndroidToolWork(chatId)
        if (requestId != null) activeRequestByChatId.remove(chatId, requestId)
        RescueNativeBridge.nativeCancel(pending?.sessionKey ?: getActiveSessionKey(chatId))
    }

    fun cancelCompaction(chatId: String): Boolean {
        val hadPending = cancelCompactions(chatId)
        return if (hadPending) {
            RescueNativeBridge.nativeCancel(getActiveSessionKey(chatId))
        } else {
            false
        }
    }

    fun closeSession(chatId: String): Boolean {
        val sessionKey = getActiveSessionKey(chatId)
        cancel(chatId)
        usageByChatId.remove(chatId)
        activeSessionPreferences.edit().remove(chatId).apply()
        openedSessionKeys.remove(sessionKey)
        sessionPluginContexts.remove(sessionKey)
        return RescueNativeBridge.nativeCloseSession(sessionKey)
    }

    private suspend fun openSession(pending: PendingTurn, accountModel: RescueAccountTurnModel?) {
        val request = pending.request
        val toolCatalog = pending.toolCatalog
        require(request.forkFromSessionKey == null) {
            "Rescue Pi does not support forking an existing session yet"
        }
        val config = if (accountModel == null) modelConfigStore.load() else null
        val api = config?.let(::providerApi) ?: "anthropic-messages"
        val model = accountModel?.modelId ?: requireNotNull(config).modelName.substringBefore(',').trim()
        val imageCapability = config?.let {
            RescueImageCapabilityStore(appContext).resolve(
                configId = modelConfigStore.getActiveConfigId(), providerId = it.apiProviderTypeId, modelId = model,
            )
        } ?: RescueImageCapability.UNSUPPORTED
        // Use a conservative local budget when the account directory has no advertised window.
        val contextWindow = config?.let { (it.contextLength * 1024).toInt().coerceAtLeast(4096) } ?: 128_000
        val compactionEnabled = (config?.enableSummary ?: true) && contextWindow >= 4096
        val normalizedThreshold = config?.summaryTokenThreshold?.toDouble()?.coerceIn(0.1, 0.95) ?: 0.8
        val compactionReserveTokens =
            (contextWindow * (1.0 - normalizedThreshold)).toInt().coerceAtLeast(1024)
        val compactionKeepRecentTokens =
            (contextWindow * 0.2).toInt().coerceAtLeast(1024)
        val pluginContext =
            sessionPluginContexts[request.sessionKey]
                ?: try {
                    rescuePluginManager.prepareSession(request.chatId).systemContext
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    AppLogger.w(TAG, "Unable to load Rescue plugin session context", failure)
                    ""
                }
        val sessionPath = stableSessionPath(request.sessionKey)
        val configJson =
            JSONObject()
                .put("chatId", request.sessionKey)
                .put("sessionPath", sessionPath.absolutePath)
                .put("sessionDir", sessionDirectory.absolutePath)
                .put("workingDirectory", request.workingDirectory ?: appContext.filesDir.absolutePath)
                .put("provider", config?.apiProviderTypeId ?: RESCUE_DEEPSEEK_ACCOUNT_PROVIDER_ID)
                .put("api", api)
                .put("model", model)
                // Unknown capabilities remain enabled so the provider can be tried once; the UI
                // asks for confirmation in that case. A known text-only model is blocked before
                // a request is created.
                .put("imageInputSupported", imageCapability != RescueImageCapability.UNSUPPORTED)
                .put("baseUrl", config?.apiEndpoint.orEmpty())
                .put("apiKey", config?.let { resolveApiKey(it) }.orEmpty())
                .put("headers", config?.let { parseJsonObject(it.customHeaders, "customHeaders") } ?: JSONObject())
                .put("systemPrompt", composeSystemPrompt(pluginContext))
                .put("maxTokens", if (config == null) 4096 else if (config.maxTokensEnabled) config.maxTokens else JSONObject.NULL)
                .put(
                    "temperature",
                    if (config?.temperatureEnabled == true) config.temperature else JSONObject.NULL,
                )
                .put("contextWindow", contextWindow)
                .put("enableCompaction", compactionEnabled)
                .put("compactionReserveTokens", compactionReserveTokens)
                .put("compactionKeepRecentTokens", compactionKeepRecentTokens)
                .put("thinkingLevel", if (accountModel != null) "off" else "medium")
                .put("tools", toolCatalog.toJsonArray())
                .put("history", JSONArray(request.legacyAccountHistory.map {
                    JSONObject().put("role", it.role).put("content", it.content).put("timestamp", it.timestamp)
                }))
        if (accountModel != null) {
            val identity = accountTransport.clientIdentity(JSONObject())
            configJson.put("accountVersion", identity.getString("version"))
                .put("accountLocale", identity.getString("locale"))
        }

        val result = JSONObject(withPendingTurn(pending) { RescueNativeBridge.nativeOpenSession(configJson.toString()) })
        check(result.optBoolean("ok", false)) {
            result.optString("error", "Unable to open Pi Agent session")
        }
        sessionPluginContexts.putIfAbsent(request.sessionKey, pluginContext)
        openedSessionKeys.add(request.sessionKey)
    }

    private suspend fun encodeImages(inputs: List<ImageInput>): List<EncodedImage> = withContext(Dispatchers.IO) {
        if (inputs.isEmpty()) return@withContext emptyList()
        require(inputs.size <= MAX_IMAGES_PER_TURN) { "一次最多发送 4 张图片" }
        val output = ArrayList<EncodedImage>(inputs.size)
        var totalBytes = 0L
        inputs.forEach { input ->
            val file = File(input.filePath)
            require(file.isFile) { "图片文件不可读：${input.filePath}" }
            val size = file.length()
            if (size <= 0L || size > MAX_IMAGE_BYTES || totalBytes + size > MAX_TOTAL_IMAGE_BYTES) {
                throw IllegalArgumentException("图片过大，单张不能超过 10MB，单次不能超过 20MB")
            }
            val mimeType = input.mimeType.trim().ifBlank { "image/jpeg" }
            require(mimeType.startsWith("image/", ignoreCase = true)) { "维修模式只支持图片附件" }
            output += EncodedImage(Base64.encodeToString(file.readBytes(), Base64.NO_WRAP), mimeType)
            totalBytes += size
        }
        output
    }


    private suspend fun pollNativeEvents() {
        while (engineScope.isActive) {
            if (pendingTurns.isEmpty() && pendingCompactions.isEmpty()) {
                delay(IDLE_POLL_DELAY_MS)
                continue
            }

            try {
                val events = JSONArray(RescueNativeBridge.nativePollEvents(POLL_BATCH_SIZE))
                for (index in 0 until events.length()) {
                    val event = events.getJSONObject(index)
                    if (event.optString("type") == "account_wire_diagnostic") {
                        accountWireDiagnosticLine(event)?.let { android.util.Log.w("RescueAccountWire", it) }
                        continue // Local diagnostics are not persisted or replayed through the remote/UI event stream.
                    }
                    if (event.getString("type") == "event_queue_overflow") {
                        val error =
                            IllegalStateException(
                                "Pi Agent event queue overflowed by ${event.optLong("dropped", 0)} events"
                            )
                        pendingTurns.values.toList().forEach { pending ->
                            failPendingTurn(pending, error)
                        }
                        pendingCompactions.values.toList().forEach { pending ->
                            failPendingCompaction(pending, error)
                        }
                        continue
                    }
                    val requestId = event.getString("requestId")
                    val pending = pendingTurns[requestId]
                    if (pending == null) {
                        val compaction = pendingCompactions[requestId] ?: continue
                        if (event.getString("chatId") != compaction.sessionKey) continue
                        remoteEventHub.publishNative(compaction.chatId, event)
                        if (compaction.events.trySend(event).isFailure) {
                            failPendingCompaction(
                                compaction,
                                IllegalStateException("Pi compaction event buffer is full or closed"),
                            )
                        }
                        continue
                    }
                    if (event.getString("chatId") != pending.sessionKey) continue

                    remoteEventHub.publishNative(pending.chatId, event)
                    if (event.getString("type") == "host_tool_request") {
                        executeAndroidTool(pending, event)
                    }
                    val delivery = pending.events.trySend(event)
                    if (delivery.isFailure) {
                        failPendingTurn(
                            pending,
                            IllegalStateException("Pi Agent turn event buffer is full or closed"),
                        )
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                AppLogger.e(TAG, "Pi event polling failed", error)
                pendingTurns.values.toList().forEach { pending -> failPendingTurn(pending, error) }
                pendingCompactions.values.toList().forEach { pending ->
                    failPendingCompaction(pending, error)
                }
            }

            delay(IDLE_POLL_DELAY_MS)
        }
    }

    private fun executeAndroidTool(pending: PendingTurn, event: JSONObject) {
        val toolCallId = event.getString("toolCallId")
        val toolName = event.getString("toolName")
        val args = event.getJSONObject("args")

        val jobKey = "${pending.chatId}:$toolCallId"
        if (pendingTurns[pending.requestId] !== pending || !pending.dispatchedTools.add(toolCallId)) return
        val job = engineScope.launch(start = CoroutineStart.LAZY) {
                try {
                    if (pendingTurns[pending.requestId] !== pending) return@launch
                    pending.onToolInvocation(toolName)
                    pending.onState(InputProcessingState.ExecutingTool(toolName))
                    ensureActive()
                    if (pendingTurns[pending.requestId] !== pending) return@launch
                    val completion =
                        androidToolDispatcher.execute(
                            catalog = pending.toolCatalog,
                            toolName = toolName,
                            args = args,
                            onUpdate = {
                                pending.onState(
                                    InputProcessingState.ProcessingToolResult(toolName)
                                )
                            },
                        )
                    check(
                        RescueNativeBridge.nativeCompleteHostTool(
                            toolCallId,
                            completion.toJson().toString(),
                        )
                    ) {
                        "Pi Agent rejected tool result for $toolCallId"
                    }
                    pending.onState(InputProcessingState.Receiving("Receiving from Pi Agent"))
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    AppLogger.e(TAG, "Android tool failed: $toolName", error)
                    val failure =
                        JSONObject()
                            .put(
                                "content",
                                error.message?.takeIf { it.isNotBlank() }
                                    ?: "Tool $toolName failed",
                            )
                            .put("details", JSONObject().put("toolName", toolName))
                            .put("isError", true)
                    val failureDelivered =
                        try {
                            RescueNativeBridge.nativeCompleteHostTool(
                                toolCallId,
                                failure.toString(),
                            )
                        } catch (completionError: Exception) {
                            AppLogger.e(
                                TAG,
                                "Failed to return Android tool error to Rescue Pi: $toolName",
                                completionError,
                            )
                            false
                        }
                    if (!failureDelivered) {
                        AppLogger.e(
                            TAG,
                            "Rescue Pi rejected Android tool error for $toolCallId ($toolName)",
                        )
                    }
                    pending.onState(InputProcessingState.Receiving("Receiving from Rescue Pi"))
                } finally {
                    androidToolJobs.remove(jobKey)
                }
            }
        androidToolJobs[jobKey] = job
        if (pendingTurns[pending.requestId] === pending) job.start()
        else {
            androidToolJobs.remove(jobKey, job)
            job.cancel()
        }
    }

    private fun cancelAndroidToolWork(chatId: String) {
        val jobPrefix = "$chatId:"
        androidToolJobs.entries.removeIf { (key, job) ->
            if (key.startsWith(jobPrefix)) job.cancel()
            key.startsWith(jobPrefix)
        }
    }

    private fun cancelCompactions(chatId: String): Boolean {
        val affected =
            pendingCompactions.values
            .filter { it.chatId == chatId }
        affected.forEach { compaction ->
            pendingCompactions.remove(compaction.requestId, compaction)
            compaction.events.close(CancellationException("User cancelled"))
        }
        return affected.isNotEmpty()
    }

    private fun failPendingTurn(pending: PendingTurn, error: Throwable) {
        if (!pendingTurns.remove(pending.requestId, pending)) return
        activeRequestByChatId.remove(pending.chatId, pending.requestId)
        RescueNativeBridge.nativeCancel(pending.sessionKey)
        cancelAndroidToolWork(pending.chatId)
        pending.events.close(error)
    }

    private fun failPendingCompaction(pending: PendingCompaction, error: Throwable) {
        if (!pendingCompactions.remove(pending.requestId, pending)) return
        RescueNativeBridge.nativeCancel(pending.sessionKey)
        pending.events.close(error)
    }

    private fun providerApi(config: ModelConfigData): String {
        val provider =
            ApiProviderType.fromProviderTypeId(config.apiProviderTypeId)
                ?: throw IllegalArgumentException(
                    "Pi direct provider does not support provider ${config.apiProviderTypeId}"
                )
        require(provider != ApiProviderType.MNN) {
            "MNN local models do not yet have a direct Pi provider"
        }
        require(provider != ApiProviderType.LLAMA_CPP) {
            "Android llama.cpp local models do not yet have a direct Pi provider"
        }
        require(config.apiEndpoint.isNotBlank()) {
            "Pi direct provider requires a non-empty API endpoint for ${config.name}"
        }

        val unsupportedFeatures = buildList {
            if (config.hasCustomParameters) add("custom parameters")
            if (config.topPEnabled) add("topP")
            if (config.topKEnabled) add("topK")
            if (config.presencePenaltyEnabled) add("presencePenalty")
            if (config.frequencyPenaltyEnabled) add("frequencyPenalty")
            if (config.repetitionPenaltyEnabled) add("repetitionPenalty")
            if (config.enableDirectImageProcessing) add("direct image input")
            if (config.enableDirectAudioProcessing) add("direct audio input")
            if (config.enableDirectVideoProcessing) add("direct video input")
            if (config.enableGoogleSearch) add("Google Search grounding")
            if (config.enableClaude1hPromptCache) add("Claude 1h prompt cache")
            if (config.requestLimitPerMinute > 0) add("request rate limiting")
            if (config.maxConcurrentRequests > 0) add("provider concurrency limiting")
        }
        require(unsupportedFeatures.isEmpty()) {
            "Pi direct provider does not support ${unsupportedFeatures.joinToString()} for ${config.name}"
        }
        return when (provider) {
            ApiProviderType.OPENAI_RESPONSES,
            ApiProviderType.OPENAI_RESPONSES_GENERIC -> "openai-responses"
            ApiProviderType.ANTHROPIC,
            ApiProviderType.ANTHROPIC_GENERIC -> "anthropic-messages"
            ApiProviderType.GOOGLE,
            ApiProviderType.GEMINI_GENERIC -> "google-generative-ai"
            else -> "openai-completions"
        }
    }

    private fun resolveApiKey(config: ModelConfigData): String {
        if (!config.useMultipleApiKeys) return config.apiKey

        val enabledKeys = config.apiKeyPool.filter { it.isEnabled }
        val hasAvailabilityMarks =
            enabledKeys.any { it.availabilityStatus != ApiKeyAvailabilityStatus.UNTESTED }
        val candidates =
            if (hasAvailabilityMarks) {
                enabledKeys.filter { it.availabilityStatus == ApiKeyAvailabilityStatus.AVAILABLE }
            } else {
                enabledKeys
            }
        require(candidates.isNotEmpty()) { "No usable API key is enabled for ${config.name}" }
        return candidates[Math.floorMod(config.currentKeyIndex, candidates.size)].key
    }

    private fun stableSessionPath(chatId: String): File {
        val readable = chatId.replace(Regex("[^A-Za-z0-9._-]"), "_").take(48).ifBlank { "chat" }
        val digest =
            MessageDigest.getInstance("SHA-256")
                .digest(chatId.toByteArray(Charsets.UTF_8))
                .take(8)
                .joinToString("") { byte -> "%02x".format(byte) }
        return File(sessionDirectory, "$readable-$digest.jsonl")
    }

    private fun buildToolCallMarkup(event: JSONObject): String {
        val tagName = ChatMarkupRegex.generateRandomToolTagName()
        val args = event.getJSONObject("args")
        return buildString {
            append('\n').append('<').append(tagName).append(" name=\"")
                .append(escapeXml(event.getString("toolName"))).append("\">")
            args.keys().forEach { key ->
                append("\n<param name=\"").append(escapeXml(key)).append("\">")
                    .append(escapeXml(jsonValueToParameter(args.get(key))))
                    .append("</param>")
            }
            append("\n</").append(tagName).append(">\n")
        }
    }

    private fun buildToolResultMarkup(event: JSONObject): String {
        val result =
            ToolResult(
                toolName = event.getString("toolName"),
                success = !event.optBoolean("isError", false),
                result = com.ai.assistance.operit.core.tools.StringResultData(
                    event.optString("content", "")
                ),
                error = event.optString("error").takeIf { it.isNotBlank() },
            )
        val action =
            event.optJSONObject("details")
                ?.optString(WuxianPiSetupContract.DETAIL_DEFERRED_USER_ACTION)
                ?.takeIf { it.isNotBlank() }
        val actionStage =
            event.optJSONObject("details")
                ?.optString(WuxianPiSetupContract.DETAIL_ACTION_STAGE)
                ?.takeIf { it.isNotBlank() }
        val actionToken = event.optString("toolCallId").takeIf { it.isNotBlank() }
        val draftId =
            event.optJSONObject("details")
                ?.optString("draftId")
                ?.takeIf { it.isNotBlank() }
        val pageId =
            event.optJSONObject("details")
                ?.optString("pageId")
                ?.takeIf { it.isNotBlank() }
        return buildString {
            append('\n')
            append(ConversationMarkupManager.formatToolResultForMessage(result))
            append('\n')
            if (action != null) {
                append("<wuxianpi_action operation=\"")
                    .append(escapeXml(action))
                    .append('"')
                if (actionStage != null) {
                    append(" stage=\"").append(escapeXml(actionStage)).append('"')
                }
                if (actionToken != null) {
                    append(" token=\"").append(escapeXml(actionToken)).append('"')
                }
                if (action == RescuePluginContract.TOOL_PUBLISH_COMMENT && draftId != null) {
                    append(" draftId=\"").append(escapeXml(draftId)).append('"')
                }
                if (action == WuxianPiSetupContract.TOOL_OPEN_WUXIANPI && pageId != null) {
                    append(" pageId=\"").append(escapeXml(pageId)).append('"')
                }
                append("></wuxianpi_action>\n")
            }
        }
    }

    private fun parseJsonObject(raw: String, fieldName: String): JSONObject {
        if (raw.isBlank()) return JSONObject()
        return try {
            JSONObject(raw)
        } catch (error: Exception) {
            throw IllegalArgumentException("$fieldName must be a JSON object", error)
        }
    }

    private fun jsonValueToParameter(value: Any): String {
        return when (value) {
            is JSONObject, is JSONArray -> value.toString()
            JSONObject.NULL -> "null"
            else -> value.toString()
        }
    }

    private fun escapeXml(value: String): String {
        return value
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")
    }
}
