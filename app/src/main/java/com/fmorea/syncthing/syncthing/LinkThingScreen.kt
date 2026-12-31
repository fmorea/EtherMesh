package com.fmorea.syncthing.syncthing

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import com.fmorea.syncthing.R
import androidx.compose.ui.text.input.TextFieldValue
import android.content.Intent
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.google.accompanist.permissions.*
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import com.fmorea.syncthing.util.FileUtils
import com.fmorea.syncthing.service.Constants
import java.io.File
import java.text.SimpleDateFormat
import java.util.*
import android.media.MediaRecorder
import android.media.MediaPlayer
import android.graphics.BitmapFactory
import android.util.Log
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import android.os.Build
import androidx.core.os.ConfigurationCompat
import androidx.compose.ui.platform.LocalConfiguration
import androidx.lifecycle.compose.collectAsStateWithLifecycle

enum class LinkThingTab {
    CHAT, FILE_DRIVE, NETWORK, NETWORK_GRAPH, APPLICATIONS, CALENDAR
}

enum class LinkThingChatMode {
    HUB, BROADCAST, PRIVATE
}

data class PrivateChatSummary(
    val deviceId: String,
    val displayName: String,
    val lastMsg: LinkThingMessage,
    val profile: UserProfile?
)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalPermissionsApi::class)
@Composable
fun LinkThingScreen(
    viewModel: LinkThingViewModel,
    scannedDeviceId: String = ""
) {
    val messages by viewModel.messages.collectAsStateWithLifecycle()
    val privateConversations by viewModel.privateConversations.collectAsStateWithLifecycle()
    val searchQuery by viewModel.searchQuery.collectAsStateWithLifecycle()
    val syncStatus by viewModel.syncStatus.collectAsStateWithLifecycle()
    val localDevice by viewModel.localDevice.collectAsStateWithLifecycle()
    val friends by viewModel.friends.collectAsStateWithLifecycle()
    val activePeers by viewModel.activePeers.collectAsStateWithLifecycle()
    val infrastructureNodes by viewModel.infrastructureNodes.collectAsStateWithLifecycle()
    val userProfile by viewModel.userProfile.collectAsStateWithLifecycle()
    val friendProfiles by viewModel.friendProfiles.collectAsStateWithLifecycle()
    val isLocalUserBanned by viewModel.isLocalUserBanned.collectAsStateWithLifecycle()
    
    if (isLocalUserBanned) {
        Box(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.errorContainer), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(24.dp)) {
                Icon(Icons.Default.Gavel, null, modifier = Modifier.size(64.dp), tint = MaterialTheme.colorScheme.error)
                Spacer(modifier = Modifier.height(16.dp))
                Text("SEI STATO BANNATO", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.error)
                Spacer(modifier = Modifier.height(8.dp))
                Text("Il tuo ID è stato inserito in una lista di ban da un amministratore. Non puoi più partecipare al network EtherMesh con questa identità.", textAlign = TextAlign.Center)
            }
        }
        return
    }

    val deviceNames = remember(friends, localDevice, userProfile, friendProfiles) {
        val map = friends.associate { it.deviceID to (friendProfiles[it.deviceID]?.getDisplayName() ?: it.getDisplayName()) }.toMutableMap()
        localDevice?.let { map[it.deviceID] = userProfile.getDisplayName() }
        map
    }

    var inputText by remember { mutableStateOf(TextFieldValue("")) }
    var isSearching by remember { mutableStateOf(false) }
    var currentTab by remember { mutableStateOf(LinkThingTab.CHAT) }
    var chatMode by remember { mutableStateOf(LinkThingChatMode.HUB) }
    var vaultTargetFile by remember { mutableStateOf<File?>(null) }
    var vaultTargetCategory by remember { mutableStateOf<String?>(null) }
    var resetVaultTrigger by remember { mutableStateOf(0) }
    var chatTargetMessageId by remember { mutableStateOf<String?>(null) }
    var selectedRecipientId by remember { mutableStateOf<String?>(null) }
    var pendingFileToShare by remember { mutableStateOf<File?>(null) }
    
    val broadcastLastMsg by remember {
        derivedStateOf { messages.filter { !it.isMail }.firstOrNull() }
    }

    val filteredMessages by remember(chatMode, selectedRecipientId, messages) {
        derivedStateOf {
            when (chatMode) {
                LinkThingChatMode.BROADCAST -> messages.filter { !it.isMail }
                LinkThingChatMode.PRIVATE -> {
                    if (selectedRecipientId == null) emptyList()
                    else messages.filter { it.isMail && (it.deviceId == selectedRecipientId || it.recipientId == selectedRecipientId) }
                }
                else -> emptyList()
            }
        }
    }

    val listState = rememberLazyListState()
    val focusManager = LocalFocusManager.current
    val clipboardManager = LocalClipboardManager.current
    val context = LocalContext.current
    var showMenu by remember { mutableStateOf(false) }
    var showConnectedDialog by remember { mutableStateOf(false) }

    val filePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri ->
        uri?.let { viewModel.sendAttachment(it) }
    }

    var isRecording by remember { mutableStateOf(false) }
    var recorder by remember { mutableStateOf<MediaRecorder?>(null) }
    var audioFile by remember { mutableStateOf<File?>(null) }
    val recordPermissionState = rememberPermissionState(android.Manifest.permission.RECORD_AUDIO)

    DisposableEffect(Unit) {
        onDispose {
            recorder?.apply {
                try { stop() } catch(e: Exception) {}
                release()
            }
        }
    }

    var selectedMessage by remember { mutableStateOf<LinkThingMessage?>(null) }
    var replyingTo by remember { mutableStateOf<LinkThingMessage?>(null) }
    var showEditDialog by remember { mutableStateOf(false) }
    var editContent by remember { mutableStateOf("") }
    
    var showAddFriendDialog by remember { mutableStateOf(false) }
    var addFriendInitialId by remember { mutableStateOf(scannedDeviceId) }
    var editingProfileByDeviceId by remember { mutableStateOf<String?>(null) }
    var croppingImageFile by remember { mutableStateOf<File?>(null) }
    
    val pendingDeepLink by viewModel.pendingDeepLink.collectAsStateWithLifecycle()

    LaunchedEffect(pendingDeepLink) {
        val link = pendingDeepLink ?: return@LaunchedEffect
        when (link.path) {
            "chat" -> {
                val id = link.params["id"]
                if (id != null) {
                    chatMode = LinkThingChatMode.PRIVATE
                    selectedRecipientId = id
                    currentTab = LinkThingTab.CHAT
                }
            }
            "network" -> currentTab = LinkThingTab.NETWORK
            "graph" -> currentTab = LinkThingTab.NETWORK_GRAPH
            "drive" -> {
                val path = link.params["path"]
                if (path != null) {
                    val rootDir = viewModel.getRootDir()
                    val targetFile = File(rootDir, path)
                    vaultTargetFile = targetFile
                    vaultTargetCategory = null
                } else {
                    resetVaultTrigger++
                }
                currentTab = LinkThingTab.FILE_DRIVE
            }
            "calendar" -> currentTab = LinkThingTab.CALENDAR
            "profile" -> {
                val id = link.params["id"]
                if (id != null) {
                    editingProfileByDeviceId = id
                }
            }
            "add-friend" -> {
                val id = link.params["id"]
                if (id != null) {
                    addFriendInitialId = id
                    showAddFriendDialog = true
                    currentTab = LinkThingTab.NETWORK
                }
            }
            "join-mesh" -> {
                val id = link.params["id"]
                if (id != null) {
                    viewModel.addFriend(id)
                    currentTab = LinkThingTab.NETWORK
                }
            }
        }
        viewModel.onDeepLinkHandled()
    }

    if (croppingImageFile != null) {
        ImageCropper(
            imageFile = croppingImageFile!!,
            onCropDone = { cropped ->
                if (editingProfileByDeviceId == localDevice?.deviceID) viewModel.updateMyPhoto(cropped)
                else viewModel.updateFriendPhoto(editingProfileByDeviceId!!, cropped)
                croppingImageFile = null
            },
            onDismiss = { croppingImageFile = null }
        )
    }

    var selectedIds by remember { mutableStateOf(setOf<String>()) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var showMessageInfo by remember { mutableStateOf<LinkThingMessage?>(null) }
    val isSelectionMode = selectedIds.isNotEmpty()

    if (editingProfileByDeviceId != null) {
        val profileToEdit = if (editingProfileByDeviceId == localDevice?.deviceID) userProfile 
                            else friendProfiles[editingProfileByDeviceId] ?: UserProfile(editingProfileByDeviceId!!)
        EditProfileDialog(
            profile = profileToEdit,
            isMe = editingProfileByDeviceId == localDevice?.deviceID,
            onDismiss = { editingProfileByDeviceId = null },
            onSave = { 
                if (editingProfileByDeviceId == localDevice?.deviceID) viewModel.updateMyProfile(it)
                else viewModel.updateFriendProfile(editingProfileByDeviceId!!, it)
            },
            onPhotoSelected = { 
                croppingImageFile = it
            }
        )
    }

    BackHandler(enabled = true) {
        if (selectedIds.isNotEmpty()) {
            selectedIds = emptySet()
        } else if (chatMode != LinkThingChatMode.HUB) {
            chatMode = LinkThingChatMode.HUB
            selectedRecipientId = null
        } else if (showMenu) {
            showMenu = false
        } else if (currentTab == LinkThingTab.NETWORK_GRAPH) {
            currentTab = LinkThingTab.NETWORK
        } else if (currentTab != LinkThingTab.CHAT) {
            currentTab = LinkThingTab.CHAT
        } else {
            focusManager.clearFocus()
        }
    }

    val isAtEnd by remember {
        derivedStateOf {
            val lastItem = listState.layoutInfo.visibleItemsInfo.lastOrNull()
            lastItem != null && lastItem.index >= messages.size - 1
        }
    }

    LaunchedEffect(isAtEnd) {
        if (isAtEnd && messages.size >= 20) {
            viewModel.loadMoreMessages()
        }
    }

    LaunchedEffect(messages.size, chatTargetMessageId) {
        if (chatTargetMessageId != null) {
            val index = messages.indexOfFirst { it.uniqueId == chatTargetMessageId }
            if (index != -1) {
                listState.animateScrollToItem(index)
                chatTargetMessageId = null
            } else {
                viewModel.loadMoreMessages()
            }
        } else if (messages.isNotEmpty()) {
            if (listState.firstVisibleItemIndex <= 1) {
                listState.animateScrollToItem(0)
            }
        }
    }

    LaunchedEffect(syncStatus) {
        if (syncStatus == "Attivo") {
            while (true) {
                kotlinx.coroutines.delay(30000) // Increased delay to 30s to reduce background load
                viewModel.refreshFriends()
            }
        }
    }

    LaunchedEffect(scannedDeviceId) {
        if (scannedDeviceId.isNotBlank()) {
            addFriendInitialId = scannedDeviceId
            showAddFriendDialog = true
        }
    }

    // Auto-request public key for private chat if missing (never for infrastructure nodes)
    LaunchedEffect(chatMode, selectedRecipientId, friendProfiles) {
        val targetId = selectedRecipientId
        if (chatMode == LinkThingChatMode.PRIVATE && targetId != null) {
            val profile = friendProfiles[targetId]
            if (profile != null && profile.publicKey == null &&
                viewModel.getPeerRole(targetId) != PeerRole.INFRASTRUCTURE) {
                viewModel.requestPublicKey(targetId)
            }
        }
    }

    if (showAddFriendDialog) {
        AddFriendDialog(
            initialDeviceId = addFriendInitialId,
            onDismiss = { showAddFriendDialog = false },
            onAddFriend = { deviceId ->
                viewModel.addFriend(deviceId)
                showAddFriendDialog = false
            },
            onScanQrCode = {
                viewModel.scanQrCode()
            }
        )
    }

    if (showEditDialog && selectedMessage != null) {
        AlertDialog(
            onDismissRequest = { showEditDialog = false },
            title = { Text("Modifica messaggio") },
            text = {
                Column {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                        horizontalArrangement = Arrangement.Start
                    ) {
                        IconButton(onClick = { editContent = "$editContent**TestoBold**" }) {
                            Icon(Icons.Default.FormatBold, "Bold")
                        }
                        IconButton(onClick = { editContent = "$editContent*TestoItalic*" }) {
                            Icon(Icons.Default.FormatItalic, "Italic")
                        }
                        IconButton(onClick = { editContent = "$editContent`codice`" }) {
                            Icon(Icons.Default.Code, "Codice")
                        }
                    }
                    TextField(
                        value = editContent,
                        onValueChange = { editContent = it },
                        modifier = Modifier.fillMaxWidth(),
                        maxLines = 5
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.editMessage(selectedMessage!!, editContent)
                    showEditDialog = false
                }) { Text("Salva") }
            },
            dismissButton = {
                TextButton(onClick = { showEditDialog = false }) { Text("Annulla") }
            }
        )
    }

    if (showDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text("Elimina messaggi") },
            text = { Text("Vuoi eliminare ${selectedIds.size} messaggi selezionati?") },
            confirmButton = {
                TextButton(
                    onClick = {
                        val toDelete = messages.filter { it.uniqueId in selectedIds }
                        viewModel.deleteMessages(toDelete)
                        selectedIds = emptySet()
                        showDeleteConfirm = false
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                ) { Text("Elimina") }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) { Text("Annulla") }
            }
        )
    }

    if (showMessageInfo != null) {
        AlertDialog(
            onDismissRequest = { showMessageInfo = null },
            title = { Text("Info Messaggio") },
            text = {
                Column {
                    Text("Visualizzato da:", style = MaterialTheme.typography.titleSmall)
                    Spacer(modifier = Modifier.height(8.dp))
                    if (showMessageInfo!!.acknowledgments.isEmpty()) {
                        Text("Nessuno ancora", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.outline)
                    } else {
                        val ackList = showMessageInfo!!.acknowledgments.toList().sortedBy { it.second }
                        val configuration = LocalConfiguration.current
                        val infoDateFormat = remember(configuration) { 
                            val locale = ConfigurationCompat.getLocales(configuration).get(0) ?: Locale.getDefault()
                            SimpleDateFormat("HH:mm, dd/MM", locale) 
                        }
                        ackList.forEach { (readerId, ackTime) ->
                            val readerName = deviceNames[readerId] ?: readerId.take(8)
                            val timeStr = infoDateFormat.format(Date(ackTime))
                            ListItem(
                                headlineContent = { Text(readerName) },
                                supportingContent = { Text("Visualizzato il $timeStr") },
                                leadingContent = { Avatar(deviceId = readerId, profile = friendProfiles[readerId]) }
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showMessageInfo = null }) { Text("Chiudi") }
            }
        )
    }

    if (showConnectedDialog) {
        val connectedPeers = activePeers.filter { (it.numConnections ?: 0) > 0 }
        val connectedInfraCount = infrastructureNodes.count { (it.numConnections ?: 0) > 0 }
        AlertDialog(
            onDismissRequest = { showConnectedDialog = false },
            title = { Text("Utenti Online") },
            text = {
                Column {
                    if (connectedPeers.isEmpty()) {
                        Text("Nessun peer EtherMesh connesso al momento.", color = MaterialTheme.colorScheme.outline)
                    } else {
                        connectedPeers.forEach { friend ->
                            val name = friendProfiles[friend.deviceID]?.getDisplayName() ?: friend.getDisplayName()
                            ListItem(
                                headlineContent = { Text(name) },
                                leadingContent = { Avatar(deviceId = friend.deviceID, profile = friendProfiles[friend.deviceID]) },
                                supportingContent = { Text("Connesso • ${friend.deviceID.take(8)}") }
                            )
                        }
                    }
                    if (connectedInfraCount > 0) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            "+ $connectedInfraCount nodi infrastruttura/relay online",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showConnectedDialog = false }) { Text("Chiudi") }
            }
        )
    }

    Scaffold(
        containerColor = Color.White,
        topBar = {
            if (isSelectionMode) {
                TopAppBar(
                    title = { Text("${selectedIds.size} selezionati") },
                    navigationIcon = {
                        IconButton(onClick = { selectedIds = emptySet() }) {
                            Icon(Icons.Default.Close, contentDescription = "Annulla")
                        }
                    },
                    actions = {
                        if (selectedIds.size == 1) {
                            val selectedMsg = messages.find { it.uniqueId == selectedIds.first() }
                            if (selectedMsg != null) {
                                IconButton(onClick = { showMessageInfo = selectedMsg }) {
                                    Icon(Icons.Default.Info, contentDescription = "Info")
                                }
                                if (!selectedMsg.isAttachment && selectedMsg.isLocal) {
                                    IconButton(onClick = {
                                        selectedMessage = selectedMsg
                                        editContent = selectedMsg.content
                                        showEditDialog = true
                                    }) {
                                        Icon(Icons.Default.Edit, contentDescription = "Modifica")
                                    }
                                }
                            }
                        }
                        IconButton(onClick = { showDeleteConfirm = true }) {
                            Icon(Icons.Default.Delete, contentDescription = "Elimina", tint = MaterialTheme.colorScheme.error)
                        }
                    }
                )
            } else if (isSearching && currentTab == LinkThingTab.CHAT) {
                TopAppBar(
                    title = {
                        TextField(
                            value = searchQuery,
                            onValueChange = { viewModel.setSearchQuery(it) },
                            placeholder = { Text(stringResource(R.string.search_hint)) },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            colors = TextFieldDefaults.colors(
                                focusedContainerColor = Color.Transparent,
                                unfocusedContainerColor = Color.Transparent,
                                focusedIndicatorColor = Color.Transparent,
                                unfocusedIndicatorColor = Color.Transparent
                            ),
                            trailingIcon = {
                                if (searchQuery.isNotEmpty()) {
                                    IconButton(onClick = { viewModel.setSearchQuery("") }) {
                                        Icon(Icons.Default.Clear, "Cancella")
                                    }
                                }
                            }
                        )
                    },
                    navigationIcon = {
                        IconButton(onClick = { 
                            isSearching = false
                            viewModel.setSearchQuery("")
                        }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Indietro")
                        }
                    }
                )
            } else if (currentTab != LinkThingTab.FILE_DRIVE && currentTab != LinkThingTab.CALENDAR) {
                TopAppBar(
                    title = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f, fill = false)) {
                                val alias = when {
                                    chatMode == LinkThingChatMode.HUB -> "EtherMesh"
                                    chatMode == LinkThingChatMode.PRIVATE && selectedRecipientId != null -> deviceNames[selectedRecipientId] ?: selectedRecipientId!!.take(8)
                                    chatMode == LinkThingChatMode.PRIVATE -> "Inizia Chat"
                                    else -> localDevice?.name ?: stringResource(R.string.global_chat)
                                }
                                
                                val titleText = when (currentTab) {
                                    LinkThingTab.CHAT -> alias
                                    LinkThingTab.NETWORK -> "Network"
                                    LinkThingTab.NETWORK_GRAPH -> "Network Graph"
                                    LinkThingTab.APPLICATIONS -> "App"
                                    else -> ""
                                }
                                
                                Text(text = titleText, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    syncStatus,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = when {
                                        syncStatus == "Attivo" -> MaterialTheme.colorScheme.primary
                                        syncStatus.startsWith("Errore") -> MaterialTheme.colorScheme.error
                                        else -> MaterialTheme.colorScheme.secondary
                                    },
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            
                            Spacer(modifier = Modifier.width(8.dp))
                            
                            if (chatMode != LinkThingChatMode.PRIVATE) {
                                LiveConnectionBadge(friends = activePeers, onClick = { showConnectedDialog = true })
                            } else if (selectedRecipientId != null) {
                                val isOnline = friends.find { it.deviceID == selectedRecipientId }?.numConnections ?: 0 > 0
                                Surface(
                                    modifier = Modifier.size(10.dp),
                                    shape = CircleShape,
                                    color = if (isOnline) Color(0xFF4CAF50) else Color.Gray,
                                    border = BorderStroke(1.dp, Color.White)
                                ) {}
                            }
                        }
                    },
                    navigationIcon = {
                        if (chatMode != LinkThingChatMode.HUB) {
                            IconButton(onClick = { 
                                chatMode = LinkThingChatMode.HUB
                                selectedRecipientId = null
                            }) {
                                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Indietro")
                            }
                        }
                    },
                    actions = {
                        if (currentTab == LinkThingTab.CHAT) {
                            IconButton(onClick = { isSearching = true }) {
                                Icon(Icons.Default.Search, contentDescription = "Cerca in Chat")
                            }
                        }
                        if (currentTab == LinkThingTab.NETWORK) {
                            IconButton(onClick = { showAddFriendDialog = true }) {
                                Icon(Icons.Default.PersonAdd, contentDescription = "Aggiungi Amico")
                            }
                            IconButton(onClick = { viewModel.showMyId() }) {
                                Icon(Icons.Default.QrCode, contentDescription = "Il Mio QR")
                            }
                            IconButton(onClick = { editingProfileByDeviceId = localDevice?.deviceID }) {
                                Icon(Icons.Default.AccountCircle, contentDescription = "Modifica Profilo")
                            }
                        }
                        IconButton(onClick = { viewModel.forceSync() }) {
                            Icon(Icons.Default.Sync, contentDescription = "Sincronizza")
                        }
                        IconButton(onClick = { showMenu = true }) {
                            Icon(Icons.Default.MoreVert, contentDescription = "Menu")
                        }
                        DropdownMenu(
                            expanded = showMenu,
                            onDismissRequest = { showMenu = false }
                        ) {
                            DropdownMenuItem(
                                text = { Text("Il mio ID (QR)") },
                                onClick = {
                                    showMenu = false
                                    viewModel.showMyId()
                                },
                                leadingIcon = { Icon(Icons.Default.QrCode, null) }
                            )
                            DropdownMenuItem(
                                text = { Text("Console Avanzata (Web)") },
                                onClick = {
                                    showMenu = false
                                    viewModel.openWebGui()
                                },
                                leadingIcon = { Icon(Icons.Default.Public, null) }
                            )
                        }
                    }
                )
            }
        },
        floatingActionButton = {
            if (currentTab == LinkThingTab.CHAT && chatMode == LinkThingChatMode.HUB) {
                FloatingActionButton(
                    onClick = { 
                        chatMode = LinkThingChatMode.PRIVATE
                        selectedRecipientId = null
                    },
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                ) {
                    Icon(Icons.Default.Chat, contentDescription = "Nuova Chat Privata")
                }
            }
        },
        bottomBar = {
            Surface(tonalElevation = 0.dp) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    if (currentTab == LinkThingTab.CHAT) {
                        if (replyingTo != null) {
                            val replierName = deviceNames[replyingTo!!.deviceId] ?: replyingTo!!.deviceId.take(8)
                            Surface(color = MaterialTheme.colorScheme.surfaceVariant, modifier = Modifier.fillMaxWidth()) {
                                Row(modifier = Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Box(modifier = Modifier.width(4.dp).height(40.dp).background(MaterialTheme.colorScheme.primary))
                                    Column(modifier = Modifier.padding(start = 8.dp).weight(1f)) {
                                        Text(replierName, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                                        Text(replyingTo!!.content, style = MaterialTheme.typography.bodySmall, maxLines = 1, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    IconButton(onClick = { replyingTo = null }) {
                                        Icon(Icons.Default.Close, contentDescription = "Annulla")
                                    }
                                }
                            }
                        }
                        if (selectedRecipientId != null) {
                            val recipientName = deviceNames[selectedRecipientId] ?: selectedRecipientId!!.take(8)
                            Surface(color = MaterialTheme.colorScheme.tertiaryContainer, modifier = Modifier.fillMaxWidth()) {
                                Row(modifier = Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Icon(Icons.Default.Lock, contentDescription = null, tint = MaterialTheme.colorScheme.tertiary, modifier = Modifier.size(16.dp))
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text("Messaggio privato per: ", style = MaterialTheme.typography.labelSmall)
                                    Text(recipientName, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.tertiary)
                                    Spacer(modifier = Modifier.weight(1f))
                                    IconButton(onClick = { selectedRecipientId = null }) {
                                        Icon(Icons.Default.Close, contentDescription = "Annulla")
                                    }
                                }
                            }
                        }
                        val showChatInput = chatMode != LinkThingChatMode.HUB && (chatMode != LinkThingChatMode.PRIVATE || selectedRecipientId != null)
                        if (showChatInput) {
                            Row(
                                modifier = Modifier
                                    .padding(horizontal = 12.dp, vertical = 8.dp)
                                    .fillMaxWidth(),
                                verticalAlignment = Alignment.Bottom
                            ) {
                                if (isRecording) {
                                    Surface(
                                        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.8f),
                                        shape = RoundedCornerShape(28.dp),
                                        modifier = Modifier.weight(1f).height(56.dp)
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            modifier = Modifier.padding(horizontal = 16.dp)
                                        ) {
                                            Icon(Icons.Default.Mic, null, tint = MaterialTheme.colorScheme.error)
                                            Spacer(modifier = Modifier.width(12.dp))
                                            Text(
                                                "Registrazione...", 
                                                modifier = Modifier.weight(1f),
                                                style = MaterialTheme.typography.bodyMedium,
                                                color = MaterialTheme.colorScheme.error
                                            )
                                            IconButton(onClick = {
                                                isRecording = false
                                                recorder?.apply { try { stop() } catch(e: Exception) {}; release() }
                                                recorder = null
                                                audioFile?.delete()
                                            }) {
                                                Icon(Icons.Default.Delete, "Annulla", tint = MaterialTheme.colorScheme.error)
                                            }
                                        }
                                    }
                                    Spacer(modifier = Modifier.width(8.dp))
                                    FloatingActionButton(
                                        onClick = {
                                            isRecording = false
                                            recorder?.apply { try { stop(); release() } catch (e: Exception) {} }
                                            recorder = null
                                            audioFile?.let { viewModel.sendAudio(it) }
                                        },
                                        shape = CircleShape,
                                        containerColor = MaterialTheme.colorScheme.primary,
                                        contentColor = MaterialTheme.colorScheme.onPrimary,
                                        modifier = Modifier.size(56.dp),
                                        elevation = FloatingActionButtonDefaults.elevation(0.dp, 0.dp)
                                    ) {
                                        Icon(Icons.AutoMirrored.Filled.Send, "Invia Audio")
                                    }
                                } else {
                                    Surface(
                                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                                        shape = RoundedCornerShape(28.dp),
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Column {
                                            FormattingToolbar(
                                                textValue = inputText, 
                                                onValueChange = { inputText = it },
                                                modifier = Modifier.fillMaxWidth(),
                                                extraActions = {
                                                    EditorActionButton(
                                                        icon = Icons.Default.Mic,
                                                        description = "Registra Audio",
                                                        onClick = {
                                                            if (recordPermissionState.status.isGranted) {
                                                                try {
                                                                    val file = File(context.cacheDir, "rec_${System.currentTimeMillis()}.m4a")
                                                                    audioFile = file
                                                                    val newRecorder = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) MediaRecorder(context) else @Suppress("DEPRECATION") MediaRecorder()
                                                                    newRecorder.apply {
                                                                        setAudioSource(MediaRecorder.AudioSource.MIC)
                                                                        setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                                                                        setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                                                                        setAudioSamplingRate(44100)
                                                                        setAudioEncodingBitRate(128000)
                                                                        setOutputFile(file.absolutePath)
                                                                        prepare()
                                                                        start()
                                                                    }
                                                                    recorder = newRecorder
                                                                    isRecording = true
                                                                } catch (e: Exception) { isRecording = false; audioFile = null }
                                                            } else { recordPermissionState.launchPermissionRequest() }
                                                        }
                                                    )
                                                }
                                            )
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                modifier = Modifier.padding(bottom = 4.dp, start = 4.dp, end = 4.dp)
                                            ) {
                                                IconButton(onClick = { filePickerLauncher.launch("*/*") }) {
                                                    Icon(Icons.Default.Add, contentDescription = "Allega", tint = MaterialTheme.colorScheme.primary)
                                                }
                                                val renderedText = remember(inputText.text) {
                                                    MarkdownParser.parse(
                                                        inputText.text,
                                                        boldColor = Color(0xFF0078D7),
                                                        italicColor = Color(0xFF0099CC),
                                                        codeColor = Color.LightGray,
                                                        showSymbols = true
                                                    )
                                                }

                                                Box(
                                                    modifier = Modifier
                                                        .weight(1f)
                                                        .padding(horizontal = 4.dp, vertical = 8.dp)
                                                        .heightIn(max = 120.dp)
                                                ) {
                                                    if (inputText.text.isEmpty()) {
                                                        Text(
                                                            "Scrivi un messaggio...", 
                                                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                                                            style = MaterialTheme.typography.bodyLarge
                                                        )
                                                    }
                                                    
                                                    // High-performance container for synchronized layers
                                                    Box(modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                                                        Text(
                                                            text = renderedText,
                                                            style = MaterialTheme.typography.bodyLarge
                                                        )
                                                        
                                                        BasicTextField(
                                                            value = inputText,
                                                            onValueChange = { 
                                                                if (it.text != inputText.text || it.selection != inputText.selection) {
                                                                    inputText = it 
                                                                }
                                                            },
                                                            modifier = Modifier.fillMaxWidth(),
                                                            textStyle = MaterialTheme.typography.bodyLarge.copy(color = Color.Transparent),
                                                            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary)
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    Spacer(modifier = Modifier.width(8.dp))
                                    val isTextBlank = inputText.text.isBlank()
                                    FloatingActionButton(
                                        onClick = {
                                            if (!isTextBlank) {
                                                if (selectedRecipientId != null) {
                                                    viewModel.sendMail(selectedRecipientId!!, inputText.text)
                                                } else {
                                                    viewModel.sendMessage(inputText.text, replyingTo)
                                                }
                                                inputText = TextFieldValue("")
                                                replyingTo = null
                                                focusManager.clearFocus()
                                            }
                                        },
                                        shape = CircleShape,
                                        containerColor = if (isTextBlank) MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.5f) else MaterialTheme.colorScheme.primary,
                                        contentColor = if (isTextBlank) MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.5f) else MaterialTheme.colorScheme.onPrimary,
                                        modifier = Modifier.size(56.dp),
                                        elevation = FloatingActionButtonDefaults.elevation(0.dp, 0.dp)
                                    ) {
                                        Icon(
                                            imageVector = if (selectedRecipientId != null) Icons.Default.Lock else Icons.AutoMirrored.Filled.Send,
                                            contentDescription = "Invia"
                                        )
                                    }
                                }
                            }
                        }
                    }
                    NavigationBar(containerColor = MaterialTheme.colorScheme.surface, tonalElevation = 0.dp) {
                        NavigationBarItem(
                            icon = { Icon(Icons.AutoMirrored.Filled.Chat, contentDescription = null) },
                            label = { Text("Chat") },
                            selected = currentTab == LinkThingTab.CHAT,
                            onClick = { currentTab = LinkThingTab.CHAT }
                        )
                        NavigationBarItem(
                            icon = { Icon(Icons.Default.Folder, contentDescription = null) },
                            label = { Text("Drive") },
                            selected = currentTab == LinkThingTab.FILE_DRIVE,
                            onClick = { 
                                if (currentTab == LinkThingTab.FILE_DRIVE) {
                                    resetVaultTrigger++
                                }
                                vaultTargetFile = null
                                vaultTargetCategory = null
                                currentTab = LinkThingTab.FILE_DRIVE 
                            }
                        )
                        NavigationBarItem(
                            icon = { Icon(Icons.Default.People, contentDescription = null) },
                            label = { Text("Network") },
                            selected = currentTab == LinkThingTab.NETWORK || currentTab == LinkThingTab.NETWORK_GRAPH,
                            onClick = { 
                                currentTab = if (currentTab == LinkThingTab.NETWORK) LinkThingTab.NETWORK_GRAPH else LinkThingTab.NETWORK
                                viewModel.refreshFriends()
                            }
                        )
                        NavigationBarItem(
                            icon = { Icon(Icons.Default.Apps, contentDescription = null) },
                            label = { Text("App") },
                            selected = currentTab == LinkThingTab.APPLICATIONS,
                            onClick = { currentTab = LinkThingTab.APPLICATIONS }
                        )
                    }
                }
            }
        }
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .background(MaterialTheme.colorScheme.background)
                .pointerInput(Unit) { detectTapGestures(onTap = { focusManager.clearFocus() }) }
        ) {
            val targetTab = currentTab
            when (targetTab) {
                LinkThingTab.CHAT -> {
                    when {
                        chatMode == LinkThingChatMode.HUB -> {
                            ChatHub(
                                broadcastLastMsg = broadcastLastMsg,
                                privateConversations = privateConversations,
                                onOpenBroadcast = { chatMode = LinkThingChatMode.BROADCAST },
                                onOpenPrivate = { 
                                    chatMode = LinkThingChatMode.PRIVATE
                                    selectedRecipientId = it 
                                    
                                    // INTEGRATION: If there was a pending file from Drive, send it now
                                    pendingFileToShare?.let { file ->
                                        val uri = androidx.core.content.FileProvider.getUriForFile(
                                            context, "${context.packageName}.provider", file
                                        )
                                        viewModel.sendAttachment(uri, it)
                                        pendingFileToShare = null
                                        android.widget.Toast.makeText(context, "File condiviso nel canale mesh", android.widget.Toast.LENGTH_SHORT).show()
                                    }
                                }
                            )
                        }
                        chatMode == LinkThingChatMode.PRIVATE && selectedRecipientId == null -> {
                            // Private Chat List (Selection): only active EtherMesh peers (never infrastructure nodes)
                            LazyColumn(modifier = Modifier.fillMaxSize()) {
                                item {
                                    SectionHeader(text = "Seleziona un amico")
                                }
                                if (activePeers.isEmpty()) {
                                    item {
                                        Text(
                                            text = "Nessun contatto EtherMesh attivo disponibile.",
                                            modifier = Modifier.padding(16.dp),
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                                items(activePeers, key = { it.deviceID }) { friend ->
                                    val profile = friendProfiles[friend.deviceID]
                                    ListItem(
                                        headlineContent = { Text(profile?.getDisplayName() ?: friend.getDisplayName()) },
                                        supportingContent = { Text(friend.deviceID.take(16) + "...") },
                                        leadingContent = { Avatar(deviceId = friend.deviceID, profile = profile) },
                                        modifier = Modifier.clickable { 
                                            selectedRecipientId = friend.deviceID 
                                            
                                            // INTEGRATION: Send pending file if any
                                            pendingFileToShare?.let { file ->
                                                val uri = androidx.core.content.FileProvider.getUriForFile(
                                                    context, "${context.packageName}.provider", file
                                                )
                                                viewModel.sendAttachment(uri)
                                                pendingFileToShare = null
                                                android.widget.Toast.makeText(context, "File condiviso con ${profile?.getDisplayName() ?: friend.getDisplayName()}", android.widget.Toast.LENGTH_SHORT).show()
                                            }
                                        },
                                        trailingContent = {
                                            if (profile?.publicKey == null) {
                                                Icon(Icons.Default.LockOpen, contentDescription = "Chiave mancante", tint = MaterialTheme.colorScheme.error)
                                            } else {
                                                Icon(Icons.Default.Lock, contentDescription = "Cifrato", tint = MaterialTheme.colorScheme.primary)
                                            }
                                        }
                                    )
                                    HorizontalDivider(
                                        modifier = Modifier.padding(horizontal = 16.dp),
                                        thickness = 0.5.dp,
                                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                                    )
                                }
                            }
                        }
                        else -> {
                        // Main Chat (Broadcast or specific Private)
                        val messagesToDisplay = filteredMessages
                        if (messagesToDisplay.isEmpty()) {
                            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    Icon(Icons.Default.ChatBubbleOutline, null, modifier = Modifier.size(64.dp), tint = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))
                                    Spacer(modifier = Modifier.height(16.dp))
                                    Text(
                                        if (chatMode == LinkThingChatMode.PRIVATE) "Nessun messaggio privato" else "Nessun messaggio", 
                                        style = MaterialTheme.typography.bodyLarge, 
                                        color = MaterialTheme.colorScheme.outline
                                    )
                                    if (chatMode == LinkThingChatMode.PRIVATE && selectedRecipientId != null && friendProfiles[selectedRecipientId]?.publicKey == null) {
                                        Spacer(modifier = Modifier.height(16.dp))
                                        CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                                        Spacer(modifier = Modifier.height(8.dp))
                                        Text(
                                            "Scambio chiavi di cifratura in corso...", 
                                            style = MaterialTheme.typography.bodySmall, 
                                            color = MaterialTheme.colorScheme.primary,
                                            textAlign = TextAlign.Center
                                        )
                                        Text(
                                            "Il messaggio verrà inviato non appena il destinatario sarà online per confermare l'identità.", 
                                            style = MaterialTheme.typography.labelSmall, 
                                            color = MaterialTheme.colorScheme.outline,
                                            textAlign = TextAlign.Center,
                                            modifier = Modifier.padding(horizontal = 32.dp)
                                        )
                                    }
                                }
                            }
                        }
                        LazyColumn(
                            state = listState, 
                            reverseLayout = true, 
                            modifier = Modifier.fillMaxSize(), 
                            contentPadding = PaddingValues(8.dp), 
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            items(
                                items = messagesToDisplay, 
                                key = { it.uniqueId },
                                contentType = { if (it.isAttachment) LinkThingContentTypes.ATTACHMENT else LinkThingContentTypes.MESSAGE }
                            ) { message ->
                                Column(modifier = Modifier.fillMaxWidth()) {
                                    if (message.dateHeader != null) { 
                                        key(message.dateHeader) { 
                                            DateDivider(message.dateHeader!!) 
                                        } 
                                    }
                                    var showMessageMenu by remember { mutableStateOf(false) }
                                    val localIsSelectionMode = selectedIds.isNotEmpty()
                                    val isSelected = selectedIds.contains(message.uniqueId)
                                    Row(
                                        modifier = Modifier.fillMaxWidth().background(if (isSelected) MaterialTheme.colorScheme.primary.copy(alpha = 0.2f) else Color.Transparent).padding(vertical = 2.dp, horizontal = 4.dp),
                                        horizontalArrangement = if (message.isLocal) Arrangement.End else Arrangement.Start,
                                        verticalAlignment = Alignment.Bottom
                                    ) {
                                        if (!message.isLocal) {
                                            Avatar(deviceId = message.deviceId, profile = friendProfiles[message.deviceId], onClick = { if (localIsSelectionMode) { selectedIds = if (isSelected) selectedIds - message.uniqueId else selectedIds + message.uniqueId } else { 
                                                chatMode = LinkThingChatMode.PRIVATE
                                                selectedRecipientId = message.deviceId 
                                            } })
                                            Spacer(modifier = Modifier.width(4.dp))
                                        }
                                        Box(modifier = Modifier.weight(1f, fill = false).pointerInput(localIsSelectionMode, isSelected) {
                                            detectTapGestures(onTap = { if (localIsSelectionMode) { selectedIds = if (isSelected) selectedIds - message.uniqueId else selectedIds + message.uniqueId } else { replyingTo = message } }, onLongPress = { if (!localIsSelectionMode) { showMessageMenu = true } else { selectedIds = if (isSelected) selectedIds - message.uniqueId else selectedIds + message.uniqueId } })
                                        }) {
                                            val senderProfile = if (message.isLocal) userProfile else friendProfiles[message.deviceId]
                                            MessageBubble(
                                                message = message, 
                                                deviceNames = deviceNames, 
                                                profile = senderProfile, 
                                                allMessages = messages,
                                                onOpenCalendar = { currentTab = LinkThingTab.CALENDAR }
                                            )
                                            DropdownMenu(expanded = showMessageMenu, onDismissRequest = { showMessageMenu = false }) {
                                                DropdownMenuItem(
                                                    text = { Text("Seleziona") },
                                                    onClick = { 
                                                        showMessageMenu = false
                                                        selectedIds = selectedIds + message.uniqueId 
                                                    },
                                                    leadingIcon = { Icon(Icons.Default.CheckCircle, null) }
                                                )
                                                DropdownMenuItem(
                                                    text = { Text("Vedi Profilo") },
                                                    onClick = { 
                                                        showMessageMenu = false
                                                        editingProfileByDeviceId = message.deviceId 
                                                    },
                                                    leadingIcon = { Icon(Icons.Default.AccountCircle, null) }
                                                )
                                                if (!message.isLocal && !message.isMail) {
                                                    DropdownMenuItem(
                                                        text = { Text("Risposta Privata") },
                                                        onClick = { 
                                                            showMessageMenu = false
                                                            chatMode = LinkThingChatMode.PRIVATE
                                                            selectedRecipientId = message.deviceId 
                                                        },
                                                        leadingIcon = { Icon(Icons.Default.Lock, null) }
                                                    )
                                                }
                                                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                                                if (message.file != null) {
                                                    DropdownMenuItem(text = { Text("Vedi nel Drive") }, onClick = { showMessageMenu = false; vaultTargetFile = message.file; currentTab = LinkThingTab.FILE_DRIVE }, leadingIcon = { Icon(Icons.Default.Folder, null) })
                                                }
                                                if (message.isAttachment && message.file != null) {
                                                    val ext = message.file.extension.lowercase()
                                                    if (ext == "chess") {
                                                        DropdownMenuItem(text = { Text("Apri scacchi") }, onClick = { showMessageMenu = false; val intent = Intent(context, com.fmorea.syncthing.chess.ChessActivity::class.java).apply { action = Intent.ACTION_VIEW; val uri = androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.provider", message.file); data = uri; addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) }; context.startActivity(intent) }, leadingIcon = { Icon(Icons.Default.Extension, null) })
                                                    } else {
                                                        DropdownMenuItem(text = { Text("Apri file") }, onClick = { showMessageMenu = false; FileUtils.openFile(context, message.file.absolutePath) }, leadingIcon = { Icon(Icons.Default.FileOpen, null) })
                                                    }
                                                }
                                                DropdownMenuItem(text = { Text("Copia Testo") }, onClick = { showMessageMenu = false; clipboardManager.setText(AnnotatedString(message.content)); android.widget.Toast.makeText(context, "Copiato", android.widget.Toast.LENGTH_SHORT).show() }, leadingIcon = { Icon(Icons.Default.ContentCopy, null) })
                                                
                                                // Improved file resolution for links
                                                val fileForLink = message.file ?: run {
                                                    if (message.isAttachment && message.fileName.isNotBlank()) {
                                                        val root = viewModel.getRootDir()
                                                        // Search recursively for the file by name if not in root
                                                        root.walkTopDown().find { it.name == message.fileName }
                                                    } else null
                                                }
                                                
                                                if (fileForLink != null) {
                                                    DropdownMenuItem(
                                                        text = { Text("Crea Link") },
                                                        onClick = {
                                                            showMessageMenu = false
                                                            val rootDir = viewModel.getRootDir()
                                                            val absoluteRoot = rootDir.absolutePath
                                                            val absoluteFile = fileForLink.absolutePath
                                                            val virtualPath = if (absoluteFile.startsWith(absoluteRoot)) {
                                                                absoluteFile.substring(absoluteRoot.length).replace(File.separator, "/")
                                                            } else {
                                                                "/" + fileForLink.name
                                                            }
                                                            val link = "linkthing://drive?path=$virtualPath"
                                                            clipboardManager.setText(AnnotatedString(link))
                                                            android.widget.Toast.makeText(context, "Link copiato negli appunti", android.widget.Toast.LENGTH_SHORT).show()
                                                        },
                                                        leadingIcon = { Icon(Icons.Default.Link, null) }
                                                    )
                                                }
                                          DropdownMenuItem(text = { Text("Condividi Esternamente") }, onClick = { showMessageMenu = false; val sendIntent = Intent().apply { action = Intent.ACTION_SEND; if (message.isAttachment && message.file != null) { val uri = androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.provider", message.file); putExtra(Intent.EXTRA_STREAM, uri); type = context.contentResolver.getType(uri) ?: "*/*"; addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) } else { putExtra(Intent.EXTRA_TEXT, message.content); type = "text/plain" } }; context.startActivity(Intent.createChooser(sendIntent, null)) }, leadingIcon = { Icon(Icons.Default.Share, null) })
                                                if (message.isAttachment && message.file != null) {
                                                    DropdownMenuItem(
                                                        text = { Text("Vedi nel Drive") },
                                                        onClick = {
                                                            showMessageMenu = false
                                                            vaultTargetFile = message.file
                                                            currentTab = LinkThingTab.FILE_DRIVE
                                                        },
                                                        leadingIcon = { Icon(Icons.Default.CloudQueue, null) }
                                                    )
                                                }
                                                if (!message.isAttachment) {
                                                    DropdownMenuItem(text = { Text("Modifica") }, onClick = { showMessageMenu = false; selectedMessage = message; editContent = message.content; showEditDialog = true }, leadingIcon = { Icon(Icons.Default.Edit, null) })
                                                }
                                                DropdownMenuItem(text = { Text("Info") }, onClick = { showMessageInfo = message }, leadingIcon = { Icon(Icons.Default.Info, null) })
                                                DropdownMenuItem(text = { Text("Elimina") }, onClick = { showMessageMenu = false; viewModel.deleteMessage(message) }, leadingIcon = { Icon(Icons.Default.Delete, null) }, colors = MenuDefaults.itemColors(textColor = MaterialTheme.colorScheme.error, leadingIconColor = MaterialTheme.colorScheme.error))
                                            }
                                        }
                                        if (message.isLocal) {
                                            Spacer(modifier = Modifier.width(4.dp))
                                            Avatar(deviceId = message.deviceId, profile = userProfile, onClick = { if (localIsSelectionMode) { selectedIds = if (isSelected) selectedIds - message.uniqueId else selectedIds + message.uniqueId } else { editingProfileByDeviceId = message.deviceId } })
                                        }
                                    }

                                }
                            }
                        }
                    }
                }
            }
            LinkThingTab.FILE_DRIVE -> {
                    FileVaultScreen(
                        viewModel = viewModel, 
                        initialFile = vaultTargetFile, 
                        initialCategory = vaultTargetCategory,
                        resetTrigger = resetVaultTrigger,
                        onShowInChat = { msg -> 
                            chatTargetMessageId = msg.uniqueId
                            currentTab = LinkThingTab.CHAT
                            vaultTargetFile = null
                            vaultTargetCategory = null 
                        },
                        onStartChat = { deviceId ->
                            selectedRecipientId = deviceId
                            currentTab = LinkThingTab.CHAT
                        },
                        onShareInChat = { file ->
                            pendingFileToShare = file
                            currentTab = LinkThingTab.CHAT
                            chatMode = LinkThingChatMode.HUB
                            isSearching = true // Open friend picker to choose recipient
                        }
                    )
                }
                LinkThingTab.NETWORK -> NetworkView(viewModel = viewModel, onEditMyProfile = { editingProfileByDeviceId = localDevice?.deviceID }, onEditFriendProfile = { editingProfileByDeviceId = it }, onShowGraph = { currentTab = LinkThingTab.NETWORK_GRAPH })
                LinkThingTab.NETWORK_GRAPH -> NetworkGraphView(viewModel = viewModel, onNodeClick = { editingProfileByDeviceId = it })
                LinkThingTab.APPLICATIONS -> {
                    val labelRubrica = stringResource(R.string.category_profiles)
                    val labelNetwork = stringResource(R.string.category_network)
                    ApplicationsTabContent(
                        viewModel = viewModel,
                        onPlayChess = {
                            val gameFile = viewModel.shareChessGame()
                            if (gameFile != null) {
                                val intent = Intent(context, com.fmorea.syncthing.chess.ChessActivity::class.java).apply {
                                    action = Intent.ACTION_VIEW
                                    val uri = androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.provider", gameFile)
                                    data = uri
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                context.startActivity(intent)
                            }
                        },
                        onOpenRubrica = {
                            vaultTargetCategory = labelRubrica
                            currentTab = LinkThingTab.FILE_DRIVE
                        },
                        onShowGraph = {
                            vaultTargetCategory = labelNetwork
                            currentTab = LinkThingTab.FILE_DRIVE
                        },
                        onOpenCalendar = {
                            currentTab = LinkThingTab.CALENDAR
                        },
                        onOpenDrive = {
                            currentTab = LinkThingTab.FILE_DRIVE
                            resetVaultTrigger++
                        },
                        onStartNewChat = {
                            currentTab = LinkThingTab.CHAT
                            chatMode = LinkThingChatMode.HUB
                            isSearching = true // Open friend picker
                        }
                    )
                }
                LinkThingTab.CALENDAR -> {
                    CalendarView(
                        viewModel = viewModel, 
                        onBack = { currentTab = LinkThingTab.APPLICATIONS },
                        onShareInChat = { file ->
                            pendingFileToShare = file
                            currentTab = LinkThingTab.CHAT
                            chatMode = LinkThingChatMode.HUB
                            isSearching = true
                        }
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CalendarView(viewModel: LinkThingViewModel, onBack: () -> Unit, onShareInChat: (File) -> Unit) {
    var showAddEventDialog by remember { mutableStateOf(false) }
    var editingEvent by remember { mutableStateOf<CalendarEvent?>(null) }
    var selectedDate by remember { mutableStateOf(Calendar.getInstance()) }
    var displayedDate by remember { mutableStateOf(Calendar.getInstance()) }
    var viewMode by remember { mutableStateOf("MONTH") } // MONTH, WEEK, LIST
    
    val messagesState by viewModel.messages.collectAsState()
    val allEvents = remember(messagesState) { viewModel.getCalendarEvents() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { 
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            val configuration = LocalConfiguration.current
                            val sdf = remember(configuration) { 
                                val locale = ConfigurationCompat.getLocales(configuration).get(0) ?: Locale.getDefault()
                                SimpleDateFormat("MMMM yyyy", locale) 
                            }
                            Text(
                                text = sdf.format(displayedDate.time).replaceFirstChar { it.uppercase() },
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.Bold
                            ) 
                        }
                        val activePeersState by viewModel.activePeers.collectAsState()
                        LiveConnectionBadge(friends = activePeersState)
                        Spacer(modifier = Modifier.width(8.dp))
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, null)
                    }
                },
                actions = {
                    IconButton(onClick = { 
                        viewMode = when(viewMode) {
                            "MONTH" -> "WEEK"
                            "WEEK" -> "LIST"
                            else -> "MONTH"
                        }
                    }) {
                        Icon(
                            when(viewMode) {
                                "MONTH" -> Icons.Default.CalendarViewMonth
                                "WEEK" -> Icons.Default.CalendarViewWeek
                                else -> Icons.Default.ViewList
                            }, 
                            contentDescription = "Cambia vista"
                        )
                    }
                    IconButton(onClick = { 
                        val today = Calendar.getInstance()
                        selectedDate = today
                        displayedDate = today
                    }) {
                        Icon(Icons.Default.Today, "Oggi")
                    }
                }
            )
        },
        floatingActionButton = {
            FloatingActionButton(
                onClick = { 
                    editingEvent = null
                    showAddEventDialog = true 
                },
                containerColor = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                shape = RoundedCornerShape(16.dp)
            ) {
                Icon(Icons.Default.Add, "Nuovo Evento")
            }
        }
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            // Calendar Navigation Header
            Surface(
                color = MaterialTheme.colorScheme.surface,
                tonalElevation = 1.dp
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = {
                        val newDate = displayedDate.clone() as Calendar
                        if (viewMode == "MONTH") newDate.add(Calendar.MONTH, -1)
                        else newDate.add(Calendar.WEEK_OF_YEAR, -1)
                        displayedDate = newDate
                    }) { Icon(Icons.Default.ChevronLeft, "Precedente") }
                    
                    val configuration = LocalConfiguration.current
                    val currentLocale = remember(configuration) {
                        ConfigurationCompat.getLocales(configuration).get(0) ?: Locale.getDefault()
                    }
                    val dayMonthSdf = remember(currentLocale) { SimpleDateFormat("d MMM", currentLocale) }

                    Text(
                        text = if (viewMode == "MONTH") {
                            val monthYearSdf = remember(currentLocale) { SimpleDateFormat("MMMM yyyy", currentLocale) }
                            monthYearSdf.format(displayedDate.time).replaceFirstChar { it.uppercase() }
                        } else {
                            val start = displayedDate.clone() as Calendar
                            start.set(Calendar.DAY_OF_WEEK, start.firstDayOfWeek)
                            val end = start.clone() as Calendar
                            end.add(Calendar.DAY_OF_WEEK, 6)
                            "${dayMonthSdf.format(start.time)} - ${dayMonthSdf.format(end.time)}"
                        },
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.primary
                    )

                    IconButton(onClick = {
                        val newDate = displayedDate.clone() as Calendar
                        if (viewMode == "MONTH") newDate.add(Calendar.MONTH, 1)
                        else newDate.add(Calendar.WEEK_OF_YEAR, 1)
                        displayedDate = newDate
                    }) { Icon(Icons.Default.ChevronRight, "Successivo") }
                }
            }

            when (viewMode) {
                "MONTH" -> MonthGridView(
                    displayedMonth = displayedDate,
                    selectedDate = selectedDate,
                    events = allEvents,
                    onDateClick = { 
                        selectedDate = it
                        displayedDate = it
                        viewMode = "WEEK" 
                    }
                )
                "WEEK" -> WeekView(displayedDate, allEvents, viewModel, onEditEvent = { editingEvent = it; showAddEventDialog = true }, onShareEvent = onShareInChat)
                "LIST" -> EventListView(allEvents, viewModel, onEditEvent = { editingEvent = it; showAddEventDialog = true }, onShareEvent = onShareInChat)
            }
        }
    }

    if (showAddEventDialog) {
        AddEventDialog(
            initialDate = selectedDate.timeInMillis,
            onDismiss = { showAddEventDialog = false },
            onConfirm = { event ->
                viewModel.addCalendarEvent(event)
                showAddEventDialog = false
            },
            viewModel = viewModel,
            eventToEdit = editingEvent
        )
    }
}

@Composable
fun MonthGridView(
    displayedMonth: Calendar,
    selectedDate: Calendar,
    events: List<CalendarEvent>,
    onDateClick: (Calendar) -> Unit
) {
    val daysInMonth = displayedMonth.getActualMaximum(Calendar.DAY_OF_MONTH)
    val firstDayOfMonth = (displayedMonth.clone() as Calendar).apply { set(Calendar.DAY_OF_MONTH, 1) }
    val startOffset = (firstDayOfMonth.get(Calendar.DAY_OF_WEEK) - firstDayOfMonth.firstDayOfWeek + 7) % 7
    
    val totalCells = ((daysInMonth + startOffset + 6) / 7) * 7
    
    Column(modifier = Modifier.fillMaxSize().padding(8.dp)) {
        // Day Names
        Row(modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
            val dayNames = listOf("L", "M", "M", "G", "V", "S", "D")
            dayNames.forEach { day ->
                Text(
                    text = day,
                    modifier = Modifier.weight(1f),
                    textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.outline
                )
            }
        }

        // Grid
        var cellIndex = 0
        while (cellIndex < totalCells) {
            Row(modifier = Modifier.weight(1f)) {
                for (i in 0 until 7) {
                    val dayNum = cellIndex - startOffset + 1
                    val isDayInMonth = dayNum in 1..daysInMonth
                    
                    val cellDate = if (isDayInMonth) {
                        (displayedMonth.clone() as Calendar).apply { set(Calendar.DAY_OF_MONTH, dayNum) }
                    } else null

                    val isSelected = cellDate != null && 
                        cellDate.get(Calendar.YEAR) == selectedDate.get(Calendar.YEAR) &&
                        cellDate.get(Calendar.DAY_OF_YEAR) == selectedDate.get(Calendar.DAY_OF_YEAR)

                    val isToday = cellDate != null && Calendar.getInstance().let {
                        it.get(Calendar.YEAR) == cellDate.get(Calendar.YEAR) &&
                        it.get(Calendar.DAY_OF_YEAR) == cellDate.get(Calendar.DAY_OF_YEAR)
                    }

                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .padding(1.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(
                                when {
                                    isSelected -> MaterialTheme.colorScheme.primaryContainer
                                    isDayInMonth -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.2f)
                                    else -> Color.Transparent
                                }
                            )
                            .clickable(enabled = isDayInMonth) { onDateClick(cellDate!!) },
                        contentAlignment = Alignment.TopCenter
                    ) {
                        if (isDayInMonth) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                modifier = Modifier.padding(top = 4.dp)
                            ) {
                                Text(
                                    text = dayNum.toString(),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = when {
                                        isSelected -> MaterialTheme.colorScheme.onPrimaryContainer
                                        isToday -> MaterialTheme.colorScheme.primary
                                        else -> MaterialTheme.colorScheme.onSurface
                                    },
                                    fontWeight = if (isToday || isSelected) FontWeight.Bold else FontWeight.Normal
                                )
                                
                                // Event dots
                                val dayEvents = events.filter {
                                    val eventCal = Calendar.getInstance().apply { timeInMillis = it.date }
                                    eventCal.get(Calendar.YEAR) == displayedMonth.get(Calendar.YEAR) &&
                                    eventCal.get(Calendar.MONTH) == displayedMonth.get(Calendar.MONTH) &&
                                    eventCal.get(Calendar.DAY_OF_MONTH) == dayNum
                                }
                                
                                Row(
                                    modifier = Modifier.padding(top = 2.dp),
                                    horizontalArrangement = Arrangement.Center
                                ) {
                                    dayEvents.take(3).forEach { event ->
                                        Box(
                                            modifier = Modifier
                                                .size(6.dp)
                                                .padding(1.dp)
                                                .background(MaterialTheme.colorScheme.primary, CircleShape)
                                        )
                                    }
                                }
                            }
                        }
                    }
                    cellIndex++
                }
            }
        }
    }
}

@Composable
fun WeekView(currentWeek: Calendar, events: List<CalendarEvent>, viewModel: LinkThingViewModel, onEditEvent: (CalendarEvent) -> Unit, onShareEvent: (File) -> Unit) {
    val weekStart = currentWeek.clone() as Calendar
    weekStart.set(Calendar.DAY_OF_WEEK, weekStart.firstDayOfWeek)
    
    val friendProfiles by viewModel.friendProfiles.collectAsState()
    
    Column(modifier = Modifier.fillMaxSize().padding(8.dp).verticalScroll(rememberScrollState())) {
        val configuration = LocalConfiguration.current
        val currentLocale = ConfigurationCompat.getLocales(configuration).get(0) ?: Locale.getDefault()
        val sdf = remember(currentLocale) { SimpleDateFormat("EEE d", currentLocale) }
        
        for (i in 0 until 7) {
            val day = (weekStart.clone() as Calendar).apply { add(Calendar.DAY_OF_WEEK, i) }
            val dayEvents = events.filter {
                val eventCal = Calendar.getInstance().apply { timeInMillis = it.date }
                eventCal.get(Calendar.YEAR) == day.get(Calendar.YEAR) &&
                eventCal.get(Calendar.DAY_OF_YEAR) == day.get(Calendar.DAY_OF_YEAR)
            }
            
            Row(modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp)) {
                Column(
                    modifier = Modifier.width(64.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    val isToday = day.get(Calendar.DAY_OF_YEAR) == Calendar.getInstance().get(Calendar.DAY_OF_YEAR)
                    Text(
                        text = sdf.format(day.time).uppercase(),
                        style = MaterialTheme.typography.labelSmall,
                        color = if (isToday) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                        fontWeight = if (isToday) FontWeight.ExtraBold else FontWeight.Medium
                    )
                }
                
                Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                    if (dayEvents.isEmpty()) {
                        Text(
                            text = "Nessun impegno",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f),
                            modifier = Modifier.padding(top = 2.dp)
                        )
                    } else {
                        dayEvents.forEach { event ->
                            CalendarEventItem(event, viewModel, friendProfiles[event.creatorId], onEdit = { onEditEvent(event) }, onShare = onShareEvent)
                        }
                    }
                }
            }
            HorizontalDivider(
                modifier = Modifier.padding(start = 64.dp),
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
            )
        }
    }
}

@Composable
fun EventListView(allEvents: List<CalendarEvent>, viewModel: LinkThingViewModel, onEditEvent: (CalendarEvent) -> Unit, onShareEvent: (File) -> Unit) {
    val friendProfiles by viewModel.friendProfiles.collectAsState()
    
    if (allEvents.isEmpty()) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(Icons.Default.EventBusy, null, modifier = Modifier.size(64.dp), tint = MaterialTheme.colorScheme.outline)
                Spacer(modifier = Modifier.height(16.dp))
                Text("Ancora niente in programma", style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.outline)
            }
        }
    } else {
        val configuration = LocalConfiguration.current
        val currentLocale = ConfigurationCompat.getLocales(configuration).get(0) ?: Locale.getDefault()
        val sdf = remember(currentLocale) { SimpleDateFormat("EEEE d MMMM", currentLocale) }
        val eventsByDate = allEvents.groupBy { 
            val cal = Calendar.getInstance().apply { timeInMillis = it.date }
            sdf.format(cal.time)
        }
        
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            eventsByDate.forEach { (dateStr, dayEvents) ->
                item {
                    Text(
                        text = dateStr.replaceFirstChar { it.uppercase() },
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.Bold
                    )
                }
                items(dayEvents) { event ->
                    CalendarEventItem(event, viewModel, friendProfiles[event.creatorId], onEdit = { onEditEvent(event) }, onShare = onShareEvent)
                }
            }
        }
    }
}

@Composable
fun CalendarEventItem(
    event: CalendarEvent, 
    viewModel: LinkThingViewModel, 
    profile: UserProfile?, 
    onEdit: () -> Unit,
    onShare: (File) -> Unit
) {
    val friendProfiles by viewModel.friendProfiles.collectAsState()
    val modifierProfile = friendProfiles[event.lastModifierId] ?: if (event.lastModifierId == viewModel.getLocalDeviceId()) viewModel.userProfile.collectAsState().value else null
    val eventFile = remember(event) { File(viewModel.getRootDir(), "${event.createdAt}_${event.creatorId}_${event.id.take(8)}.cal") }
    
    Card(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Avatar(deviceId = event.creatorId, profile = profile, size = 32)
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(event.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.AccessTime, null, modifier = Modifier.size(14.dp), tint = MaterialTheme.colorScheme.primary)
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("${event.startTime ?: "00:00"} - ${event.endTime ?: "23:59"}", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Medium)
                    }
                }
                
                Row {
                    IconButton(onClick = { onShare(eventFile) }) {
                        Icon(Icons.Default.Share, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                    }
                    IconButton(onClick = onEdit) {
                        Icon(Icons.Default.Edit, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                    }
                    IconButton(onClick = { 
                        if (eventFile.exists()) eventFile.delete()
                        viewModel.forceSync()
                    }) {
                        Icon(Icons.Default.Delete, null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(20.dp))
                    }
                }
            }
            
            if (event.description.isNotBlank()) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(event.description, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            
            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.History, null, modifier = Modifier.size(12.dp), tint = MaterialTheme.colorScheme.outline)
                Spacer(modifier = Modifier.width(4.dp))
                val configuration = LocalConfiguration.current
                val locale = remember(configuration) {
                    ConfigurationCompat.getLocales(configuration).get(0) ?: Locale.getDefault()
                }
                val sdf = remember(locale) { SimpleDateFormat("dd/MM HH:mm", locale) }
                val creatorName = profile?.getDisplayName() ?: event.creatorId.take(8)
                val modifierName = modifierProfile?.getDisplayName() ?: event.lastModifierId.take(8)
                
                Text(
                    text = "Creato da $creatorName • Modificato da $modifierName (${sdf.format(Date(event.updatedAt))})",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.outline,
                    fontSize = 9.sp
                )
            }
        }
    }
}


@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddEventDialog(
    initialDate: Long,
    onDismiss: () -> Unit,
    onConfirm: (CalendarEvent) -> Unit,
    viewModel: LinkThingViewModel,
    eventToEdit: CalendarEvent? = null
) {
    var title by remember { mutableStateOf(eventToEdit?.title ?: "") }
    var desc by remember { mutableStateOf(eventToEdit?.description ?: "") }
    
    val datePickerState = rememberDatePickerState(initialSelectedDateMillis = eventToEdit?.date ?: initialDate)
    var showDatePicker by remember { mutableStateOf(false) }
    
    val startTimeState = rememberTimePickerState(
        initialHour = eventToEdit?.startTime?.split(":")?.getOrNull(0)?.toIntOrNull() ?: 9,
        initialMinute = eventToEdit?.startTime?.split(":")?.getOrNull(1)?.toIntOrNull() ?: 0,
        is24Hour = true
    )
    val endTimeState = rememberTimePickerState(
        initialHour = eventToEdit?.endTime?.split(":")?.getOrNull(0)?.toIntOrNull() ?: 10,
        initialMinute = eventToEdit?.endTime?.split(":")?.getOrNull(1)?.toIntOrNull() ?: 0,
        is24Hour = true
    )

    var showStartTimePicker by remember { mutableStateOf(false) }
    var showEndTimePicker by remember { mutableStateOf(false) }

    val configuration = LocalConfiguration.current
    val dateFormatter = remember(configuration) { 
        val locale = ConfigurationCompat.getLocales(configuration).get(0) ?: Locale.getDefault()
        SimpleDateFormat("dd MMMM yyyy", locale) 
    }

    if (showDatePicker) {
        DatePickerDialog(
            onDismissRequest = { showDatePicker = false },
            confirmButton = { TextButton(onClick = { showDatePicker = false }) { Text("OK") } },
            dismissButton = { TextButton(onClick = { showDatePicker = false }) { Text("Annulla") } }
        ) { DatePicker(state = datePickerState) }
    }

    if (showStartTimePicker) {
        Dialog(onDismissRequest = { showStartTimePicker = false }) {
            Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surface) {
                Column(modifier = Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("Seleziona ora inizio", style = MaterialTheme.typography.titleMedium)
                    Spacer(modifier = Modifier.height(16.dp))
                    TimePicker(state = startTimeState)
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = { showStartTimePicker = false }) { Text("OK") }
                    }
                }
            }
        }
    }

    if (showEndTimePicker) {
        Dialog(onDismissRequest = { showEndTimePicker = false }) {
            Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surface) {
                Column(modifier = Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("Seleziona ora fine", style = MaterialTheme.typography.titleMedium)
                    Spacer(modifier = Modifier.height(16.dp))
                    TimePicker(state = endTimeState)
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = { showEndTimePicker = false }) { Text("OK") }
                    }
                }
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (eventToEdit == null) "Nuovo Evento Condiviso" else "Modifica Evento") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                TextField(
                    value = title, 
                    onValueChange = { title = it }, 
                    label = { Text("Titolo") }, 
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true
                )
                
                TextField(
                    value = desc, 
                    onValueChange = { desc = it }, 
                    label = { Text("Descrizione (opzionale)") }, 
                    modifier = Modifier.fillMaxWidth(),
                    maxLines = 3
                )
                
                OutlinedCard(
                    onClick = { showDatePicker = true },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Default.CalendarToday, null, modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(
                            text = dateFormatter.format(Date(datePickerState.selectedDateMillis ?: initialDate)),
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                }
                
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedCard(
                        onClick = { showStartTimePicker = true },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            val configuration = LocalConfiguration.current
                            val locale = remember(configuration) {
                                ConfigurationCompat.getLocales(configuration).get(0) ?: Locale.getDefault()
                            }
                            Text("Inizio", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                            Text(String.format(locale, "%02d:%02d", startTimeState.hour, startTimeState.minute))
                        }
                    }
                    OutlinedCard(
                        onClick = { showEndTimePicker = true },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            val configuration = LocalConfiguration.current
                            val locale = remember(configuration) {
                                ConfigurationCompat.getLocales(configuration).get(0) ?: Locale.getDefault()
                            }
                            Text("Fine", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                            Text(String.format(locale, "%02d:%02d", endTimeState.hour, endTimeState.minute))
                        }
                    }
                }
                
                Text(
                    "Questo evento è sincronizzato P2P tra tutti i partecipanti alla rete EtherMesh.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.outline
                )
                
                if (eventToEdit != null) {
                    Text(
                        "Versione originale di: ${eventToEdit.creatorId.take(8)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.outline,
                        fontStyle = FontStyle.Italic
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                onConfirm(CalendarEvent(
                    id = eventToEdit?.id ?: UUID.randomUUID().toString(),
                    title = title,
                    description = desc,
                    date = datePickerState.selectedDateMillis ?: initialDate,
                    startTime = String.format(Locale.ROOT, "%02d:%02d", startTimeState.hour, startTimeState.minute),
                    endTime = String.format(Locale.ROOT, "%02d:%02d", endTimeState.hour, endTimeState.minute),
                    creatorId = eventToEdit?.creatorId ?: viewModel.getLocalDeviceId(),
                    lastModifierId = viewModel.getLocalDeviceId(),
                    createdAt = eventToEdit?.createdAt ?: System.currentTimeMillis(),
                    updatedAt = System.currentTimeMillis()
                ))
                },
                enabled = title.isNotBlank()
            ) { Text(if (eventToEdit == null) "Crea" else "Aggiorna") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Annulla") }
        }
    )
}




@Composable
fun ApplicationsTabContent(
    viewModel: LinkThingViewModel,
    onPlayChess: () -> Unit,
    onOpenRubrica: () -> Unit,
    onShowGraph: () -> Unit,
    onOpenCalendar: () -> Unit,
    onOpenDrive: () -> Unit,
    onStartNewChat: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        val rowModifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)
        
        Row(modifier = rowModifier, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            AppCard(
                title = "Rubrica",
                description = "Contatti e identità",
                icon = Icons.Default.ContactPage,
                color = MaterialTheme.colorScheme.primaryContainer,
                modifier = Modifier.weight(1f),
                onClick = onOpenRubrica
            )
            AppCard(
                title = "Calendario",
                description = "Eventi condivisi",
                icon = Icons.Default.CalendarToday,
                color = MaterialTheme.colorScheme.secondaryContainer,
                modifier = Modifier.weight(1f),
                onClick = onOpenCalendar
            )
        }

        Row(modifier = rowModifier, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            AppCard(
                title = "Drive",
                description = "I tuoi file sicuri",
                icon = Icons.Default.CloudQueue,
                color = Color(0xFFE3F2FD),
                modifier = Modifier.weight(1f),
                onClick = onOpenDrive
            )
            AppCard(
                title = "Scacchi",
                description = "Sfida un amico",
                icon = Icons.Default.Casino,
                color = MaterialTheme.colorScheme.tertiaryContainer,
                modifier = Modifier.weight(1f),
                onClick = onPlayChess
            )
        }

        Row(modifier = rowModifier, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            AppCard(
                title = "Nuova Chat",
                description = "Inizia a scrivere",
                icon = Icons.Default.AddComment,
                color = Color(0xFFF1F8E9),
                modifier = Modifier.weight(1f),
                onClick = onStartNewChat
            )
            AppCard(
                title = "Network",
                description = "Topologia Mesh",
                icon = Icons.Default.Hub,
                color = Color(0xFFF5F5F5),
                modifier = Modifier.weight(1f),
                onClick = onShowGraph
            )
        }
    }
}

@Composable
fun AppCard(
    title: String, 
    description: String, 
    icon: androidx.compose.ui.graphics.vector.ImageVector, 
    color: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Surface(
        modifier = modifier.height(140.dp),
        onClick = onClick,
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
        tonalElevation = 1.dp
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Surface(
                shape = CircleShape, 
                color = color.copy(alpha = 0.3f), 
                modifier = Modifier.size(40.dp)
            ) {
                Box(contentAlignment = Alignment.Center) { 
                    Icon(
                        imageVector = icon, 
                        contentDescription = null, 
                        tint = MaterialTheme.colorScheme.onSurface, 
                        modifier = Modifier.size(20.dp)
                    ) 
                }
            }
            Column {
                Text(
                    text = title, 
                    style = MaterialTheme.typography.titleMedium, 
                    fontWeight = FontWeight.ExtraBold
                )
                Text(
                    text = description, 
                    style = MaterialTheme.typography.labelSmall, 
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
fun LiveConnectionBadge(friends: List<com.fmorea.syncthing.model.Device>, onClick: () -> Unit = {}) {
    val connectedCount = remember(friends) { friends.count { it.numConnections > 0 } }
    Surface(color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f), shape = RoundedCornerShape(12.dp), modifier = Modifier.height(20.dp).clickable(onClick = onClick)) {
        Row(modifier = Modifier.padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
            Icon(Icons.Default.Person, null, modifier = Modifier.size(12.dp), tint = if (connectedCount > 0) Color(0xFF4CAF50) else MaterialTheme.colorScheme.outline)
            Spacer(modifier = Modifier.width(2.dp))
            Text(text = connectedCount.toString(), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = if (connectedCount > 0) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.outline)
        }
    }
}

@Composable
fun DateDivider(date: String) {
    Box(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp), contentAlignment = Alignment.Center) {
        Surface(color = MaterialTheme.colorScheme.surface.copy(alpha = 0.8f), shape = RoundedCornerShape(12.dp), tonalElevation = 1.dp) {
            Text(text = date, modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
fun MessageBubble(
    message: LinkThingMessage, 
    deviceNames: Map<String, String>, 
    profile: UserProfile? = null, 
    allMessages: List<LinkThingMessage> = emptyList(),
    onOpenCalendar: () -> Unit = {}
) {
    val configuration = LocalConfiguration.current
    val date = remember(message.timestamp, configuration) { 
        val locale = ConfigurationCompat.getLocales(configuration).get(0) ?: Locale.getDefault()
        SimpleDateFormat("HH:mm", locale).format(Date(message.timestamp)) 
    }
    
    val bubbleColor = if (message.isLocal) {
        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.95f)
    } else {
        MaterialTheme.colorScheme.surfaceColorAtElevation(2.dp)
    }
    
    val shape = if (message.isLocal) {
        RoundedCornerShape(20.dp, 20.dp, 4.dp, 20.dp)
    } else {
        RoundedCornerShape(20.dp, 20.dp, 20.dp, 4.dp)
    }

    Surface(
        modifier = Modifier
            .widthIn(max = 300.dp)
            .padding(vertical = 1.dp),
        color = bubbleColor,
        shape = shape,
        shadowElevation = if (message.isLocal) 1.dp else 0.5.dp,
        tonalElevation = if (message.isLocal) 0.dp else 2.dp
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            if (!message.isLocal) {
                val displayName = profile?.getDisplayName() ?: deviceNames[message.deviceId] ?: message.deviceId.take(8)
                Text(
                    text = displayName,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.ExtraBold,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(bottom = 4.dp)
                )
            }
            
            if (message.replyToTimestamp != null) {
                val repliedMsg = allMessages.find { it.timestamp == message.replyToTimestamp && it.deviceId == message.replyToDeviceId }
                Surface(
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.padding(bottom = 6.dp).fillMaxWidth()
                ) {
                    Row(modifier = Modifier.height(IntrinsicSize.Min)) {
                        Box(
                            modifier = Modifier
                                .width(3.dp)
                                .fillMaxHeight()
                                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.6f))
                        )
                        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) {
                            val replierName = deviceNames[message.replyToDeviceId] ?: message.replyToDeviceId?.take(8) ?: "Sconosciuto"
                            Text(
                                text = replierName,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = repliedMsg?.content ?: "Messaggio originale non trovato",
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
            
            if (message.isMail) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .padding(bottom = 4.dp)
                        .background(MaterialTheme.colorScheme.tertiary.copy(alpha = 0.1f), RoundedCornerShape(4.dp))
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Lock,
                        contentDescription = null,
                        modifier = Modifier.size(12.dp),
                        tint = MaterialTheme.colorScheme.tertiary
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    
                    val senderName = profile?.getDisplayName() ?: deviceNames[message.deviceId] ?: message.deviceId.take(8)
                    val labelText = if (message.isLocal) {
                        "Privato per ${deviceNames[message.recipientId] ?: message.recipientId?.take(8)}"
                    } else {
                        "Inviato da $senderName"
                    }
                    
                    Text(
                        text = labelText,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.tertiary,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
            
            if (!message.isAttachment) {
                MarkdownText(
                    text = message.content,
                    style = MaterialTheme.typography.bodyLarge.copy(lineHeight = 22.sp),
                    modifier = Modifier.padding(bottom = 2.dp)
                )
            } else if (message.file != null) {
                val extension = remember(message.file.name) { message.file.extension.lowercase() }
                val isImage = remember(extension) { extension in listOf("jpg", "jpeg", "png", "webp", "gif") }
                val isAudio = remember(extension) { extension in listOf("m4a", "mp3", "wav", "ogg") }
                val isChess = remember(extension) { extension == "chess" }
                val isCal = remember(extension) { extension == "cal" }
                
                if (isImage) {
                    AsyncImage(
                        file = message.file,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 200.dp)
                            .clip(RoundedCornerShape(12.dp))
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                }
                
                if (isAudio) {
                    AudioPlayer(message.file)
                } else if (isChess) {
                    val senderName = profile?.getDisplayName() ?: deviceNames[message.deviceId] ?: message.deviceId.take(8)
                    ChessChallengeView(message.file, senderName)
                } else if (isCal) { 
                    val senderName = profile?.getDisplayName() ?: deviceNames[message.deviceId] ?: message.deviceId.take(8)
                    CalendarCardView(message.file, senderName, onOpenCalendar = onOpenCalendar)
                } else if (!isImage) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.05f), RoundedCornerShape(8.dp))
                            .padding(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.InsertDriveFile,
                            contentDescription = null,
                            modifier = Modifier.size(24.dp),
                            tint = if (message.isLocal) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.primary
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = message.displayName,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            } else {
                Text(
                    text = message.content,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
            
            Row(
                modifier = Modifier.align(Alignment.End).padding(top = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = date,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                )
                
                if (message.isLocal) {
                    Spacer(modifier = Modifier.width(4.dp))
                    val ackCount = message.acknowledgments.size
                    if (ackCount > 0) {
                        Icon(
                            imageVector = Icons.Default.DoneAll,
                            contentDescription = "Letto da $ackCount",
                            modifier = Modifier.size(14.dp),
                            tint = MaterialTheme.colorScheme.primary
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Default.Done,
                            contentDescription = "Inviato",
                            modifier = Modifier.size(14.dp),
                            tint = MaterialTheme.colorScheme.outline
                        )
                    }
                }
            }
            
            if (Constants.isBootstrapId(message.deviceId)) {
                Text(
                    text = "EtherMesh Bootstrapper", 
                    style = MaterialTheme.typography.labelSmall, 
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.ExtraBold,
                    modifier = Modifier.padding(top = 4.dp),
                    fontSize = 8.sp
                )
            }
        }
    }
}

@Composable
fun AudioPlayer(file: File) {
    var isPlaying by remember { mutableStateOf(false) }
    var mediaPlayer by remember { mutableStateOf<MediaPlayer?>(null) }
    DisposableEffect(file.absolutePath) { onDispose { mediaPlayer?.release() } }
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = { if (isPlaying) { mediaPlayer?.pause(); isPlaying = false } else { try { if (mediaPlayer == null) { mediaPlayer = MediaPlayer().apply { setDataSource(file.absolutePath); prepare(); setOnCompletionListener { isPlaying = false } } } ; mediaPlayer?.start(); isPlaying = true } catch (e: Exception) { Log.e("AudioPlayer", "Failed to play audio", e) } } }) { Icon(if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow, if (isPlaying) "Pausa" else "Riproduci") }
        Text("Messaggio vocale", style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
fun ChessChallengeView(file: File, senderName: String) {
    val context = LocalContext.current
    Surface(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp), color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.3f), shape = RoundedCornerShape(12.dp)) {
        Column(modifier = Modifier.padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(Icons.Default.Extension, null, modifier = Modifier.size(40.dp), tint = MaterialTheme.colorScheme.primary)
            Spacer(modifier = Modifier.height(8.dp))
            Text(text = "$senderName sta giocando a scacchi", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
            Spacer(modifier = Modifier.height(12.dp))
            Button(onClick = { val intent = Intent(context, com.fmorea.syncthing.chess.ChessActivity::class.java).apply { action = Intent.ACTION_VIEW; val uri = androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.provider", file); data = uri; addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) }; context.startActivity(intent) }, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.primary), shape = RoundedCornerShape(8.dp)) { Icon(Icons.Default.PlayArrow, null); Spacer(modifier = Modifier.width(8.dp)); Text("ENTRA IN GIOCO") }
        }
    }
}

@Composable
fun CalendarCardView(file: File, senderName: String, onOpenCalendar: () -> Unit) {
    val event = remember(file) { CalendarEvent.fromFile(file) }
    val configuration = LocalConfiguration.current
    Surface(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp), color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.3f), shape = RoundedCornerShape(12.dp)) {
        Column(modifier = Modifier.padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(Icons.Default.CalendarToday, null, modifier = Modifier.size(40.dp), tint = MaterialTheme.colorScheme.secondary)
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "$senderName ha condiviso un evento",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSecondaryContainer
            )
            Text(
                text = event?.title ?: "Evento Calendario",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center
            )
            if (event != null) {
                val configuration = LocalConfiguration.current
                val locale = remember(configuration) {
                    ConfigurationCompat.getLocales(configuration).get(0) ?: Locale.getDefault()
                }
                val sdf = remember(locale) { SimpleDateFormat("dd/MM/yyyy", locale) }
                Text(
                    text = "${sdf.format(Date(event.date))} | ${event.startTime ?: "00:00"}",
                    style = MaterialTheme.typography.bodySmall
                )
            }
            Spacer(modifier = Modifier.height(12.dp))
            Button(
                onClick = onOpenCalendar,
                colors = ButtonDefaults.filledTonalButtonColors(),
                shape = RoundedCornerShape(8.dp)
            ) {
                Icon(Icons.Default.OpenInNew, null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text("APRI CALENDARIO")
            }
        }
    }
}

@Composable
fun ChatHub(
    broadcastLastMsg: LinkThingMessage?,
    privateConversations: List<PrivateChatSummary>,
    onOpenBroadcast: () -> Unit,
    onOpenPrivate: (String) -> Unit
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 16.dp)
    ) {
        item {
            SectionHeader(text = "Canali Mesh")
        }
        item {
            Surface(
                onClick = onOpenBroadcast,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                shape = RoundedCornerShape(16.dp),
                color = Color.Transparent
            ) {
                ListItem(
                    headlineContent = { 
                        Text(
                            text = stringResource(R.string.global_chat),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        ) 
                    },
                    supportingContent = { 
                        Text(
                            text = broadcastLastMsg?.content ?: "Nessun messaggio recente",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        ) 
                    },
                    leadingContent = {
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(52.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Default.Groups, 
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onPrimary,
                                    modifier = Modifier.size(28.dp)
                                )
                            }
                        }
                    },
                    trailingContent = {
                        if (broadcastLastMsg != null) {
                            val configuration = LocalConfiguration.current
                            val timeStr = remember(broadcastLastMsg.timestamp, configuration) {
                                val locale = ConfigurationCompat.getLocales(configuration).get(0) ?: Locale.getDefault()
                                SimpleDateFormat("HH:mm", locale).format(Date(broadcastLastMsg.timestamp))
                            }
                            Text(
                                text = timeStr,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.outline
                            )
                        }
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent)
                )
            }
        }
        
        item {
            SectionHeader(text = "Messaggi Diretti")
        }
        
        if (privateConversations.isEmpty()) {
            item {
                Box(
                    modifier = Modifier.fillMaxWidth().padding(32.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "Inizia a scrivere ai tuoi contatti in modo cifrato e sicuro.",
                        textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.outline
                    )
                }
            }
        } else {
            items(privateConversations) { summary ->
                Surface(
                    onClick = { onOpenPrivate(summary.deviceId) },
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                    shape = RoundedCornerShape(16.dp),
                    color = Color.Transparent
                ) {
                    ListItem(
                        headlineContent = { 
                            Text(
                                text = summary.displayName,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            ) 
                        },
                        supportingContent = { 
                            Text(
                                text = summary.lastMsg.content,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            ) 
                        },
                        leadingContent = { 
                            Avatar(deviceId = summary.deviceId, profile = summary.profile, size = 52) 
                        },
                        trailingContent = {
                            val configuration = LocalConfiguration.current
                            val timeStr = remember(summary.lastMsg.timestamp, configuration) {
                                val locale = ConfigurationCompat.getLocales(configuration).get(0) ?: Locale.getDefault()
                                SimpleDateFormat("HH:mm", locale).format(Date(summary.lastMsg.timestamp))
                            }
                            Column(horizontalAlignment = Alignment.End) {
                                Text(
                                    text = timeStr,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.outline
                                )
                                if (summary.lastMsg.isMail) {
                                    Icon(
                                        imageVector = Icons.Default.Lock, 
                                        contentDescription = "Cifrato",
                                        modifier = Modifier.size(12.dp).padding(top = 4.dp),
                                        tint = MaterialTheme.colorScheme.tertiary.copy(alpha = 0.6f)
                                    )
                                }
                            }
                        },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent)
                    )
                }
                HorizontalDivider(
                    modifier = Modifier.padding(horizontal = 16.dp),
                    thickness = 0.5.dp,
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                )
            }
        }
    }
}
