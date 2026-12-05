package com.example.ai

import android.graphics.Bitmap
import android.util.Log
import com.example.data.model.ChatMessage
import com.example.data.model.RoomPersona
import com.google.firebase.Firebase
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.Content
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout

data class GeminiReply(
    val text: String,
    val modelUsed: String
)

class GeminiChatService {

    private fun createModel(
        modelName: String,
        level: ThinkingLevel,
        persona: RoomPersona
    ): GenerativeModel {
        return Firebase.ai.generativeModel(
            modelName = modelName,
            generationConfig = generationConfig {
                thinkingConfig = thinkingConfig {
                    thinkingLevel = level
                }
            },
            systemInstruction = content {
                text(persona.systemPrompt)
            }
        )
    }

    private val primaryModels: Map<RoomPersona, GenerativeModel> by lazy {
        RoomPersona.entries.associateWith { persona ->
            createModel(
                modelName = PRIMARY_MODEL,
                level = ThinkingLevel.LOW,
                persona = persona
            )
        }
    }

    private val fallbackModels: Map<RoomPersona, GenerativeModel> by lazy {
        RoomPersona.entries.associateWith { persona ->
            createModel(
                modelName = FALLBACK_MODEL,
                level = ThinkingLevel.MINIMAL,
                persona = persona
            )
        }
    }

    private fun isTransientAiFailure(e: Exception): Boolean {
        if (e is RequestTimeoutException || e is QuotaExceededException) {
            return true
        }
        if (e is ServerException) {
            val message = e.message.orEmpty().lowercase()
            if ("app check" in message || NON_TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message)) {
                return false
            }
            return TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message) ||
                TRANSIENT_SERVER_ERROR_PHRASES.any { phrase -> phrase in message }
        }
        return false
    }

    private suspend fun <T> runWithFallback(
        persona: RoomPersona,
        block: suspend (model: GenerativeModel, modelName: String) -> T
    ): T {
        val primary = primaryModels.getValue(persona)
        val fallback = fallbackModels.getValue(persona)

        try {
            return withTimeout(PRIMARY_TIMEOUT_MS) {
                block(primary, PRIMARY_MODEL)
            }
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Primary model timed out after ${PRIMARY_TIMEOUT_MS}ms; falling back", e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isTransientAiFailure(e)) {
                throw e
            }
            Log.w(TAG, "Primary model hit transient error; falling back", e)
        }

        return withTimeout(FALLBACK_TIMEOUT_MS) {
            block(fallback, FALLBACK_MODEL)
        }
    }

    suspend fun streamReply(
        persona: RoomPersona,
        historyMessages: List<ChatMessage>,
        userPrompt: String,
        attachedImage: Bitmap? = null,
        onChunk: (accumulatedText: String) -> Unit
    ): GeminiReply {
        val history: List<Content> = historyMessages
            .takeLast(MAX_HISTORY_TURNS)
            .filter { it.text.isNotBlank() }
            .map { msg ->
                val role = if (msg.isFromUser) "user" else "model"
                content(role) {
                    text(msg.text)
                }
            }

        val outgoingContent = content("user") {
            if (attachedImage != null) {
                image(attachedImage)
            }
            text(userPrompt)
        }

        return runWithFallback(persona) { model, modelName ->
            val chat = model.startChat(history = history)
            val accumulatedText = StringBuilder()
            onChunk("")
            chat.sendMessageStream(outgoingContent).collect { chunk ->
                val delta = chunk.text
                if (!delta.isNullOrEmpty()) {
                    accumulatedText.append(delta)
                    onChunk(accumulatedText.toString())
                }
            }
            val finalText = accumulatedText.toString().trim()
            if (finalText.isBlank()) {
                throw IllegalStateException("Gemini mengembalikan respons kosong. Silakan coba lagi.")
            }
            GeminiReply(text = finalText, modelUsed = modelName)
        }
    }

    companion object {
        private const val TAG = "GeminiChatService"
        const val PRIMARY_MODEL = "gemini-4-hydrogen"
        const val FALLBACK_MODEL = "gemini-3.5-flash-lite"
        private const val PRIMARY_TIMEOUT_MS = 25_000L
        private const val FALLBACK_TIMEOUT_MS = 35_000L
        private const val MAX_HISTORY_TURNS = 24

        private val TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:429|503|504)\\b")
        private val NON_TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:400|401|403)\\b")
        private val TRANSIENT_SERVER_ERROR_PHRASES = listOf(
            "unavailable",
            "overloaded",
            "high demand",
            "resource exhausted",
            "resource_exhausted",
            "quota",
            "rate limit",
            "too many requests",
            "deadline exceeded",
        )
    }
}
