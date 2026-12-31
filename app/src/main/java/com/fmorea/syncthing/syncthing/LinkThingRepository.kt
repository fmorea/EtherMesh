package com.fmorea.syncthing.syncthing

import android.content.Context
import android.os.Environment
import android.os.FileObserver
import android.util.Log
import com.fmorea.syncthing.service.Constants
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.io.File
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.ConcurrentHashMap

/**
 * Ultra-optimized Repository for Global Network.
 * Handles high message volume with minimal I/O and CPU usage.
 */
class LinkThingRepository(
    private val context: Context,
    private val getLocalDeviceId: () -> String
) {
    private val TAG = "LinkThingRepo"
    val rootDir = File(context.filesDir, Constants.LINKTHING_DIR_NAME)
    val metadataDir = File(rootDir, Constants.LINKTHING_METADATA_DIR_NAME)
    val peersDir = File(metadataDir, Constants.LINKTHING_PEERS_DIR_NAME)
    
    private var currentLimit = 50 
    private val PAGE_SIZE = 50

    private val _messages = MutableStateFlow<List<LinkThingMessage>>(emptyList())
    val messages: StateFlow<List<LinkThingMessage>> = _messages

    private val _profilesVersion = MutableStateFlow(0)
    val profilesVersion: StateFlow<Int> = _profilesVersion

    private val _beaconDeviceIds = MutableStateFlow<Set<String>>(emptySet())
    val beaconDeviceIds: StateFlow<Set<String>> = _beaconDeviceIds

    // Peer classification state machine: UNKNOWN -> INFRASTRUCTURE | ACTIVE_PEER
    private val peerClassifier = PeerClassifier()
    private val _peerStatuses = MutableStateFlow<Map<String, PeerStatus>>(emptyMap())
    val peerStatuses: StateFlow<Map<String, PeerStatus>> = _peerStatuses

    // Map of DeviceID -> IntroducerID (parsed from .net files)
    private val _meshTopology = MutableStateFlow<Map<String, String>>(emptyMap())
    val meshTopology: StateFlow<Map<String, String>> = _meshTopology

    private val _meshEdges = MutableStateFlow<Set<Triple<String, String, String>>>(emptySet())
    val meshEdges: StateFlow<Set<Triple<String, String, String>>> = _meshEdges

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var warmUpJob: Job? = null
    private val _bannedDeviceIds = MutableStateFlow<Set<String>>(emptySet())
    val bannedDeviceIds: StateFlow<Set<String>> = _bannedDeviceIds
    
    val isLocalUserBanned: StateFlow<Boolean> = _bannedDeviceIds.map { banned ->
        banned.contains(getLocalDeviceId())
    }.stateIn(scope, SharingStarted.Eagerly, false)
    private val messageCache = ConcurrentHashMap<String, LinkThingMessage>()
    private val fileTimestampCache = ConcurrentHashMap<String, Long>()

    // Map of messageId (timestamp_deviceId) -> Map of receiverId to ackTimestamp
    private val ackCache = ConcurrentHashMap<String, MutableMap<String, Long>>()

    private var lastTimestamp = 0L
    @Synchronized
    private fun getUniqueTimestamp(): Long {
        var now = System.currentTimeMillis()
        if (now <= lastTimestamp) {
            now = lastTimestamp + 1
        }
        lastTimestamp = now
        return now
    }

    private var refreshJob: Job? = null
    private val refreshDelayMs = 500L // Increased debounce to avoid thrashing during sync

    private var rootObserver: FileObserver? = null
    private var peersObserver: FileObserver? = null

    private fun buildRootObserver(): FileObserver =
        object : FileObserver(rootDir.absolutePath, CREATE or MODIFY or MOVED_TO or DELETE) {
            override fun onEvent(event: Int, path: String?) {
                if (path == null || path.startsWith(".") || path.contains(".syncthing.")) return
                if (path.endsWith(".ack")) {
                    triggerRefresh()
                    return
                }
                if (path.endsWith(".net")) {
                    refreshBeacons()
                    return
                }
                if (path.endsWith(".ban")) {
                    refreshBans()
                    triggerRefresh()
                    return
                }
                if (path.endsWith(".mail")) {
                    triggerRefresh()
                    return
                }
                if (path.endsWith(".request")) {
                    handleKeyRequest(path)
                    return
                }
                if (path.endsWith(".INFO") || isImagePath(path)) {
                    _profilesVersion.value++
                }
                triggerRefresh()
            }
        }

    // FileObserver non è ricorsivo: osserviamo esplicitamente .linkthing/peers per promozione istantanea.
    private fun buildPeersObserver(): FileObserver =
        object : FileObserver(peersDir.absolutePath, CREATE or MODIFY or MOVED_TO or DELETE or MOVED_FROM) {
            override fun onEvent(event: Int, path: String?) {
                if (path == null || !PeerPresence.isValidPresenceFileName(path)) return
                val deviceId = PeerPresence.deviceIdFromFileName(path) ?: return
                val masked = event and ALL_EVENTS
                if (masked and (DELETE or MOVED_FROM) != 0) {
                    val file = PeerPresence.fileForDevice(peersDir, deviceId)
                    if (!file.exists()) {
                        onPresenceFileRemoved(deviceId)
                        return
                    }
                }
                onPresenceFileChanged(deviceId)
            }
        }

    private fun startObservers() {
        stopObservers()
        ensureDir()
        rootObserver = buildRootObserver().also { it.startWatching() }
        peersObserver = buildPeersObserver().also { it.startWatching() }
    }

    private fun stopObservers() {
        rootObserver?.stopWatching()
        peersObserver?.stopWatching()
    }

    private fun isImagePath(path: String): Boolean {
        val ext = path.substringAfterLast(".", "").lowercase()
        return ext in listOf("jpg", "jpeg", "png", "webp")
    }

    init {
        startObservers()
        refreshBans()
        refreshPeerPresences()
        triggerRefresh()
        refreshBeacons()
    }

    private fun ensureDir() {
        if (!rootDir.exists()) rootDir.mkdirs()
        if (!peersDir.exists()) peersDir.mkdirs()
    }

    fun refresh() {
        startObservers()
        refreshBans()
        refreshPeerPresences()
        triggerRefresh()
        refreshBeacons()
    }

    fun loadMore() {
        currentLimit += PAGE_SIZE
        triggerRefresh()
    }

    private fun triggerRefresh() {
        refreshJob?.cancel()
        refreshJob = scope.launch {
            delay(refreshDelayMs)
            refreshMessagesInternal()
        }
    }

    private suspend fun refreshMessagesInternal() {
        withContext(Dispatchers.IO) {
            val allFiles = rootDir.listFiles() ?: return@withContext
            val banned = _bannedDeviceIds.value
            
            // Fast scan for ACKs first
            val ackFiles = rootDir.listFiles { _, name -> name.endsWith(".ack") } ?: emptyArray()
            ackCache.clear()
            ackFiles.forEach { file ->
                val parts = file.name.removeSuffix(".ack").split("_")
                if (parts.size >= 3) {
                    val msgKey = "${parts[0]}_${parts[1]}"
                    val receiverId = parts[2]
                    val ackTime = file.lastModified()
                    ackCache.getOrPut(msgKey) { ConcurrentHashMap<String, Long>() }[receiverId] = ackTime
                }
            }

            // Filter as efficiently as possible
            val validFiles = allFiles.filter { file ->
                val name = file.name
                val isBanned = banned.any { name.contains(it) }
                if (name.endsWith(".request")) {
                    handleKeyRequest(name)
                }
                !isBanned && file.isFile && !name.startsWith(".") && !name.contains(".syncthing.") && 
                (name.endsWith(".msg") || name.endsWith(".chess") || name.endsWith(".mail") || name.contains("_")) &&
                !name.endsWith(".ack") && !name.endsWith(".INFO") && !name.endsWith(".net") && !name.endsWith(".ban") &&
                !name.endsWith(".request")
            }
            
            if (validFiles.isEmpty()) {
                _messages.value = emptyList()
                return@withContext
            }

            // Fast sort by name (unix timestamp is at start)
            val newestBatch = validFiles.sortedByDescending { it.name }.take(currentLimit)
            
            val deviceId = getLocalDeviceId()
            val dateFormat = SimpleDateFormat("dd MMMM yyyy", Locale.getDefault())

            // Incremental parsing with double cache
            val updatedMessages = newestBatch.map { file ->
                val fileName = file.name
                val lastMod = file.lastModified()
                val cached = messageCache[fileName]
                
                val msg = if (cached != null && fileTimestampCache[fileName] == lastMod) {
                    cached
                } else {
                    LinkThingMessage.fromFile(file, deviceId)?.also {
                        messageCache[fileName] = it
                        fileTimestampCache[fileName] = lastMod
                    }
                }
                
                // Attach ACKs
                msg?.let {
                    val acks = ackCache[it.msgId] ?: emptyMap<String, Long>()
                    if (it.acknowledgments != acks) it.copy(acknowledgments = acks) else it
                }
            }.filterNotNull()
            .sortedByDescending { it.timestamp } // Assicura ordine cronologico decrescente

            // Auto-send ACKs for new non-local messages
            updatedMessages.forEach { msg ->
                if (!msg.isLocal && !msg.acknowledgments.contains(deviceId)) {
                    sendAcknowledgment(msg)
                }
            }

            // Virtual Date Headers: aggiunti sul messaggio più vecchio di ogni giorno
            // per apparire correttamente in cima al gruppo nel LazyColumn invertito.
            var lastDate = ""
            val messagesWithHeaders = updatedMessages.asReversed().map { msg ->
                val dateStr = dateFormat.format(Date(msg.timestamp))
                val header = if (dateStr != lastDate) {
                    lastDate = dateStr
                    dateStr
                } else null
                
                if (msg.dateHeader != header) msg.copy(dateHeader = header) else msg
            }.asReversed()

            // Emit update to UI
            _messages.value = messagesWithHeaders
            
            // Background cleanup of cache
            if (messageCache.size > currentLimit * 2) {
                val currentNames = newestBatch.map { it.name }.toSet()
                messageCache.keys.retainAll(currentNames)
                fileTimestampCache.keys.retainAll(currentNames)
            }
        }
    }

    fun sendMessage(content: String, replyTo: LinkThingMessage? = null) {
        scope.launch {
            val id = getLocalDeviceId()
            if (id.isBlank()) return@launch
            val timestamp = getUniqueTimestamp()
            val fileName = if (replyTo != null) {
                "${timestamp}_${id}_${replyTo.timestamp}_${replyTo.deviceId}.msg"
            } else {
                "${timestamp}_${id}.msg"
            }
            val file = File(rootDir, fileName)
            try {
                file.writeText(content, Charsets.UTF_8)
                triggerRefresh()
            } catch (e: Exception) { Log.e(TAG, "Fail send", e) }
        }
    }

    fun sendMail(recipientId: String, encryptedContent: String) {
        scope.launch {
            val id = getLocalDeviceId()
            if (id.isBlank()) return@launch
            val timestamp = getUniqueTimestamp()
            val fileName = "${timestamp}_${id}_$recipientId.mail"
            val file = File(rootDir, fileName)
            try {
                file.writeText(encryptedContent, Charsets.UTF_8)
                triggerRefresh()
            } catch (e: Exception) { Log.e(TAG, "Fail send mail", e) }
        }
    }

    fun requestPublicKey(peerId: String) {
        if (getPeerRole(peerId) == PeerRole.INFRASTRUCTURE) {
            Log.d(TAG, "Skipping key request for infrastructure node $peerId")
            return
        }
        scope.launch {
            val myId = getLocalDeviceId()
            if (myId.isBlank()) return@launch
            val timestamp = getUniqueTimestamp()
            val fileName = "${timestamp}_${myId}_${peerId}.request"
            val file = File(rootDir, fileName)
            try {
                file.writeText("REQUEST_PUBLIC_KEY", Charsets.UTF_8)
            } catch (e: Exception) { Log.e(TAG, "Fail request key", e) }
        }
    }

    private fun handleKeyRequest(path: String) {
        val parts = path.split("_")
        if (parts.size < 3) return
        val recipientId = parts[2].substringBefore(".")
        val myId = getLocalDeviceId()
        
        if (recipientId == myId) {
            // It's for me! I should re-announce my profile to provide my public key
            scope.launch {
                val profile = UserProfile.load(myId, myId, rootDir)
                UserProfile.save(profile, myId, rootDir)
                // Delete the request file to avoid loops and cleanup
                File(rootDir, path).delete()
            }
        }
    }

    fun sendAttachment(uri: android.net.Uri, recipientId: String? = null) {
        scope.launch {
            val id = getLocalDeviceId()
            if (id.isBlank()) return@launch
            val timestamp = getUniqueTimestamp()
            val originalName = getFileName(uri) ?: "file_${timestamp}"
            
            val fileName = if (recipientId != null) "${timestamp}_${id}_${recipientId}_$originalName" else "${timestamp}_${id}_$originalName"
            val file = File(rootDir, fileName)
            try {
                context.contentResolver.openInputStream(uri)?.use { input ->
                    file.outputStream().use { output -> input.copyTo(output) }
                }
                triggerRefresh()
            } catch (e: Exception) { Log.e(TAG, "Fail attach", e) }
        }
    }

    fun saveAudioRecording(tempFile: File) {
        scope.launch {
            val id = getLocalDeviceId()
            if (id.isBlank()) return@launch
            val timestamp = getUniqueTimestamp()
            val destFile = File(rootDir, "${timestamp}_${id}_audio.m4a")
            try {
                tempFile.inputStream().use { input -> destFile.outputStream().use { output -> input.copyTo(output) } }
                tempFile.delete()
                triggerRefresh()
            } catch (e: Exception) { Log.e(TAG, "Fail audio", e) }
        }
    }

    private fun getFileName(uri: android.net.Uri): String? {
        val cursor = context.contentResolver.query(uri, null, null, null, null)
        cursor?.use {
            if (it.moveToFirst()) {
                val index = it.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (index != -1) return it.getString(index)
            }
        }
        return null
    }

    fun refreshBans() {
        scope.launch {
            val banFiles = rootDir.listFiles { _, name -> name.endsWith(".ban") } ?: emptyArray()
            val bannedIds = banFiles.map { it.name.removeSuffix(".ban") }.toSet()
            _bannedDeviceIds.value = bannedIds
        }
    }

    fun refreshBeacons() {
        scope.launch {
            val allNetFiles = rootDir.listFiles()?.filter { it.isFile && it.name.endsWith(".net") } ?: emptyList()
            val banned = _bannedDeviceIds.value
            
            val foundIds = mutableSetOf<String>()
            val topology = mutableMapOf<String, String>()
            val edges = mutableSetOf<Triple<String, String, String>>()
            
            allNetFiles.forEach { file ->
                val netName = file.name.removeSuffix(".net")
                val nameParts = netName.split("_")
                if (nameParts.size >= 2) {
                    val nodeA = nameParts[0]
                    val nodeB = nameParts[1]
                    
                    if (!banned.contains(nodeA) && !banned.contains(nodeB)) {
                        foundIds.add(nodeA)
                        foundIds.add(nodeB)
                        edges.add(Triple(nodeA, nodeB, netName))
                        
                        try {
                            val rawContent = file.readText().trim()
                            val content = if (rawContent.contains(":")) rawContent.substringBefore(":") else rawContent
                            
                            if (content.length > 10 && !banned.contains(content)) {
                                topology[nodeB] = content
                                edges.add(Triple(content, nodeB, "topology"))
                            } else if (!banned.contains(nodeA)) {
                                topology[nodeB] = nodeA 
                            }
                        } catch (e: Exception) {}
                    }
                }
            }
            
            _beaconDeviceIds.value = foundIds
            _meshTopology.value = topology
            _meshEdges.value = edges
        }
    }

    fun updateBeacons(friends: List<com.fmorea.syncthing.model.Device>, myPublicKey: String? = null) {
        scope.launch {
            val myId = getLocalDeviceId()
            if (myId.isBlank()) return@launch
            friends.forEach { friend ->
                val file = File(rootDir, "${myId}_${friend.deviceID}.net")
                // Always update or create if we have a public key to propagate
                try { 
                    val introducer = friend.introducedBy.ifBlank { myId }
                    val content = if (myPublicKey != null) "$introducer:$myPublicKey" else introducer
                    file.writeText(content)
                } catch (e: Exception) {}
            }
        }
    }

    fun deleteMessage(message: LinkThingMessage) {
        deleteMessages(listOf(message))
    }

    fun deleteMessages(messages: List<LinkThingMessage>) {
        scope.launch {
            messages.forEach { msg ->
                val file = File(rootDir, msg.fileName)
                if (file.exists()) {
                    file.delete()
                    messageCache.remove(msg.fileName)
                    fileTimestampCache.remove(msg.fileName)
                }
            }
            triggerRefresh()
        }
    }

    fun editMessage(message: LinkThingMessage, newContent: String) {
        if (message.isAttachment) return
        scope.launch {
            val file = File(rootDir, message.fileName)
            if (file.exists()) {
                file.writeText(newContent)
                triggerRefresh()
            }
        }
    }

    fun sendAcknowledgment(message: LinkThingMessage) {
        val myId = getLocalDeviceId()
        if (myId.isBlank() || message.deviceId == myId) return
        scope.launch {
            val ackFile = File(rootDir, "${message.timestamp}_${message.deviceId}_${myId}.ack")
            if (!ackFile.exists()) {
                try {
                    ackFile.writeText("OK")
                } catch (e: Exception) { Log.e(TAG, "Fail ack", e) }
            }
        }
    }

    fun getPeerRole(deviceId: String): PeerRole = peerClassifier.getRole(deviceId)

    fun getPeerPresence(deviceId: String): PeerPresence? = _peerStatuses.value[deviceId]?.presence

    /**
     * Pubblica (in modo idempotente e atomico) il file di presenza immutabile del nodo locale
     * in `.linkthing/peers/<LOCAL_DEVICE_ID>.json`.
     */
    fun publishLocalPresence(
        displayName: String,
        appVersion: String? = null,
        capabilities: List<String> = PeerPresence.DEFAULT_CAPABILITIES
    ) {
        val myId = getLocalDeviceId()
        if (myId.isBlank()) return
        scope.launch {
            ensureDir()
            val presence = PeerPresence(
                schemaVersion = PeerPresence.CURRENT_SCHEMA_VERSION,
                deviceId = myId,
                displayName = displayName.trim(),
                timestamp = System.currentTimeMillis(),
                capabilities = capabilities,
                appVersion = appVersion
            )
            val written = PeerPresence.writeIfChanged(peersDir, presence)
            if (written) {
                Log.d(TAG, "Published local peer presence for $myId")
            }
        }
    }

    fun refreshPeerPresences() {
        scope.launch {
            ensureDir()
            val myId = getLocalDeviceId()
            val onDisk = PeerPresence.scanAll(peersDir)
            if (peerClassifier.reconcilePresences(onDisk, myId)) {
                emitPeerStatuses()
            }
            scheduleWarmUpEvaluation()
        }
    }

    fun syncKnownPeers(deviceIds: Collection<String>, connectedIds: Set<String>) {
        val myId = getLocalDeviceId()
        var changed = peerClassifier.registerPeers(deviceIds, myId)
        val retained = deviceIds.filter { it.isNotBlank() && it != myId }.toSet()
        if (peerClassifier.retainOnly(retained)) {
            changed = true
        }
        retained.forEach { id ->
            if (peerClassifier.setPeerConnected(id, id in connectedIds, myId)) {
                changed = true
            }
        }
        if (changed) {
            emitPeerStatuses()
        }
        scheduleWarmUpEvaluation()
    }

    fun onPeerConnectedChanged(deviceId: String, connected: Boolean) {
        if (peerClassifier.setPeerConnected(deviceId, connected, getLocalDeviceId())) {
            emitPeerStatuses()
        }
        scheduleWarmUpEvaluation()
    }

    fun onPeerIndexSyncSignal(deviceId: String, completed: Boolean) {
        if (peerClassifier.onIndexSyncSignal(deviceId, completed, getLocalDeviceId())) {
            emitPeerStatuses()
        }
        scheduleWarmUpEvaluation()
    }

    fun onLocalFolderStateChanged(folderState: String?) {
        if (peerClassifier.setLocalFolderState(folderState)) {
            emitPeerStatuses()
        }
        scheduleWarmUpEvaluation()
    }

    private fun onPresenceFileChanged(deviceId: String) {
        val myId = getLocalDeviceId()
        if (deviceId.isBlank() || deviceId == myId) return
        scope.launch {
            val file = PeerPresence.fileForDevice(peersDir, deviceId)
            val presence = PeerPresence.readFromFile(file, deviceId) ?: return@launch
            if (peerClassifier.onPresenceDetected(presence, myId)) {
                emitPeerStatuses()
                _profilesVersion.value++
            }
            scheduleWarmUpEvaluation()
        }
    }

    private fun onPresenceFileRemoved(deviceId: String) {
        scope.launch {
            if (peerClassifier.onPresenceRemoved(deviceId)) {
                emitPeerStatuses()
            }
            scheduleWarmUpEvaluation()
        }
    }

    private fun emitPeerStatuses() {
        _peerStatuses.value = peerClassifier.snapshot()
    }

    private fun scheduleWarmUpEvaluation() {
        val delayMs = peerClassifier.nextWarmUpCheckDelayMs() ?: run {
            warmUpJob?.cancel()
            warmUpJob = null
            return
        }
        warmUpJob?.cancel()
        warmUpJob = scope.launch {
            if (delayMs > 0L) {
                delay(delayMs)
            }
            if (peerClassifier.evaluatePending()) {
                emitPeerStatuses()
            }
            val nextDelay = peerClassifier.nextWarmUpCheckDelayMs()
            if (nextDelay != null) {
                scheduleWarmUpEvaluation()
            }
        }
    }

    fun stop() {
        warmUpJob?.cancel()
        stopObservers()
        scope.cancel()
    }
}
