package com.aichat.features.chat

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aichat.core.data.datastore.SettingsDataStore
import com.aichat.core.domain.model.ApiCallException
import com.aichat.core.domain.model.AuthException
import com.aichat.core.domain.model.ChatDomain
import com.aichat.core.domain.model.ChatStage
import com.aichat.core.domain.model.ChatStateDomain
import com.aichat.core.domain.model.MessageDomain
import com.aichat.core.domain.model.NetworkException
import com.aichat.core.domain.model.RateLimitException
import com.aichat.core.domain.repository.ChatRepository
import com.aichat.core.domain.repository.ChatStateRepository
import com.aichat.core.domain.repository.ContextSettingsRepository
import com.aichat.core.domain.repository.LongTermMemoryRepository
import com.aichat.core.domain.repository.MessageRepository
import com.aichat.core.domain.repository.ModelRepository
import com.aichat.core.domain.repository.StageSummaryRepository
import com.aichat.core.domain.repository.WorkingMemoryRepository
import com.aichat.core.domain.model.StageSummary
import com.aichat.core.domain.usecase.MemoryContext
import com.aichat.core.domain.usecase.SendMessageUseCase
import com.aichat.core.model.AiProvider
import com.aichat.core.model.MessageType
import com.aichat.core.model.Role
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.UUID
import javax.inject.Inject

@HiltViewModel
class ChatViewModel @Inject constructor(
    private val chatRepository: ChatRepository,
    private val messageRepository: MessageRepository,
    private val modelRepository: ModelRepository,
    private val sendMessageUseCase: SendMessageUseCase,
    private val settingsDataStore: SettingsDataStore,
    private val contextSettingsRepository: ContextSettingsRepository,
    private val workingMemoryRepository: WorkingMemoryRepository,
    private val longTermMemoryRepository: LongTermMemoryRepository,
    private val chatStateRepository: ChatStateRepository,
    private val stageSummaryRepository: StageSummaryRepository
) : ViewModel() {

    private val _uiState = MutableStateFlow(ChatUiState())
    val uiState: StateFlow<ChatUiState> = _uiState.asStateFlow()

    private var currentChat: ChatDomain? = null
    private var userMessageText: String = ""
    private var observeMessagesJob: Job? = null
    private var currentChatId: String? = null
    private var currentTaskNumber: Int = 0

    fun loadChat(chatId: String) {
        currentChatId = chatId
        viewModelScope.launch {
            val chat = chatRepository.getChatById(chatId) ?: return@launch
            currentChat = chat

            val cachedModels = modelRepository.getModels(chat.provider)
            val modelForChat = cachedModels.find { it.id == chat.modelId }
            val modelName = modelForChat?.name ?: chat.modelId
            val contextLimit = modelForChat?.contextLength ?: 0

            _uiState.value = _uiState.value.copy(
                modelName = modelName,
                contextLimit = contextLimit
            )

            // Load summary settings
            val contextSettings = contextSettingsRepository.getSettings(chatId)
            if (contextSettings != null) {
                _uiState.value = _uiState.value.copy(
                    summaryEvery = contextSettings.summaryEvery
                )
            }

            // Load memory context
            val wmId = chat.workingMemoryId
            if (wmId != null) {
                val workingMemory = workingMemoryRepository.getById(wmId)
                if (workingMemory != null) {
                    _uiState.value = _uiState.value.copy(
                        taskName = workingMemory.title
                    )
                }
            }

            // Load long-term memory (user info) for current profile
            val longTermMemories = longTermMemoryRepository.getByProfileId(chat.profileId).first()
            _uiState.value = _uiState.value.copy(
                userInfo = longTermMemories.map { Pair(it.key, it.value) }
            )

            // Load FSM state
            loadChatState(chatId)

            // Load messages
            observeMessages(chatId)
        }
    }

    private suspend fun loadChatState(chatId: String) {
        var state = chatStateRepository.get(chatId)
        val isNew = state == null
        if (isNew) {
            // Create initial state
            state = ChatStateDomain.initial(chatId)
            chatStateRepository.upsert(state)

            // Insert initial stage change bubble
            val stageMsg = MessageDomain(
                id = UUID.randomUUID().toString(),
                chatId = chatId,
                role = Role.SYSTEM,
                messageType = MessageType.STAGE_CHANGE,
                text = "🧠 Этап: Планирование"
            )
            messageRepository.insertMessage(stageMsg)
        }
        _uiState.value = _uiState.value.copy(
            currentStage = state.stage,
            currentStep = state.step,
            totalSteps = state.totalSteps
        )

        currentTaskNumber = stageSummaryRepository.getMaxTaskNumber(chatId) + 1
    }

    private fun observeMessages(chatId: String) {
        observeMessagesJob?.cancel()
        observeMessagesJob = viewModelScope.launch {
            messageRepository.getMessagesByChatId(chatId).collect { messages ->
                val totalTokens = messages.sumOf { it.totalTokens }
                val totalCost = messages.sumOf { it.costUsd }

                _uiState.value = _uiState.value.copy(
                    messages = messages,
                    totalTokens = totalTokens,
                    totalCost = totalCost
                )
            }
        }
    }

    fun updateMessageText(text: String) {
        userMessageText = text
    }

    fun sendMessage() {
        val text = userMessageText.trim()
        if (text.isEmpty() || currentChat == null) return

        val chat = currentChat!!
        _uiState.value = _uiState.value.copy(
            isLoading = true,
            error = null,
            streamingText = null,
            showStageConfirm = null,
            hasStageCompleteMarker = false
        )
        userMessageText = ""

        viewModelScope.launch {
            try {
                // Generate chat title from first message if still default
                val currentTitle = chatRepository.getChatById(chat.id)?.title
                if (currentTitle == "New Chat") {
                    val title = text.take(50).replace("\n", " ")
                    chatRepository.updateChatTitle(chat.id, title)
                }

                // Load messages history
                val history = messageRepository.getMessagesByChatId(chat.id).first()

                // Get custom API key from settings
                val customApiKey = when (chat.provider) {
                    AiProvider.OPENROUTER -> settingsDataStore.openRouterApiKey.first() ?: ""
                    AiProvider.DEEPSEEK -> settingsDataStore.deepSeekApiKey.first() ?: ""
                }

                // Build memory context from current state
                val memoryContext = MemoryContext(
                    taskName = _uiState.value.taskName,
                    userInfo = _uiState.value.userInfo
                )

                // Build current FSM state
                val chatState = ChatStateDomain(
                    chatId = chat.id,
                    stage = _uiState.value.currentStage,
                    step = _uiState.value.currentStep,
                    totalSteps = _uiState.value.totalSteps
                )

                // If current stage is DONE and user sends a new prompt → switch to PLANNING
                if (_uiState.value.currentStage == ChatStage.DONE) {
                    chatStateRepository.setStage(chat.id, ChatStage.PLANNING)
                    _uiState.value = _uiState.value.copy(
                        currentStage = ChatStage.PLANNING,
                        currentStep = 0,
                        showStageConfirm = null,
                        hasStageCompleteMarker = false
                    )
                    chatStateRepository.setStep(chat.id, 0)
                    currentTaskNumber = stageSummaryRepository.getMaxTaskNumber(chat.id) + 1
                }

                // Load stage summaries for context
                val stageSummaries = stageSummaryRepository.getByChatId(chat.id)

                // Send request — useCase inserts user message into DB, returns result
                val result = sendMessageUseCase(
                    chatId = chat.id,
                    text = text,
                    provider = chat.provider,
                    modelId = chat.modelId,
                    messagesHistory = history,
                    customApiKey = customApiKey,
                    memoryContext = memoryContext,
                    chatState = chatState,
                    stageSummaries = stageSummaries
                )

                // --- Process FSM markers ---
                processFsmMarkers(chat.id, result)

                // Update total tokens and cost (assistant message only)
                val assMsg = result.assistantMessage
                val s = _uiState.value
                _uiState.value = _uiState.value.copy(
                    totalTokens = s.totalTokens + assMsg.totalTokens,
                    totalCost = s.totalCost + assMsg.costUsd
                )

                // Streaming animation
                val fullText = assMsg.text
                _uiState.value = _uiState.value.copy(isLoading = false, streamingText = "")

                for (i in fullText.indices) {
                    val partial = fullText.substring(0, i + 1)
                    _uiState.value = _uiState.value.copy(streamingText = partial)
                    delay(25)
                }

                // Done — insert assistant message into DB, then clear streaming
                messageRepository.insertMessage(result.assistantMessage)
                _uiState.value = _uiState.value.copy(streamingText = null)

            } catch (e: AuthException) {
                Log.e("ChatViewModel", "sendMessage auth error", e)
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    streamingText = null,
                    error = "❌ Неверный API ключ"
                )
            } catch (e: RateLimitException) {
                Log.e("ChatViewModel", "sendMessage rate limited", e)
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    streamingText = null,
                    error = "⏳ Превышен лимит запросов, подождите"
                )
            } catch (e: ApiCallException) {
                Log.e("ChatViewModel", "sendMessage api error: ${e.statusCode}", e)
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    streamingText = null,
                    error = "⚠️ Ошибка сервера: ${e.message}"
                )
            } catch (e: NetworkException) {
                Log.e("ChatViewModel", "sendMessage network error", e)
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    streamingText = null,
                    error = "🌐 Нет соединения с сервером"
                )
            } catch (e: Exception) {
                Log.e("ChatViewModel", "sendMessage failed", e)
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    streamingText = null,
                    error = "❓ Неизвестная ошибка: ${e.message}"
                )
            }
        }
    }

    private suspend fun generateStageSummary(chatId: String, stage: ChatStage) {
        // Use sendMessageUseCase to generate summary via last messages + context summary
        // Store directly in stageSummaryRepository
        // For now this is a placeholder — summary generation requires providerService
        // which is handled inside SendMessageUseCase context. We'll generate on next send.
        // The actual generation happens when LLM responds with [STAGE_COMPLETE]
        // in processFsmMarkers — we'll save summary from the context compressor there.
    }

    private suspend fun processFsmMarkers(chatId: String, result: com.aichat.core.domain.usecase.SendMessageResult) {
        var updated = _uiState.value.copy(hasStageCompleteMarker = result.fsmStageComplete)

        // Process step marker (use local val to avoid cross-module smart-cast issues)
        val parsedStep = result.fsmParsedStep
        if (parsedStep != null) {
            val newStep = parsedStep - 1 // convert 1-based to 0-based
            if (newStep != updated.currentStep) {
                updated = updated.copy(currentStep = newStep)
                chatStateRepository.setStep(chatId, newStep)
            }
        }

        // Process total steps marker
        val parsedTotalSteps = result.fsmParsedTotalSteps
        if (parsedTotalSteps != null) {
            updated = updated.copy(totalSteps = parsedTotalSteps)
            chatStateRepository.setTotalSteps(chatId, parsedTotalSteps)
        }

        // Process stage complete — show confirm dialog
        if (result.fsmStageComplete) {
            val confirmInfo = buildStageConfirmInfo(updated.currentStage, result.fsmTargetStage)
            updated = updated.copy(showStageConfirm = confirmInfo)
        }

        _uiState.value = updated
    }

    private fun buildStageConfirmInfo(
        currentStage: ChatStage,
        targetStage: ChatStage?
    ): StageConfirmInfo? {
        val target = targetStage ?: when (currentStage) {
            ChatStage.PLANNING -> ChatStage.EXECUTION
            ChatStage.EXECUTION -> ChatStage.DONE
            ChatStage.DONE -> ChatStage.EXECUTION // reopen
        }

        val (confirm, reject) = when (currentStage) {
            ChatStage.PLANNING -> "✅ Приступить к выполнению" to "🔄 Продолжить уточнение"
            ChatStage.EXECUTION -> "✅ Завершить задачу" to "🔄 Нужно ещё доработать"
            ChatStage.DONE -> "🔄 Вернуться к выполнению" to "❌ Нет, спасибо"
        }

        return StageConfirmInfo(
            currentStage = currentStage,
            targetStage = target,
            confirmLabel = confirm,
            rejectLabel = reject
        )
    }

    private fun buildStageChangeText(targetStage: ChatStage): String {
        return when (targetStage) {
            ChatStage.PLANNING -> "🧠 Этап: Планирование"
            ChatStage.EXECUTION -> "⚡ Этап: Выполнение"
            ChatStage.DONE -> "🎉 Этап: Завершено"
        }
    }

    fun confirmStageTransition() {
        val confirmInfo = _uiState.value.showStageConfirm ?: return
        val chatId = currentChatId ?: return

        viewModelScope.launch {
            // 1. Insert stage change bubble
            val stageText = buildStageChangeText(confirmInfo.targetStage)
            val stageMessage = MessageDomain(
                id = UUID.randomUUID().toString(),
                chatId = chatId,
                role = Role.SYSTEM,
                messageType = MessageType.STAGE_CHANGE,
                text = stageText,
                textClean = ""
            )
            messageRepository.insertMessage(stageMessage)

            // 2. Update stage in DB
            chatStateRepository.setStage(chatId, confirmInfo.targetStage)
            chatStateRepository.setStep(chatId, 0)

            // 3. Update UI
            _uiState.value = _uiState.value.copy(
                currentStage = confirmInfo.targetStage,
                currentStep = 0,
                showStageConfirm = null,
                hasStageCompleteMarker = false
            )

            // 4. Auto-send to LLM for the next stage
            autoSendStage(confirmInfo.currentStage, confirmInfo.targetStage)
        }
    }

    fun rejectStageTransition() {
        val confirmInfo = _uiState.value.showStageConfirm ?: return

        // DONE → just hide buttons, wait for user message
        if (confirmInfo.currentStage == ChatStage.DONE) {
            _uiState.value = _uiState.value.copy(
                showStageConfirm = null,
                hasStageCompleteMarker = false
            )
            return
        }

        // PLANNING or EXECUTION → hide buttons and auto-send continue trigger
        _uiState.value = _uiState.value.copy(
            showStageConfirm = null,
            hasStageCompleteMarker = false
        )

        val chatId = currentChatId ?: return
        viewModelScope.launch {
            autoSendStage(confirmInfo.currentStage, confirmInfo.currentStage)
        }
    }

    private fun autoSendStage(currentStage: ChatStage, targetStage: ChatStage) {
        val triggerText = when {
            currentStage == ChatStage.PLANNING && targetStage == ChatStage.EXECUTION -> "Начинаю выполнение задачи"
            currentStage == ChatStage.EXECUTION && targetStage == ChatStage.DONE -> "Задача выполнена"
            currentStage == ChatStage.DONE && targetStage == ChatStage.EXECUTION -> "Продолжаю выполнение"
            currentStage == ChatStage.PLANNING && targetStage == ChatStage.PLANNING -> "Продолжить уточнение"
            currentStage == ChatStage.EXECUTION && targetStage == ChatStage.EXECUTION -> "Нужна доработка"
            else -> return
        }
        userMessageText = triggerText
        sendMessage()
    }

    fun updateSummaryEvery(summaryEvery: Int) {
        val chatId = currentChat?.id ?: return
        viewModelScope.launch {
            val settings = com.aichat.core.domain.model.ContextSettingsDomain(
                chatId = chatId,
                summaryEvery = summaryEvery
            )
            contextSettingsRepository.upsertSettings(settings)
            _uiState.value = _uiState.value.copy(
                summaryEvery = summaryEvery
            )
        }
    }
}