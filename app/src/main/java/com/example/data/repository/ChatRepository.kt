package com.example.data.repository

import android.content.Context
import com.example.R
import com.example.data.model.ChatMessage
import com.example.data.model.ChatRoom
import com.example.data.model.RoomPersona
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.snapshots
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.tasks.await

class ChatRepository(
    private val db: FirebaseFirestore,
    private val auth: FirebaseAuth = Firebase.auth
) {
    constructor(context: Context) : this(
        FirebaseFirestore.getInstance(
            context.applicationContext.getString(R.string.firestore_database_id)
        )
    )

    private fun requireUserId(): String {
        return auth.currentUser?.uid
            ?: throw IllegalStateException("Pengguna harus masuk dengan Google terlebih dahulu.")
    }

    fun observeRooms(userId: String): Flow<List<ChatRoom>> = flow {
        require(userId.isNotBlank()) { "User ID must not be blank" }
        val path = "users/$userId/rooms"
        emitAll(
            db.collection("users").document(userId).collection("rooms")
                .orderBy("updatedAt", Query.Direction.DESCENDING)
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        ChatRoom::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    )
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val exceptionToLog = firestoreError ?: (error as? Exception)
                    if (exceptionToLog != null && auth.currentUser?.uid == userId) {
                        handleFirestoreError(exceptionToLog, OperationType.LIST, path)
                    }
                    throw error
                }
        )
    }

    fun observeMessages(userId: String, roomId: String): Flow<List<ChatMessage>> = flow {
        require(userId.isNotBlank() && roomId.isNotBlank()) { "User ID and Room ID must not be blank" }
        val path = "users/$userId/rooms/$roomId/messages"
        emitAll(
            db.collection("users").document(userId)
                .collection("rooms").document(roomId)
                .collection("messages")
                .orderBy("createdAt", Query.Direction.ASCENDING)
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        ChatMessage::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    )
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val exceptionToLog = firestoreError ?: (error as? Exception)
                    if (exceptionToLog != null && auth.currentUser?.uid == userId) {
                        handleFirestoreError(exceptionToLog, OperationType.LIST, path)
                    }
                    throw error
                }
        )
    }

    suspend fun createRoom(title: String, persona: RoomPersona): Result<String> {
        var docPath = "users/${auth.currentUser?.uid ?: "unauthenticated"}/rooms"
        return try {
            val uid = requireUserId()
            val cleanTitle = title.trim().ifBlank { "Kamar Chat Baru" }.take(MAX_TITLE_LENGTH)
            val docRef = db.collection("users").document(uid).collection("rooms").document()
            docPath = docRef.path
            val payload = mapOf(
                "userId" to uid,
                "title" to cleanTitle,
                "persona" to persona.key,
                "lastMessagePreview" to "",
                "messageCount" to 0L,
                "createdAt" to FieldValue.serverTimestamp(),
                "updatedAt" to FieldValue.serverTimestamp()
            )
            docRef.set(payload).await()
            Result.success(docRef.id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, docPath)
            Result.failure(e)
        }
    }

    suspend fun updateRoomSettings(
        roomId: String,
        title: String,
        persona: RoomPersona
    ): Result<Unit> {
        var docPath = "users/${auth.currentUser?.uid ?: "unauthenticated"}/rooms/$roomId"
        return try {
            val uid = requireUserId()
            require(roomId.isNotBlank()) { "Room ID must not be blank" }
            val cleanTitle = title.trim().take(MAX_TITLE_LENGTH)
            require(cleanTitle.isNotEmpty()) { "Judul kamar tidak boleh kosong." }
            val docRef = db.collection("users").document(uid).collection("rooms").document(roomId)
            docPath = docRef.path
            docRef.update(
                mapOf(
                    "title" to cleanTitle,
                    "persona" to persona.key,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            ).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, docPath)
            Result.failure(e)
        }
    }

    suspend fun saveMessage(
        roomId: String,
        sender: String,
        text: String,
        hasImage: Boolean,
        modelUsed: String? = null,
        updatedTitle: String? = null
    ): Result<Unit> {
        var docPath = "users/${auth.currentUser?.uid ?: "unauthenticated"}/rooms/$roomId/messages"
        return try {
            val uid = requireUserId()
            require(roomId.isNotBlank()) { "Room ID must not be blank" }
            require(sender == ChatMessage.SENDER_USER || sender == ChatMessage.SENDER_MODEL) {
                "Invalid sender: $sender"
            }
            val cleanText = text.trim().take(MAX_MESSAGE_LENGTH)
            require(cleanText.isNotEmpty()) { "Pesan tidak boleh kosong." }

            val roomRef = db.collection("users").document(uid).collection("rooms").document(roomId)
            val msgRef = roomRef.collection("messages").document()
            docPath = msgRef.path

            val msgPayload = buildMap<String, Any> {
                put("roomId", roomId)
                put("userId", uid)
                put("sender", sender)
                put("text", cleanText)
                put("hasImage", hasImage)
                if (!modelUsed.isNullOrBlank()) {
                    put("modelUsed", modelUsed.take(MAX_MODEL_NAME_LENGTH))
                }
                put("createdAt", FieldValue.serverTimestamp())
            }
            msgRef.set(msgPayload).await()

            val preview = cleanText
                .replace('\n', ' ')
                .replace(Regex("\\s+"), " ")
                .take(MAX_PREVIEW_LENGTH)

            val roomUpdate = buildMap<String, Any> {
                put("lastMessagePreview", preview)
                put("messageCount", FieldValue.increment(1L))
                put("updatedAt", FieldValue.serverTimestamp())
                val cleanNewTitle = updatedTitle?.trim()?.take(MAX_TITLE_LENGTH)
                if (!cleanNewTitle.isNullOrBlank()) {
                    put("title", cleanNewTitle)
                }
            }
            docPath = roomRef.path
            roomRef.update(roomUpdate).await()

            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, docPath)
            Result.failure(e)
        }
    }

    suspend fun deleteRoom(roomId: String): Result<Unit> {
        var docPath = "users/${auth.currentUser?.uid ?: "unauthenticated"}/rooms/$roomId"
        return try {
            val uid = requireUserId()
            require(roomId.isNotBlank()) { "Room ID must not be blank" }
            val roomRef = db.collection("users").document(uid).collection("rooms").document(roomId)
            docPath = roomRef.path

            val messagesSnap = roomRef.collection("messages").get().await()
            val chunks = messagesSnap.documents.chunked(400)
            for (chunk in chunks) {
                val batch = db.batch()
                for (doc in chunk) {
                    batch.delete(doc.reference)
                }
                batch.commit().await()
            }
            roomRef.delete().await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, docPath)
            Result.failure(e)
        }
    }

    companion object {
        const val MAX_TITLE_LENGTH = 80
        const val MAX_PREVIEW_LENGTH = 160
        const val MAX_MESSAGE_LENGTH = 32000
        const val MAX_MODEL_NAME_LENGTH = 64
    }
}
