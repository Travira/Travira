package com.example.travira.remote

import retrofit2.http.*

// Chat API: POST api/chat (requires Bearer token).
// The backend selects the OpenRouter model; API credentials stay server-side.

data class ChatHistoryTurn(
    val role: String, // "user" | "model"
    val text: String
)

data class ChatRequest(
    val message: String,
    val history: List<ChatHistoryTurn> = emptyList()
)

data class ChatResponse(
    val success: Boolean = false,
    val reply: String? = null,
    val message: String? = null,
    val model: String? = null
)

interface ChatApi {
    @POST("api/chat")
    suspend fun chat(
        @Header("Authorization") bearer: String,
        @Body body: ChatRequest
    ): ChatResponse
}
