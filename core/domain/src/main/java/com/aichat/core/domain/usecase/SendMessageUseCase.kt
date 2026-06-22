package com.aichat.core.domain.usecase

import com.aichat.core.common.util.TextCleaner
import com.aichat.core.domain.model.ChatStage
import com.aichat.core.domain.model.ChatStateDomain
import com.aichat.core.domain.model.MessageDomain
import com.aichat.core.domain.model.StageSummary
import com.aichat.core.domain.repository.ChatStateRepository
import com.aichat.core.domain.repository.ContextSettingsRepository
import com.aichat.core.domain.repository.MessageRepository
import com.aichat.core.domain.service.AiProviderService
import com.aichat.core.domain.service.CompressedContext
import com.aichat.core.domain.service.ContextCompressor
import com.aichat.core.domain.service.ContextSummaryData
import com.aichat.core.domain.service.SummaryResult
import com.aichat.core.model.AiProvider
import com.aichat.core.model.MessageType
import com.aichat.core.model.Role
import java.util.UUID
import javax.inject.Inject

data class SendMessageResult(
    val userMessage: MessageDomain,
    val assistantMessage: MessageDomain,
    val compressedContext: CompressedContext? = null,
    val summaryResult: SummaryResult? = null,
    val summaryMessage: MessageDomain? = null,
    // FSM markers parsed from assistant response
    val fsmParsedStep: Int? = null,
    val fsmParsedTotalSteps: Int? = null,
    val fsmStageComplete: Boolean = false,
    val fsmTargetStage: ChatStage? = null
)

data class MemoryContext(
    val taskName: String? = null,
    val userInfo: List<Pair<String, String>> = emptyList()
)

class SendMessageUseCase @Inject constructor(
    private val messageRepository: MessageRepository,
    private val contextSettingsRepository: ContextSettingsRepository,
    private val contextCompressor: ContextCompressor,
    private val chatStateRepository: ChatStateRepository,
    private val aiProviders: Map<String, @JvmSuppressWildcards AiProviderService>
) {
    suspend operator fun invoke(
        chatId: String,
        text: String,
        provider: AiProvider,
        modelId: String,
        messagesHistory: List<MessageDomain>,
        customApiKey: String,
        memoryContext: MemoryContext? = null,
        // FSM state from outside
        chatState: ChatStateDomain? = null,
        // Stage summaries from previous completed stages
        stageSummaries: List<StageSummary> = emptyList()
    ): SendMessageResult {
        val cleanText = TextCleaner.clean(text)

        val userMessage = MessageDomain(
            id = UUID.randomUUID().toString(),
            chatId = chatId,
            role = Role.USER,
            text = text,
            textClean = cleanText
        )
        messageRepository.insertMessage(userMessage)

        val providerService = aiProviders[provider.name]
            ?: throw IllegalArgumentException("No provider service for ${provider.name}")

        // Use textClean from history, filter out messages that become empty after cleaning
        val cleanHistory = messagesHistory
            .filter { TextCleaner.isEmptyAfterClean(it.text).not() }
            .map { it.copy(text = it.textClean.ifBlank { it.text }) }

        val cleanUserMessage = userMessage.copy(text = cleanText)

        // --- Summary logic: generate summary BEFORE main request ---
        val settings = contextSettingsRepository.getSettings(chatId)
        var summaryResult: SummaryResult? = null
        var currentSummaryText: String? = null

        if (settings != null && settings.summaryEvery > 0) {
            val userMsgCount = (messagesHistory.size + 1) / 2

            if (userMsgCount > 0 && userMsgCount % settings.summaryEvery == 0) {
                val lastSummaryData = contextCompressor.getLastSummary(chatId)

                if (lastSummaryData == null || userMsgCount != lastSummaryData.lastSummarizedUserMsgCount) {
                    val messagesToSummarize: List<MessageDomain>
                    val existingSummaryForPrompt: String?

                    if (lastSummaryData != null) {
                        val lastNPairs = settings.summaryEvery * 2
                        messagesToSummarize = cleanHistory
                            .takeLast(lastNPairs.coerceAtMost(cleanHistory.size))
                        existingSummaryForPrompt = lastSummaryData.summaryText
                    } else {
                        val firstNPairs = settings.summaryEvery * 2
                        messagesToSummarize = cleanHistory
                            .take(firstNPairs.coerceAtMost(cleanHistory.size))
                        existingSummaryForPrompt = null
                    }

                    if (messagesToSummarize.isNotEmpty()) {
                        val result = contextCompressor.generateSummary(
                            providerService = providerService,
                            apiKey = customApiKey,
                            modelId = modelId,
                            newMessages = messagesToSummarize,
                            existingSummary = existingSummaryForPrompt
                        )

                        summaryResult = result
                        currentSummaryText = result.summaryText

                        val summaryMessage = MessageDomain(
                            id = UUID.randomUUID().toString(),
                            chatId = chatId,
                            role = Role.SYSTEM,
                            messageType = MessageType.SUMMARY,
                            text = "📝 summary | ↑${result.totalTokens} | \$${"%.6f".format(result.costUsd)}",
                            textClean = "",
                            totalTokens = result.totalTokens,
                            costUsd = result.costUsd
                        )
                        messageRepository.insertMessage(summaryMessage)

                        val data = ContextSummaryData(
                            chatId = chatId,
                            summaryText = result.summaryText,
                            messageCount = messagesToSummarize.size,
                            lastSummarizedUserMsgCount = userMsgCount
                        )
                        contextCompressor.saveSummary(data)
                    }
                } else {
                    currentSummaryText = lastSummaryData.summaryText
                }
            } else {
                currentSummaryText = contextCompressor.getLastSummary(chatId)?.summaryText
            }
        }
        // --- End summary logic ---

        // --- Build stage system prompt ---
        val stageSystemPrompt = chatState?.let { buildStagePrompt(it, stageSummaries) }

        // Build memory context prompt with @scope grouping
        val memorySystemPrompt = if (memoryContext != null) {
            val parts = mutableListOf<String>()
            if (memoryContext.taskName != null) {
                parts.add("[Task: ${memoryContext.taskName}]")
            }
            if (memoryContext.userInfo.isNotEmpty()) {
                // Group by @scope prefix
                // Key starts with "@<scope>" → belongs to that scope
                // Otherwise → belongs to "Я"
                val grouped = mutableMapOf<String, MutableList<Pair<String, String>>>()
                for ((k, v) in memoryContext.userInfo) {
                    val trimmedKey = k.trim()
                    if (trimmedKey.startsWith("@")) {
                        val spaceIdx = trimmedKey.indexOf(' ')
                        val scope = if (spaceIdx > 0) trimmedKey.substring(1, spaceIdx).trim() else trimmedKey.substring(1).trim()
                        val attr = if (spaceIdx > 0) trimmedKey.substring(spaceIdx + 1).trim() else ""
                        grouped.getOrPut(scope) { mutableListOf() }.add(attr to v)
                    } else {
                        grouped.getOrPut("Я") { mutableListOf() }.add(trimmedKey to v)
                    }
                }
                // Build lines: "Я:" first, then others sorted alphabetically
                val lines = mutableListOf<String>()
                val myScope = grouped.remove("Я")
                if (myScope != null) {
                    lines.add("Я:")
                    for ((attr, v) in myScope) {
                        lines.add("  ${attr}: ${v}")
                    }
                }
                for (scope in grouped.keys.sorted()) {
                    lines.add("${scope}:")
                    for ((attr, v) in grouped[scope]!!) {
                        lines.add("  ${attr}: ${v}")
                    }
                }
                parts.add("[User Info]\n${lines.joinToString("\n")}")
            }
            if (parts.isNotEmpty()) parts.joinToString("\n") else null
        } else null

        // Combine system prompts
        val combinedSystemPrompt = listOfNotNull(
            memorySystemPrompt?.let { TextCleaner.clean(it) },
            stageSystemPrompt
        ).ifEmpty { null }?.joinToString(" ")

        // Compress context with current summary text and combined prompts
        val compressed = contextCompressor.compress(
            messages = cleanHistory + cleanUserMessage,
            settings = settings,
            chatId = chatId,
            currentSummaryText = currentSummaryText,
            memorySystemPrompt = combinedSystemPrompt
        )

        val result = providerService.chat(
            apiKey = customApiKey,
            modelId = modelId,
            messages = compressed.history
        )

        val fullText = result.fullText

        // --- Parse FSM markers from response ---
        val fsmParsedStep = parseStepMarker(fullText)
        val fsmParsedTotalSteps = parseTotalStepsMarker(fullText)
        val fsmStageComplete = fullText.contains("[STAGE_COMPLETE]")
        val fsmTargetStage = parseStageMarker(fullText)

        // Clean markers from display text before saving
        val cleanFullText = cleanMarkers(fullText)

        val assistantMessage = MessageDomain(
            id = UUID.randomUUID().toString(),
            chatId = chatId,
            role = Role.ASSISTANT,
            text = cleanFullText,
            textClean = TextCleaner.clean(cleanFullText),
            totalTokens = result.totalTokens,
            promptTokens = result.promptTokens,
            completionTokens = result.completionTokens,
            costUsd = result.costUsd,
            promptCost = result.promptCost,
            completionCost = result.completionCost
        )

        return SendMessageResult(
            userMessage = userMessage,
            assistantMessage = assistantMessage,
            compressedContext = if (compressed.usedSummary) compressed else null,
            summaryResult = summaryResult,
            summaryMessage = null,
            fsmParsedStep = fsmParsedStep,
            fsmParsedTotalSteps = fsmParsedTotalSteps,
            fsmStageComplete = fsmStageComplete,
            fsmTargetStage = fsmTargetStage
        )
    }

    private fun parseStepMarker(text: String): Int? {
        val regex = """\[STEP:\s*(\d+)]""".toRegex()
        return regex.find(text)?.groupValues?.get(1)?.toIntOrNull()
    }

    private fun parseTotalStepsMarker(text: String): Int? {
        val regex = """\[STEPS:\s*(\d+)]""".toRegex()
        return regex.find(text)?.groupValues?.get(1)?.toIntOrNull()
    }

    private fun parseStageMarker(text: String): ChatStage? {
        val regex = """\[STAGE:\s*(\w+)]""".toRegex()
        val value = regex.find(text)?.groupValues?.get(1) ?: return null
        return try {
            ChatStage.valueOf(value)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun cleanMarkers(text: String): String {
        val stepRegex = """\[STEP:\s*\d+]""".toRegex()
        val stepsRegex = """\[STEPS:\s*\d+]""".toRegex()
        val stageCompleteRegex = """\[STAGE_COMPLETE]""".toRegex()
        val stageRegex = """\[STAGE:\s*\w+]""".toRegex()
        return text
            .replace(stepRegex, "")
            .replace(stepsRegex, "")
            .replace(stageCompleteRegex, "")
            .replace(stageRegex, "")
            .trim()
    }

    private fun buildStagePrompt(chatState: ChatStateDomain, stageSummaries: List<StageSummary> = emptyList()): String? {
        val basePrompt = when (chatState.stage) {
            ChatStage.PLANNING -> TextCleaner.clean(
                "[STAGE: PLANNING] You are in the PLANNING phase. " +
                "Ask questions only. No suggestions, no solutions, no code, no recommendations. " +
                "If the user answers a question, that topic is closed. Do not ask about it again even in a different form. " +
                "If the user rejects a question or says it is irrelevant, accept it and move to the next topic. " +
                "Keep asking questions until you have gathered all the information needed to execute the task. " +
                "If the user explicitly says \"enough\", \"let's proceed\" or similar, force [STAGE_COMPLETE] even if some questions remain unanswered. " +
                "Before outputting [STAGE_COMPLETE] write a brief summary of what was learned. " +
                "The number of question answer exchanges is not fixed and depends on the task complexity."
            )
            ChatStage.EXECUTION -> {
                val stepText = if (chatState.totalSteps > 0) {
                    "Step ${chatState.step + 1}/${chatState.totalSteps}."
                } else {
                    "Break the task into steps as you go."
                }
                TextCleaner.clean(
                    "[STAGE: EXECUTION] $stepText " +
                    "Execute the plan. Follow the requirements gathered earlier. " +
                    "Provide solutions, code, recommendations in a clear structured format. " +
                    "When step done, if more steps remain output [STEP: N]. " +
                    "When all steps done append [STAGE_COMPLETE]. " +
                    "If you discover a flaw in the plan, flag it and suggest a fix — do not proceed blindly."
                )
            }
            ChatStage.DONE -> TextCleaner.clean(
                "[STAGE: DONE] " +
                "Task completed. Summarize result. " +
                "Ask if user needs anything else. " +
                "To reopen output [STAGE: EXECUTION] [STAGE_COMPLETE]."
            )
        }

        // Append stage summaries from previous completed tasks
        return if (stageSummaries.isNotEmpty()) {
            val block = stageSummaries.joinToString("; ") { summary ->
                "[Completed task ${summary.taskNumber}, Stage ${summary.stage.label}: ${summary.summaryText}]"
            }
            TextCleaner.clean("$basePrompt [Previous completed stages: $block]")
        } else {
            basePrompt
        }
    }
}
