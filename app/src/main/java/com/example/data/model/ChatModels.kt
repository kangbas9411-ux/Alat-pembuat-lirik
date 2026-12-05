package com.example.data.model

import androidx.annotation.Keep
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentId
import com.google.firebase.firestore.IgnoreExtraProperties
import com.google.firebase.firestore.ServerTimestamp

enum class RoomPersona(
    val key: String,
    val label: String,
    val subtitle: String,
    val systemPrompt: String
) {
    UMUM(
        key = "umum",
        label = "Asisten Umum",
        subtitle = "Cerdas & serbaguna untuk segala topik",
        systemPrompt = "Kamu adalah asisten AI bernama Kangbas Gemini di aplikasi Kangbas Chat (kangbas.my.ad). Jawab dengan ramah, jelas, terstruktur, dan akurat. Gunakan bahasa yang sesuai dengan bahasa pengguna (utamakan Bahasa Indonesia jika pengguna berbicara Bahasa Indonesia)."
    ),
    KREATIF(
        key = "kreatif",
        label = "Penulis Kreatif",
        subtitle = "Ide konten, copywriting & storytelling",
        systemPrompt = "Kamu adalah partner penulis kreatif di Kangbas Chat. Bantu pengguna membuat ide konten, copywriting, caption, naskah, dan cerita yang segar, memikat, serta natural."
    ),
    KODE(
        key = "kode",
        label = "Ahli Koding",
        subtitle = "Arsitektur, debugging & kode bersih",
        systemPrompt = "Kamu adalah senior software engineer di Kangbas Chat. Berikan solusi kode yang bersih, aman, modern, dan jelaskan langkah-langkah teknis dengan ringkas serta tepat sasaran."
    ),
    BELAJAR(
        key = "belajar",
        label = "Mentor Belajar",
        subtitle = "Penjelasan runtut, analogi & latihan",
        systemPrompt = "Kamu adalah mentor belajar yang sabar dan sistematis di Kangbas Chat. Jelaskan konsep kompleks secara bertahap dengan analogi sederhana dan contoh praktis."
    );

    companion object {
        fun fromKey(raw: String?): RoomPersona =
            entries.firstOrNull { it.key == raw } ?: UMUM
    }
}

@Keep
@IgnoreExtraProperties
data class ChatRoom(
    @DocumentId val id: String = "",
    val userId: String = "",
    val title: String = "",
    val persona: String = RoomPersona.UMUM.key,
    val lastMessagePreview: String = "",
    val messageCount: Long = 0L,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
) {
    val resolvedPersona: RoomPersona
        get() = RoomPersona.fromKey(persona)
}

@Keep
@IgnoreExtraProperties
data class ChatMessage(
    @DocumentId val id: String = "",
    val roomId: String = "",
    val userId: String = "",
    val sender: String = SENDER_USER,
    val text: String = "",
    val hasImage: Boolean = false,
    val modelUsed: String? = null,
    @ServerTimestamp val createdAt: Timestamp? = null
) {
    val isFromUser: Boolean
        get() = sender == SENDER_USER

    companion object {
        const val SENDER_USER = "user"
        const val SENDER_MODEL = "model"
    }
}
