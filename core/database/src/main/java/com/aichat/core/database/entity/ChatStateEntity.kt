package com.aichat.core.database.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "chat_state",
    foreignKeys = [
        ForeignKey(
            entity = ChatEntity::class,
            parentColumns = ["id"],
            childColumns = ["chat_id"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index("chat_id")]
)
data class ChatStateEntity(
    @PrimaryKey
    @ColumnInfo(name = "chat_id") val chatId: String,
    @ColumnInfo(name = "stage") val stage: String,
    @ColumnInfo(name = "step") val step: Int = 0,
    @ColumnInfo(name = "total_steps") val totalSteps: Int = 0,
    @ColumnInfo(name = "updated_at") val updatedAt: Long = System.currentTimeMillis()
)