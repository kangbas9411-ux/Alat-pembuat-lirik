package com.example

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.credentials.CredentialManager
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.example.ai.GeminiChatService
import com.example.ai.configureAppCheck
import com.example.auth.signOut
import com.example.data.model.ChatRoom
import com.example.data.model.RoomPersona
import com.example.data.repository.ChatRepository
import com.example.ui.components.AccountDialog
import com.example.ui.components.DeleteRoomConfirmDialog
import com.example.ui.components.RoomEditorDialog
import com.example.ui.screens.AuthScreen
import com.example.ui.screens.ChatConversationPane
import com.example.ui.screens.RoomsListPane
import com.example.ui.theme.KangbasChatTheme
import com.example.ui.viewmodel.ChatViewModel
import com.example.ui.viewmodel.UiState
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.auth
import com.google.firebase.firestore.FirebaseFirestore

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        configureAppCheck(this, intent)

        enableEdgeToEdge()
        setContent {
            KangbasChatTheme {
                AppContent()
            }
        }
    }
}

@Composable
fun AppContent() {
    var currentUser by remember { mutableStateOf<FirebaseUser?>(Firebase.auth.currentUser) }

    DisposableEffect(Unit) {
        val listener = FirebaseAuth.AuthStateListener { auth ->
            currentUser = auth.currentUser
        }
        Firebase.auth.addAuthStateListener(listener)
        onDispose {
            Firebase.auth.removeAuthStateListener(listener)
        }
    }

    val user = currentUser
    if (user == null) {
        AuthScreen(
            onAuthSuccess = {
                currentUser = Firebase.auth.currentUser
            }
        )
    } else {
        val uid = user.uid
        key(uid) {
            AuthenticatedChatPortal(
                currentUserId = uid,
                userDisplayName = user.displayName.orEmpty(),
                userEmail = user.email.orEmpty()
            )
        }
    }
}

@Composable
private fun AuthenticatedChatPortal(
    currentUserId: String,
    userDisplayName: String,
    userEmail: String
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val credentialManager = remember(context) { CredentialManager.create(context) }

    val chatViewModel: ChatViewModel = viewModel(
        key = currentUserId,
        factory = viewModelFactory {
            initializer {
                val app = checkNotNull(this[APPLICATION_KEY]) {
                    "APPLICATION_KEY missing from CreationExtras"
                }
                val databaseId = app.getString(R.string.firestore_database_id)
                val db = FirebaseFirestore.getInstance(databaseId)
                ChatViewModel(
                    chatRepository = ChatRepository(db),
                    geminiService = GeminiChatService(),
                    currentUserId = currentUserId
                )
            }
        }
    )

    val roomsState by chatViewModel.roomsState.collectAsStateWithLifecycle()
    val selectedRoomId by chatViewModel.selectedRoomId.collectAsStateWithLifecycle()
    val messagesState by chatViewModel.messagesState.collectAsStateWithLifecycle()
    val streamState by chatViewModel.streamState.collectAsStateWithLifecycle()
    val actionError by chatViewModel.actionError.collectAsStateWithLifecycle()

    val snackbarHostState = remember { SnackbarHostState() }
    LaunchedEffect(actionError) {
        val msg = actionError
        if (!msg.isNullOrBlank()) {
            snackbarHostState.showSnackbar(msg)
            chatViewModel.dismissActionError()
        }
    }

    var showNewRoomDialog by remember { mutableStateOf(false) }
    var roomBeingEdited by remember { mutableStateOf<ChatRoom?>(null) }
    var roomPendingDelete by remember { mutableStateOf<ChatRoom?>(null) }
    var showAccountDialog by remember { mutableStateOf(false) }

    val rooms = (roomsState as? UiState.Success)?.data.orEmpty()
    val selectedRoom = rooms.firstOrNull { it.id == selectedRoomId }
    val currentMessages = (messagesState as? UiState.Success)?.data.orEmpty()

    Scaffold(
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        containerColor = MaterialTheme.colorScheme.background
    ) { _ ->
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
        ) {
            val isExpanded = maxWidth >= 840.dp

            if (isExpanded) {
                Row(modifier = Modifier.fillMaxSize()) {
                    RoomsListPane(
                        roomsState = roomsState,
                        selectedRoomId = selectedRoom?.id,
                        onSelectRoom = { room -> chatViewModel.selectRoom(room.id) },
                        onQuickStartPersona = { persona ->
                            chatViewModel.createAndOpenRoom("Kamar ${persona.label}", persona)
                        },
                        onOpenNewRoomDialog = { showNewRoomDialog = true },
                        onEditRoom = { room -> roomBeingEdited = room },
                        onDeleteRoom = { room -> roomPendingDelete = room },
                        onOpenAccount = { showAccountDialog = true },
                        modifier = Modifier
                            .width(340.dp)
                            .fillMaxHeight()
                    )
                    VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                        if (selectedRoom != null) {
                            ChatConversationPane(
                                room = selectedRoom,
                                messagesState = messagesState,
                                streamState = streamState,
                                showBackButton = false,
                                onBack = { chatViewModel.selectRoom(null) },
                                onEditRoom = { roomBeingEdited = selectedRoom },
                                onDeleteRoom = { roomPendingDelete = selectedRoom },
                                onSendMessage = { prompt, bitmap ->
                                    chatViewModel.sendMessage(
                                        room = selectedRoom,
                                        existingMessages = currentMessages,
                                        rawPrompt = prompt,
                                        attachedImage = bitmap
                                    )
                                },
                                onDismissStreamError = chatViewModel::dismissStreamError
                            )
                        } else {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(32.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Surface(
                                    color = MaterialTheme.colorScheme.surface,
                                    shape = MaterialTheme.shapes.extraLarge,
                                    modifier = Modifier.padding(16.dp)
                                ) {
                                    Text(
                                        text = stringResource(R.string.select_room_prompt),
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        textAlign = TextAlign.Center,
                                        modifier = Modifier.padding(24.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            } else {
                if (selectedRoom != null) {
                    BackHandler {
                        chatViewModel.selectRoom(null)
                    }
                    ChatConversationPane(
                        room = selectedRoom,
                        messagesState = messagesState,
                        streamState = streamState,
                        showBackButton = true,
                        onBack = { chatViewModel.selectRoom(null) },
                        onEditRoom = { roomBeingEdited = selectedRoom },
                        onDeleteRoom = { roomPendingDelete = selectedRoom },
                        onSendMessage = { prompt, bitmap ->
                            chatViewModel.sendMessage(
                                room = selectedRoom,
                                existingMessages = currentMessages,
                                rawPrompt = prompt,
                                attachedImage = bitmap
                            )
                        },
                        onDismissStreamError = chatViewModel::dismissStreamError
                    )
                } else {
                    RoomsListPane(
                        roomsState = roomsState,
                        selectedRoomId = null,
                        onSelectRoom = { room -> chatViewModel.selectRoom(room.id) },
                        onQuickStartPersona = { persona ->
                            chatViewModel.createAndOpenRoom("Kamar ${persona.label}", persona)
                        },
                        onOpenNewRoomDialog = { showNewRoomDialog = true },
                        onEditRoom = { room -> roomBeingEdited = room },
                        onDeleteRoom = { room -> roomPendingDelete = room },
                        onOpenAccount = { showAccountDialog = true }
                    )
                }
            }
        }
    }

    if (showNewRoomDialog) {
        RoomEditorDialog(
            isEdit = false,
            initialTitle = "",
            initialPersona = RoomPersona.UMUM,
            onDismiss = { showNewRoomDialog = false },
            onConfirm = { title, persona ->
                showNewRoomDialog = false
                chatViewModel.createAndOpenRoom(title, persona)
            }
        )
    }

    val editingRoom = roomBeingEdited
    if (editingRoom != null) {
        RoomEditorDialog(
            isEdit = true,
            initialTitle = editingRoom.title,
            initialPersona = editingRoom.resolvedPersona,
            onDismiss = { roomBeingEdited = null },
            onConfirm = { title, persona ->
                roomBeingEdited = null
                chatViewModel.updateRoomSettings(editingRoom.id, title, persona)
            }
        )
    }

    val deletingRoom = roomPendingDelete
    if (deletingRoom != null) {
        DeleteRoomConfirmDialog(
            roomTitle = deletingRoom.title,
            onDismiss = { roomPendingDelete = null },
            onConfirmDelete = {
                roomPendingDelete = null
                chatViewModel.deleteRoom(deletingRoom.id)
            }
        )
    }

    if (showAccountDialog) {
        AccountDialog(
            displayName = userDisplayName,
            email = userEmail,
            onDismiss = { showAccountDialog = false },
            onSignOut = {
                showAccountDialog = false
                signOut(
                    credentialManager = credentialManager,
                    scope = scope
                )
            }
        )
    }
}
