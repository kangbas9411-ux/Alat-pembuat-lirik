package com.example.ui.viewmodel

import android.graphics.Bitmap
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.ai.GeminiChatService
import com.example.data.model.ChatMessage
import com.example.data.model.ChatRoom
import com.example.data.model.RoomPersona
import com.example.data.repository.ChatRepository
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

sealed interface UiState<out T> {
    data object Loading : UiState<Nothing>
    data class Success<T>(val data: T) : UiState<T>
    data class Error(val message: String) : UiState<Nothing>
}

sealed interface ChatStreamState {
    data object Idle : ChatStreamState
    data object Thinking : ChatStreamState
    data class Streaming(val partialText: String) : ChatStreamState
    data class Error(val message: String) : ChatStreamState
}

@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModel(
    private val chatRepository: ChatRepository,
    private val geminiService: GeminiChatService,
    private val currentUserId: String
) : ViewModel() {

    private val _selectedRoomId = MutableStateFlow<String?>(null)
    val selectedRoomId: StateFlow<String?> = _selectedRoomId.asStateFlow()

    private val _streamState = MutableStateFlow<ChatStreamState>(ChatStreamState.Idle)
    val streamState: StateFlow<ChatStreamState> = _streamState.asStateFlow()

    private val _actionError = MutableStateFlow<String?>(null)
    val actionError: StateFlow<String?> = _actionError.asStateFlow()

    val roomsState: StateFlow<UiState<List<ChatRoom>>> = chatRepository.observeRooms(currentUserId)
        .map<List<ChatRoom>, UiState<List<ChatRoom>>> { UiState.Success(it) }
        .catch { error ->
            val firestoreError = generateSequence(error) { it.cause }
                .filterIsInstance<FirebaseFirestoreException>()
                .firstOrNull()
            if (firestoreError == null && error is CancellationException) throw error
            val rootError = firestoreError ?: error
            Log.w(TAG, "Error observing chat rooms", rootError)
            emit(UiState.Error(rootError.localizedMessage ?: "Gagal memuat daftar kamar chat."))
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
            initialValue = UiState.Loading
        )

    val messagesState: StateFlow<UiState<List<ChatMessage>>> = _selectedRoomId
        .flatMapLatest { roomId ->
            if (roomId.isNullOrBlank()) {
                flowOf(UiState.Success(emptyList()))
            } else {
                chatRepository.observeMessages(currentUserId, roomId)
                    .map<List<ChatMessage>, UiState<List<ChatMessage>>> { UiState.Success(it) }
                    .catch { error ->
                        val firestoreError = generateSequence(error) { it.cause }
                            .filterIsInstance<FirebaseFirestoreException>()
                            .firstOrNull()
                        if (firestoreError == null && error is CancellationException) throw error
                        val rootError = firestoreError ?: error
                        Log.w(TAG, "Error observing messages for room $roomId", rootError)
                        emit(UiState.Error(rootError.localizedMessage ?: "Gagal memuat riwayat pesan."))
                    }
            }
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
            initialValue = UiState.Loading
        )

    fun selectRoom(roomId: String?) {
        if (_selectedRoomId.value != roomId) {
            _selectedRoomId.value = roomId
            _streamState.value = ChatStreamState.Idle
        }
    }

    fun createAndOpenRoom(title: String, persona: RoomPersona) {
        viewModelScope.launch {
            val result = chatRepository.createRoom(title, persona)
            result.onSuccess { newRoomId ->
                _selectedRoomId.value = newRoomId
                _streamState.value = ChatStreamState.Idle
            }.onFailure { err ->
                _actionError.value = err.localizedMessage ?: "Gagal membuat kamar chat."
            }
        }
    }

    fun updateRoomSettings(roomId: String, title: String, persona: RoomPersona) {
        viewModelScope.launch {
            val result = chatRepository.updateRoomSettings(roomId, title, persona)
            result.onFailure { err ->
                _actionError.value = err.localizedMessage ?: "Gagal memperbarui kamar chat."
            }
        }
    }

    fun deleteRoom(roomId: String) {
        viewModelScope.launch {
            if (_selectedRoomId.value == roomId) {
                _selectedRoomId.value = null
                _streamState.value = ChatStreamState.Idle
            }
            val result = chatRepository.deleteRoom(roomId)
            result.onFailure { err ->
                _actionError.value = err.localizedMessage ?: "Gagal menghapus kamar chat."
            }
        }
    }

    fun sendMessage(
        room: ChatRoom,
        existingMessages: List<ChatMessage>,
        rawPrompt: String,
        attachedImage: Bitmap? = null
    ) {
        val cleanPrompt = rawPrompt.trim()
        val effectivePrompt = if (cleanPrompt.isNotEmpty()) {
            cleanPrompt
        } else if (attachedImage != null) {
            "Tolong jelaskan gambar ini."
        } else {
            return
        }

        if (_streamState.value is ChatStreamState.Thinking || _streamState.value is ChatStreamState.Streaming) {
            return
        }

        viewModelScope.launch {
            _streamState.value = ChatStreamState.Thinking

            val autoTitle = if (
                existingMessages.isEmpty() &&
                (room.title == "Kamar Chat Baru" || room.title.startsWith("Kamar "))
            ) {
                effectivePrompt.replace('\n', ' ').take(38).trim()
            } else {
                null
            }

            val userSaveResult = chatRepository.saveMessage(
                roomId = room.id,
                sender = ChatMessage.SENDER_USER,
                text = effectivePrompt,
                hasImage = attachedImage != null,
                modelUsed = null,
                updatedTitle = autoTitle
            )

            if (userSaveResult.isFailure) {
                val err = userSaveResult.exceptionOrNull()
                _streamState.value = ChatStreamState.Error(
                    err?.localizedMessage ?: "Gagal menyimpan pesan ke Firestore."
                )
                return@launch
            }

            try {
                val reply = geminiService.streamReply(
                    persona = room.resolvedPersona,
                    historyMessages = existingMessages,
                    userPrompt = effectivePrompt,
                    attachedImage = attachedImage,
                    onChunk = { accumulated ->
                        if (accumulated.isNotEmpty()) {
                            _streamState.value = ChatStreamState.Streaming(accumulated)
                        }
                    }
                )

                val modelSaveResult = chatRepository.saveMessage(
                    roomId = room.id,
                    sender = ChatMessage.SENDER_MODEL,
                    text = reply.text,
                    hasImage = false,
                    modelUsed = reply.modelUsed
                )

                if (modelSaveResult.isFailure) {
                    val err = modelSaveResult.exceptionOrNull()
                    _streamState.value = ChatStreamState.Error(
                        err?.localizedMessage ?: "Balasan diterima, tetapi gagal disimpan ke cloud."
                    )
                } else {
                    _streamState.value = ChatStreamState.Idle
                }
            } catch (e: TimeoutCancellationException) {
                Log.e(TAG, "Gemini streaming timed out after fallback attempt", e)
                _streamState.value = ChatStreamState.Error(
                    "Waktu tunggu habis saat menghubungi Gemini. Silakan coba lagi."
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Gemini chat inference failed", e)
                _streamState.value = ChatStreamState.Error(
                    e.localizedMessage ?: "Terjadi kesalahan saat menghubungi Gemini AI."
                )
            }
        }
    }

    fun dismissStreamError() {
        if (_streamState.value is ChatStreamState.Error) {
            _streamState.value = ChatStreamState.Idle
        }
    }

    fun dismissActionError() {
        _actionError.value = null
    }

    private companion object {
        const val TAG = "ChatViewModel"
        const val STOP_TIMEOUT_MILLIS = 5000L
    }
}
