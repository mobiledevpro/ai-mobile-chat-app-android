/*
 * Copyright 2025 | Dmitri Chernysh | https://github.com/dmitriy-chernysh
 *
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 */
package com.mobiledevpro.chat.domain.usecase

import android.content.Context
import android.util.Log
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import com.google.ai.edge.litertlm.OpenApiTool
import com.google.ai.edge.litertlm.ToolCall
import com.google.ai.edge.litertlm.tool
import com.mobiledevpro.chat.domain.model.AIState
import com.mobiledevpro.chat.domain.model.AgentSkill
import com.mobiledevpro.chat.domain.model.PromptWrapper
import com.mobiledevpro.chat.util.SkillLoader
import com.mobiledevpro.coroutines.BaseCoroutinesFLowUseCase
import com.mobiledevpro.coroutines.None
import com.mobiledevpro.database.AppDatabase
import com.mobiledevpro.database.entity.ChatMessageEntity
import com.mobiledevpro.download.DownloadManagerHelper
import com.mobiledevpro.filestore.FileStoreManager
import com.mobiledevpro.filestore.FileType
import com.mobiledevpro.tooling.ToolSnippet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapConcat
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Use case to init AI, download model and handle user's messages
 *
 * Documentation to LiteRT-LM: https://ai.google.dev/edge/litert-lm/android
 *
 */

private const val MAX_NUM_TOKENS = 4096

// Tool call rounds in a single answer, protects from endless tool calls
private const val MAX_TOOL_CALL_ROUNDS = 3

class RunLlmUseCase(
    database: AppDatabase,
    private val context: Context,
    private val fileStoreManager: FileStoreManager,
    private val skillLoader: SkillLoader,
    workManager: WorkManager,
) : BaseCoroutinesFLowUseCase<None, AIState>(Dispatchers.IO) {

    // A single thread owns the Engine and the Conversation: creation, streaming, cancellation
    // and closing never run in parallel. The thread stops when idle, so nothing leaks after close().
    private val llmDispatcher = ThreadPoolExecutor(
        1, 1, 60L, TimeUnit.SECONDS, LinkedBlockingQueue()
    ).apply { allowCoreThreadTimeOut(true) }
        .asCoroutineDispatcher()

    // Held while the engine is (re)loaded or the model is answering
    private val llmMutex = Mutex()

    private var engine: Engine? = null
    private var conversation: Conversation? = null

    // True from sending a message until the native side finishes the answer
    private val isAnswering = AtomicBoolean(false)

    private val dao = database.chatMessageDao()
    private var jobMessageUpdate: Job? = null

    private val channelMessageForUpdate = Channel<ChatMessageEntity>(Channel.CONFLATED)
    private var availableSkills: List<AgentSkill> = emptyList()

    private val downloadWorkInfoFlow: Flow<WorkInfo?> =
        DownloadManagerHelper.observeDownload(workManager)

    init {
        availableSkills = loadAvailableSkills()
    }


    @OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
    override fun buildUseCaseFlow(params: None?): Flow<AIState> =
        flow {
            val isExists = DownloadManagerHelper.isDownloaded(fileStoreManager)
            if (isExists) {
                emit(WorkInfo.State.SUCCEEDED)
            } else {
                emitAll(downloadWorkInfoFlow.map { it?.state ?: WorkInfo.State.ENQUEUED })
            }
        }
            .distinctUntilChanged()
            .flatMapLatest { state ->
                Log.d(this@RunLlmUseCase.javaClass.name, "buildUseCaseFlow: $state")
                when (state) {
                    WorkInfo.State.ENQUEUED, WorkInfo.State.RUNNING -> flowOf(AIState.DOWNLOADING_MODEL)
                    WorkInfo.State.SUCCEEDED -> initLLM()
                    WorkInfo.State.FAILED, WorkInfo.State.CANCELLED -> flowOf(AIState.ERROR)
                    else -> {
                        // Check if file exists anyway
                        if (DownloadManagerHelper.isDownloaded(fileStoreManager))
                            initLLM()
                        else
                            flowOf(AIState.IDLE)
                    }
                }
            }
            .flatMapLatest { aIState: AIState ->
                if (aIState == AIState.READY) {
                    getChatMessages()
                        .distinctUntilChanged()
                        .flatMapConcat { chatMessages ->
                            Log.d(
                                "Agent",
                                "buildUseCaseFlow: observing ${chatMessages.size} messages"
                            )

                            val unAnsweredUserMessages =
                                chatMessages.filter { !it.answered && it.isUserMessage }

                            if (unAnsweredUserMessages.isEmpty()) {
                                flowOf(AIState.READY)
                            } else {
                                handleChatMessages(chatMessages = chatMessages)
                            }
                        }
                } else {
                    flowOf(aIState)
                }
            }

    /**
     * Stops the current answer and starts a new conversation (chat history is cleared).
     * The engine stays loaded.
     */
    suspend fun stop() {
        withContext(llmDispatcher) {
            conversation?.cancelProcess()
            llmMutex.withLock {
                closeConversation()
            }
        }
        jobMessageUpdate?.cancel()
    }

    /**
     * Releases the LLM. Call it from ViewModel.onCleared(): viewModelScope is cancelled there already,
     * so the release runs in its own scope.
     */
    fun close() {
        CoroutineScope(llmDispatcher).launch {
            llmMutex.withLock {
                closeConversation()
                engine?.close()
                engine = null
            }
        }
    }

    private fun getChatMessages(): Flow<List<ChatMessageEntity>> =
        dao.selectAllMessages()

    /**
     * Initialize LLM. The engine stays loaded while the model file is the same.
     *
     */
    private fun initLLM(): Flow<AIState> = flow {
        emit(AIState.INITIALIZING)

        val modelFile =
            fileStoreManager.getFile(
                fileName = DownloadManagerHelper.activeModel.localFileName,
                fileType = FileType.TEMP_AI_MODEL
            ) ?: throw RuntimeException("LLM file not found on the device")

        Log.d(
            this@RunLlmUseCase.javaClass.name,
            "initAi: modelFile = ${modelFile.absolutePath}"
        )

        // Loading the weights blocks for seconds, never run it on the main thread
        withContext(llmDispatcher) {
            llmMutex.withLock {
                if (engine?.engineConfig?.modelPath != modelFile.absolutePath) {
                    closeConversation()
                    engine?.close()
                    engine = null

                    // Store the engine only after initialize() returns:
                    // closing an engine whose initialize() threw, throws as well
                    engine = createEngine(modelFile.absolutePath)
                }
            }
        }

        emit(AIState.READY)
    }

    /**
     * GPU is faster, but not every device supports it, so it falls back to CPU
     */
    private fun createEngine(modelPath: String): Engine =
        try {
            initEngine(modelPath, Backend.GPU())
        } catch (e: Exception) {
            Log.w(
                this.javaClass.name,
                "createEngine: GPU backend failed, fallback to CPU: ${e.localizedMessage}"
            )
            initEngine(modelPath, Backend.CPU())
        }

    private fun initEngine(modelPath: String, backend: Backend): Engine =
        Engine(
            EngineConfig(
                modelPath = modelPath,
                backend = backend,
                maxNumTokens = MAX_NUM_TOKENS,
                // Speeds up the next model loading
                cacheDir = context.cacheDir.path
            )
        ).also { it.initialize() }

    /**
     * Tool calls are handled manually (automaticToolCalling = false), so tools can be suspend functions
     * and the UI can show what the agent is doing.
     */
    private fun getOrCreateConversation(): Conversation =
        conversation ?: checkNotNull(engine) { "LLM is not initialized" }
            .createConversation(
                ConversationConfig(
                    systemInstruction = Contents.of(PromptWrapper.createSystemPrompt()),
                    tools = availableSkills.map { skill -> tool(SkillTool(skill)) },
                    automaticToolCalling = false
                )
            )
            .also { conversation = it }

    /**
     * Must run on [llmDispatcher] holding [llmMutex].
     * Never close a conversation while it's answering, cancel the answer first.
     */
    private suspend fun closeConversation() {
        cancelAnswer()
        conversation?.close()
        conversation = null
    }

    /**
     * Must run on [llmDispatcher]. Waits until the native side stops answering.
     */
    private suspend fun cancelAnswer() {
        while (isAnswering.get()) {
            conversation?.cancelProcess()
            delay(100)
        }
    }

    @OptIn(FlowPreview::class)
    private fun handleChatMessages(chatMessages: List<ChatMessageEntity>): Flow<AIState> =
        flow {
            emit(AIState.THINKING)

            // Handle the last user's message
            val lastUserMessage: ChatMessageEntity =
                chatMessages.last { !it.answered && it.isUserMessage }

            val answerCreatedAt = System.currentTimeMillis()

            // It's important to mark the last user's message as answered before inserting or updating the table
            // Otherwise handleMessages() will be called in a loop
            markUserMessageAnswered(lastUserMessage.timeCreated)

            coroutineScope {
                jobMessageUpdate = jobHandleAIMessageUpdate(answerCreatedAt)

                // Insert empty message first to update the text as tokens are received
                val aiAnswerMessage = insertAnswer(
                    createdAt = answerCreatedAt,
                    text = ""
                )

                llmMutex.withLock {
                    val session = withContext(llmDispatcher) {
                        // An answer left from a cancelled collection (e.g. the app went to background)
                        cancelAnswer()
                        getOrCreateConversation()
                    }

                    handleUserPrompt(
                        session = session,
                        userInput = lastUserMessage.text,
                        aiAnswerMessage = aiAnswerMessage,
                        onStateChanged = { state ->
                            emit(state)
                        }
                    )
                }

                // Let the last text update reach the database
                delay(1000)

                jobMessageUpdate?.cancel()
                emit(AIState.COMPLETED)
            }

        }

    private suspend fun insertAnswer(createdAt: Long, text: String): ChatMessageEntity =
        ChatMessageEntity(
            timeCreated = createdAt,
            text = text,
            isUserMessage = false,
            notSent = false,
            answered = false
        ).also { messageEntity ->
            dao.insert(messageEntity)
        }

    private fun markUserMessageAnswered(createdAt: Long) {
        dao.updateAsAnswered(createdAt)
    }

    private fun updateAnswerText(createdAt: Long, text: String) {
        dao.updateText(createdAt, text)
    }

    @OptIn(FlowPreview::class)
    private fun CoroutineScope.jobHandleAIMessageUpdate(answerCreatedAt: Long): Job =
        launch {
            for (msg in channelMessageForUpdate) {
                if (!isActive) return@launch

                if (msg.timeCreated == answerCreatedAt)
                    updateAnswerText(createdAt = answerCreatedAt, text = msg.text)

                delay(100)
            }
        }

    private fun loadAvailableSkills(): List<AgentSkill> =
        skillLoader.loadSkillsFromAssets()

    /**
     * The model answers with text or calls tools.
     * Tool results are sent back to the model until it answers with text.
     */
    private suspend fun handleUserPrompt(
        session: Conversation,
        userInput: String,
        aiAnswerMessage: ChatMessageEntity,
        onStateChanged: suspend (AIState) -> Unit
    ) {
        val answerTextBuilder = StringBuilder()
        var message = Message.user(userInput)

        for (round in 0..MAX_TOOL_CALL_ROUNDS) {
            val toolCalls = mutableListOf<ToolCall>()

            try {
                session.sendMessageStream(message).collect { chunk ->
                    toolCalls += chunk.toolCalls

                    val text = chunk.toString()
                    if (text.isNotEmpty()) {
                        answerTextBuilder.append(text)
                        channelMessageForUpdate.trySend(aiAnswerMessage.copy(text = answerTextBuilder.toString()))
                    }
                }
            } catch (e: CancellationException) {
                // The answer was cancelled by stop(), unless this coroutine is cancelled itself
                currentCoroutineContext().ensureActive()
                return
            }

            Log.i("Agent", "handleUserPrompt: round $round, tool calls: $toolCalls")

            if (toolCalls.isEmpty() || round == MAX_TOOL_CALL_ROUNDS) return

            val toolResponses = toolCalls.map { call ->
                Content.ToolResponse(call.name, executeTool(call, onStateChanged))
            }

            onStateChanged(AIState.THINKING)
            message = Message.tool(Contents.of(toolResponses))
        }
    }

    /**
     * Streams the answer, tracking when the native side finishes it (see [closeConversation])
     */
    private fun Conversation.sendMessageStream(message: Message): Flow<Message> =
        callbackFlow {
            isAnswering.set(true)
            try {
                sendMessageAsync(message, object : MessageCallback {
                    override fun onMessage(message: Message) {
                        trySend(message)
                    }

                    override fun onDone() {
                        isAnswering.set(false)
                        close()
                    }

                    override fun onError(throwable: Throwable) {
                        isAnswering.set(false)
                        close(throwable)
                    }
                })
            } catch (e: Exception) {
                isAnswering.set(false)
                throw e
            }
            // Collector is cancelled before the answer ends: stop generating
            awaitClose {
                if (isAnswering.get() && isAlive) cancelProcess()
            }
        }.flowOn(llmDispatcher)

    private suspend fun executeTool(
        call: ToolCall,
        onStateChanged: suspend (AIState) -> Unit
    ): String {
        Log.i("Agent", "executeTool: ${call.name} ${call.arguments}")

        return when (call.name) {
            "web_search" -> {
                onStateChanged(AIState.WEB_SEARCH)
                ToolSnippet.fetchSearchSnippet(call.arguments["query"]?.toString().orEmpty())
            }

            "view_calendar" -> {
                onStateChanged(AIState.CHECKING_CALENDAR)
                ToolSnippet.fetchCalendarEvents(context)
            }

            else -> "Error: Tool not found"
        }
    }

    /**
     * Describes the skill to the model. Calls are executed by [executeTool].
     */
    private class SkillTool(private val skill: AgentSkill) : OpenApiTool {
        override fun getToolDescriptionJsonString(): String = skill.toolDescriptionJson

        override fun execute(paramsJsonString: String): String =
            throw UnsupportedOperationException("${skill.name} is executed by RunLlmUseCase")
    }
}
