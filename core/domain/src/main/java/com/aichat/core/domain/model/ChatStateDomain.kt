package com.aichat.core.domain.model

data class ChatStateDomain(
    val chatId: String,
    val stage: ChatStage = ChatStage.PLANNING,
    val step: Int = 0,
    val totalSteps: Int = 0
) {
    companion object {
        fun initial(chatId: String) = ChatStateDomain(
            chatId = chatId,
            stage = ChatStage.PLANNING,
            step = 0,
            totalSteps = 0
        )
    }
}