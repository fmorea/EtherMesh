package com.fmorea.syncthing.syncthing

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import com.fmorea.syncthing.service.Constants
import com.fmorea.syncthing.service.HotspotDiscoveryManager
import com.fmorea.syncthing.service.SyncthingService
import kotlinx.coroutines.flow.*
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData

import androidx.preference.PreferenceManager
import com.fmorea.syncthing.util.ConfigRouter
import com.fmorea.syncthing.model.Device
import com.fmorea.syncthing.model.Folder
import com.fmorea.syncthing.service.RestApi
import android.util.Log
import com.fmorea.syncthing.R
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import java.security.PrivateKey

enum class FileViewMode {
    GRID, LIST
}

enum class FileSortMode {
    NAME_ASC, NAME_DESC, DATE_ASC, DATE_DESC, SIZE_ASC, SIZE_DESC, TYPE
}

class LinkThingViewModel(application: Application) : AndroidViewModel(application) {

    companion object {
        val SYSTEM_EXTENSIONS = setOf("msg", "ack", "mail", "net", "info", "ban", "request", "cal", "chess")

        // Profile avatars: <deviceId>_<discloserId>_<timestamp>.(jpg|jpeg|png|webp)
        // or legacy <deviceId>.(jpg|jpeg|png|webp)
        private val PROFILE_AVATAR_REGEX = Regex(
            "^(?:[A-Z0-9]{7}-){7}[A-Z0-9]{7}(?:_(?:[A-Z0-9]{7}-){7}[A-Z0-9]{7}_\\d+)?\\.(?:jpg|jpeg|png|webp)$",
            RegexOption.IGNORE_CASE
        )

        fun isEtherMeshSystemFile(file: File): Boolean {
            val name = file.name
            if (name.startsWith(".") || name.contains(".syncthing.")) return true
            if (file.isDirectory) return false
            if (file.extension.lowercase() in SYSTEM_EXTENSIONS) return true
            return PROFILE_AVATAR_REGEX.matches(name)
        }
    }

    private val prefs = PreferenceManager.getDefaultSharedPreferences(application)
    private val configRouter = ConfigRouter(application)
    private var restApi: RestApi? = null
    private val prefsLocalDeviceId: String
        get() = prefs.getString(Constants.PREF_LOCAL_DEVICE_ID, "") ?: ""
    
    private val repository = LinkThingRepository(application) { prefsLocalDeviceId }
    
    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery
    
    private val _friendProfiles = MutableStateFlow<Map<String, UserProfile>>(emptyMap())
    val friendProfiles: StateFlow<Map<String, UserProfile>> = _friendProfiles

    private val _privateKey = MutableStateFlow<PrivateKey?>(null)
    val privateKey: StateFlow<PrivateKey?> = _privateKey

    val messages: StateFlow<List<LinkThingMessage>> = combine(
        repository.messages,
        _searchQuery,
        _friendProfiles,
        _privateKey
    ) { allMessages, query, profiles, privKey ->
        val myId = prefsLocalDeviceId
        
        // PRIVACY: Filter out private messages that don't involve the local user
        val filteredForPrivacy = allMessages.filter { msg ->
            !msg.isMail || msg.deviceId == myId || msg.recipientId == myId
        }

        val decrypted = filteredForPrivacy.map { msg ->
            if (msg.isMail && !msg.isDecrypted && privKey != null) {
                val senderId = msg.deviceId
                val recipientId = msg.recipientId
                
                if (recipientId == myId || senderId == myId) {
                    val peerId = if (senderId == myId) recipientId else senderId
                    val peerProfile = profiles[peerId] ?: UserProfile.load(peerId!!, myId, repository.rootDir)
                    val peerPubStr = peerProfile.publicKey
                    
                    if (peerPubStr != null) {
                        try {
                            val peerPub = CryptoUtils.stringToPublicKey(peerPubStr)
                            val sharedSecret = CryptoUtils.getSharedSecret(privKey, peerPub)
                            val decryptedContent = CryptoUtils.decrypt(msg.content, sharedSecret)
                            msg.copy(content = decryptedContent, isDecrypted = true)
                        } catch (e: Exception) {
                            msg.copy(content = getApplication<Application>().getString(com.fmorea.syncthing.R.string.error_decryption_failed), isDecrypted = false)
                        }
                    } else {
                        msg.copy(content = getApplication<Application>().getString(com.fmorea.syncthing.R.string.label_missing_public_key), isDecrypted = false)
                    }
                } else {
                    // This case should be handled by the filter above, but keeping it for safety
                    msg.copy(content = getApplication<Application>().getString(com.fmorea.syncthing.R.string.label_private_message), isDecrypted = false)
                }
            } else msg
        }
        
        if (query.isBlank()) decrypted
        else decrypted.filter { it.content.contains(query, ignoreCase = true) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val privateConversations: StateFlow<List<PrivateChatSummary>> = combine(
        messages,
        _friendProfiles
    ) { msgs, profiles ->
        msgs.filter { it.isMail }
            .groupBy { if (it.isLocal) it.recipientId else it.deviceId }
            .mapNotNull { (id, list) ->
                if (id == null) return@mapNotNull null
                val lastMsg = list.firstOrNull() ?: return@mapNotNull null
                PrivateChatSummary(
                    deviceId = id,
                    displayName = profiles[id]?.getDisplayName() ?: id.take(8),
                    lastMsg = lastMsg,
                    profile = profiles[id]
                )
            }.sortedByDescending { it.lastMsg.timestamp }
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val meshTopology: StateFlow<Map<String, String>> = repository.meshTopology
    val meshEdges: StateFlow<Set<Triple<String, String, String>>> = repository.meshEdges

    private val _friends = MutableStateFlow<List<Device>>(emptyList())
    val friends: StateFlow<List<Device>> = _friends

    val peerStatuses: StateFlow<Map<String, PeerStatus>> = repository.peerStatuses

    val activePeers: StateFlow<List<Device>> = combine(_friends, peerStatuses) { all, statuses ->
        all.filter { statuses[it.deviceID]?.role == PeerRole.ACTIVE_PEER }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val unknownPeers: StateFlow<List<Device>> = combine(_friends, peerStatuses) { all, statuses ->
        all.filter { (statuses[it.deviceID]?.role ?: PeerRole.UNKNOWN) == PeerRole.UNKNOWN }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val infrastructureNodes: StateFlow<List<Device>> = combine(_friends, peerStatuses) { all, statuses ->
        all.filter { statuses[it.deviceID]?.role == PeerRole.INFRASTRUCTURE }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _userProfile = MutableStateFlow(UserProfile(prefsLocalDeviceId))
    val userProfile: StateFlow<UserProfile> = _userProfile

    private val _allProfiles = MutableStateFlow<Map<String, List<UserProfile>>>(emptyMap())
    val allProfiles: StateFlow<Map<String, List<UserProfile>>> = _allProfiles

    private val _localDevice = MutableStateFlow<Device?>(null)
    val localDevice: StateFlow<Device?> = _localDevice

    private val _syncthingDiscoveredIds = MutableStateFlow<Set<String>>(emptySet())
    private val _hotspotDiscoveredPeers = MutableStateFlow<Map<String, String>>(emptyMap())
    private val lastAppliedHotspotAddresses = ConcurrentHashMap<String, String>()
    private val toastedDiscoveryIds = mutableSetOf<String>()

    private val peerSyncReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != Constants.ACTION_PEER_SYNC_STATE) return
            val eventType = intent.getStringExtra(Constants.EXTRA_PEER_EVENT_TYPE) ?: return
            val deviceId = intent.getStringExtra(Constants.EXTRA_PEER_DEVICE_ID)
            when (eventType) {
                "connected" -> if (!deviceId.isNullOrBlank()) {
                    repository.onPeerConnectedChanged(deviceId, true)
                }
                "disconnected" -> if (!deviceId.isNullOrBlank()) {
                    repository.onPeerConnectedChanged(deviceId, false)
                }
                "folder_completion" -> if (!deviceId.isNullOrBlank()) {
                    val completion = intent.getDoubleExtra(Constants.EXTRA_PEER_COMPLETION, -1.0)
                    val needBytes = intent.getDoubleExtra(Constants.EXTRA_PEER_NEED_BYTES, -1.0)
                    val synced = completion >= 100.0 && (needBytes <= 0.0)
                    repository.onPeerIndexSyncSignal(deviceId, synced)
                }
                "remote_index_updated" -> {
                    // RemoteIndexUpdated conferma che il peer ha scambiato metadati;
                    // verifichiamo /rest/db/completion per confermare il completamento reale senza falsi positivi.
                    val api = restApi
                    if (!deviceId.isNullOrBlank() && api != null && api.isConfigLoaded) {
                        api.queryFolderCompletion(deviceId, Constants.LINKTHING_FOLDER_ID) { info ->
                            if (info != null) {
                                repository.onPeerIndexSyncSignal(deviceId, info.indexSynced)
                            }
                        }
                    }
                }
                "folder_state" -> {
                    val state = intent.getStringExtra(Constants.EXTRA_PEER_FOLDER_STATE)
                    repository.onLocalFolderStateChanged(state)
                }
                "presence_item_finished" -> {
                    repository.refreshPeerPresences()
                }
            }
        }
    }

    private val peerDiscoveredReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != HotspotDiscoveryManager.ACTION_PEER_DISCOVERED) return
            val peerId = intent.getStringExtra(HotspotDiscoveryManager.EXTRA_DEVICE_ID)
            val directAddr = intent.getStringExtra(HotspotDiscoveryManager.EXTRA_DIRECT_ADDRESS)
            if (!peerId.isNullOrBlank() && !directAddr.isNullOrBlank()) {
                _hotspotDiscoveredPeers.update { current ->
                    if (current[peerId] == directAddr) current else current + (peerId to directAddr)
                }
                viewModelScope.launch(Dispatchers.IO) {
                    applyDiscoveredHotspotPeer(peerId, directAddr)
                    refreshFriends()
                }
            } else {
                refreshFriends()
            }
        }
    }

    val discoveredDevices: StateFlow<Set<String>> = combine(
        repository.beaconDeviceIds,
        _friends,
        localDevice,
        _syncthingDiscoveredIds,
        _hotspotDiscoveredPeers
    ) { beaconIds, currentFriends, local, stDiscoveredIds, hotspotPeers ->
        val friendIds = currentFriends.map { it.deviceID }.toSet()
        val myId = local?.deviceID ?: prefsLocalDeviceId
        (beaconIds + stDiscoveredIds + hotspotPeers.keys).filter { it != myId && it !in friendIds }.toSet()
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptySet())

    private val _syncStatus = MutableStateFlow("Offline")
    val syncStatus: StateFlow<String> = _syncStatus

    private val _vaultCurrentPath = MutableStateFlow<File?>(null)
    private val _vaultCategory = MutableStateFlow<String?>(null)
    private val _showSystemFiles = MutableStateFlow(false)
    val showSystemFiles: StateFlow<Boolean> = _showSystemFiles

    val vaultFiles: StateFlow<List<File>> = combine(
        _vaultCurrentPath,
        _vaultCategory,
        repository.profilesVersion,
        _showSystemFiles
    ) { path, category, _, showSystem ->
        val root = getRootDir()
        val targetPath = path ?: root
        val myId = getLocalDeviceId()
        
        val rawList = if (category != null) {
            val labelComm = getApplication<Application>().getString(R.string.category_messages)
            val labelNet = getApplication<Application>().getString(R.string.category_network)
            val labelMedia = getApplication<Application>().getString(R.string.category_media)
            val labelProfile = getApplication<Application>().getString(R.string.category_profiles)
            
            when (category) {
                labelNet -> root.listFiles { _, name -> name.lowercase().endsWith(".net") }?.toList() ?: emptyList()
                labelProfile -> root.listFiles { _, name -> name.lowercase().endsWith(".info") }?.toList() ?: emptyList()
                labelComm -> root.walkTopDown()
                    .onEnter { !it.name.startsWith(".") }
                    .filter { it.isFile && (it.extension.lowercase() == "msg" || it.extension.lowercase() == "ack" || it.extension.lowercase() == "mail") }
                    .toList()
                labelMedia -> {
                    root.walkTopDown()
                        .onEnter { !it.name.startsWith(".") }
                        .filter { it.isFile && !isEtherMeshSystemFile(it) }
                        .toList()
                }
                else -> root.walkTopDown()
                    .onEnter { showSystem || !isEtherMeshSystemFile(it) }
                    .filter { (it.isFile || it.isDirectory) && (showSystem || !isEtherMeshSystemFile(it)) }
                    .toList()
            }
        } else {
            val entries = targetPath.listFiles()?.toList() ?: emptyList()
            if (showSystem) entries else entries.filterNot { isEtherMeshSystemFile(it) }
        }

        rawList.filter { file ->
            if (file.name.endsWith(".mail")) {
                val parts = file.name.split("_")
                if (parts.size >= 3) {
                    val senderId = parts[1]
                    val recipientId = parts[2].substringBefore(".")
                    senderId == myId || recipientId == myId
                } else false
            } else true
        }
    }.flowOn(Dispatchers.IO).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _vaultSearchQuery = MutableStateFlow("")
    val vaultSearchQuery: StateFlow<String> = _vaultSearchQuery
    
    private val _vaultSortMode = MutableStateFlow(FileSortMode.TYPE)
    val vaultSortMode: StateFlow<FileSortMode> = _vaultSortMode

    private val _isRegexSearch = MutableStateFlow(false)
    val isRegexSearch: StateFlow<Boolean> = _isRegexSearch

    private val _commSubFilter = MutableStateFlow("All")
    val commSubFilter: StateFlow<String> = _commSubFilter

    private val _mediaSubFilter = MutableStateFlow("All")
    val mediaSubFilter: StateFlow<String> = _mediaSubFilter

    val filteredVaultFiles: StateFlow<List<File>> = combine(
        vaultFiles,
        _vaultSearchQuery,
        _vaultSortMode,
        _isRegexSearch,
        _vaultCategory,
        _commSubFilter,
        _mediaSubFilter
    ) { args ->
        val files = args[0] as List<File>
        val query = args[1] as String
        val sort = args[2] as FileSortMode
        val isRegex = args[3] as Boolean
        val category = args[4] as String?
        val commF = args[5] as String
        val mediaF = args[6] as String

        val labelComm = getApplication<Application>().getString(R.string.category_messages)
        val labelMedia = getApplication<Application>().getString(R.string.category_media)

        val filtered = files.filter { file ->
            val matchesCategory = when (category) {
                labelComm -> {
                    val isMsg = file.extension.lowercase() == "msg"
                    val isAck = file.extension.lowercase() == "ack"
                    if (!isMsg && !isAck) false
                    else {
                        val isReply = isMsg && file.name.split("_").size >= 4
                        val isDirectMsg = isMsg && !isReply
                        when (commF) {
                            "Messages" -> isDirectMsg
                            "Replies" -> isReply
                            "Acks" -> isAck
                            else -> true
                        }
                    }
                }
                labelMedia -> {
                    val ext = file.extension.lowercase()
                    val isMedia = !file.isDirectory && !isEtherMeshSystemFile(file)
                    if (!isMedia) false
                    else if (mediaF == "All") true 
                    else ext == mediaF.removePrefix(".")
                }
                else -> true
            }
            if (!matchesCategory) return@filter false

            if (query.isBlank()) true
            else {
                val queries = query.split(Regex("[,\\s]+")).filter { it.isNotBlank() }
                val (excludeQueries, includeQueries) = queries.partition { it.startsWith("-") }
                if (excludeQueries.any { file.extension.equals(it.removePrefix("-"), ignoreCase = true) }) return@filter false
                if (includeQueries.isEmpty()) true
                else if (isRegex) {
                    try { Regex(query, RegexOption.IGNORE_CASE).containsMatchIn(file.name) } catch (e: Exception) { file.name.contains(query, ignoreCase = true) }
                } else {
                    includeQueries.any { file.name.contains(it, ignoreCase = true) }
                }
            }
        }

        filtered.sortedWith { f1, f2 ->
            if (f1.isDirectory && !f2.isDirectory) -1
            else if (!f1.isDirectory && f2.isDirectory) 1
            else when (sort) {
                FileSortMode.TYPE -> {
                    val res = f1.extension.lowercase().compareTo(f2.extension.lowercase())
                    if (res != 0) res else f1.name.lowercase().compareTo(f2.name.lowercase())
                }
                FileSortMode.NAME_ASC -> f1.name.lowercase().compareTo(f2.name.lowercase())
                FileSortMode.NAME_DESC -> f2.name.lowercase().compareTo(f1.name.lowercase())
                FileSortMode.DATE_ASC -> f1.lastModified().compareTo(f2.lastModified())
                FileSortMode.DATE_DESC -> f2.lastModified().compareTo(f1.lastModified())
                FileSortMode.SIZE_ASC -> f1.length().compareTo(f2.length())
                FileSortMode.SIZE_DESC -> f2.length().compareTo(f1.length())
            }
        }
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val availableMediaExtensions: StateFlow<List<String>> = combine(
        vaultFiles,
        _vaultCategory
    ) { files, category ->
        val labelMedia = getApplication<Application>().getString(R.string.category_media)
        if (category != labelMedia) emptyList()
        else {
            files.filter { it.isFile && !isEtherMeshSystemFile(it) }
                .map { "." + it.extension.lowercase() }
                .distinct()
                .sorted()
        }
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun setVaultPath(path: File?) { _vaultCurrentPath.value = path }
    fun setVaultCategory(category: String?) { _vaultCategory.value = category }
    fun setShowSystemFiles(show: Boolean) { _showSystemFiles.value = show }
    fun setVaultSearchQuery(q: String) { _vaultSearchQuery.value = q }
    fun setVaultSortMode(m: FileSortMode) { _vaultSortMode.value = m }
    fun setVaultRegexSearch(b: Boolean) { _isRegexSearch.value = b }
    fun setVaultCommFilter(f: String) { _commSubFilter.value = f }
    fun setVaultMediaFilter(f: String) { _mediaSubFilter.value = f }

    private val _uiEvents = MutableLiveData<UiEvent?>(null)
    val uiEvents: LiveData<UiEvent?> = _uiEvents
    
    val isLocalUserBanned: StateFlow<Boolean> = repository.isLocalUserBanned

    sealed class UiEvent {
        object ShowMyId : UiEvent()
        object ScanQrCode : UiEvent()
        object ManageFriends : UiEvent()
        object OpenWebGui : UiEvent()
        object OpenChess : UiEvent()
        object EditProfile : UiEvent()
        data class DeviceDiscovered(val deviceId: String) : UiEvent()
    }

    data class DeepLinkAction(val path: String, val params: Map<String, String>)
    
    private val _pendingDeepLink = MutableStateFlow<DeepLinkAction?>(null)
    val pendingDeepLink = _pendingDeepLink.asStateFlow()

    fun handleDeepLink(androidUri: android.net.Uri) {
        if (androidUri.scheme != "linkthing") return
        val path = androidUri.host ?: ""
        val params = androidUri.queryParameterNames.associateWith { name ->
            androidUri.getQueryParameter(name) ?: ""
        }
        _pendingDeepLink.value = DeepLinkAction(path, params)
    }

    fun onDeepLinkHandled() {
        _pendingDeepLink.value = null
    }

    init {
        val lbm = LocalBroadcastManager.getInstance(application)
        lbm.registerReceiver(
            peerDiscoveredReceiver,
            IntentFilter(HotspotDiscoveryManager.ACTION_PEER_DISCOVERED)
        )
        lbm.registerReceiver(
            peerSyncReceiver,
            IntentFilter(Constants.ACTION_PEER_SYNC_STATE)
        )

        viewModelScope.launch(Dispatchers.IO) {
            UserProfile.migrateLegacyProfiles(repository.rootDir)
            val loadedProfile = UserProfile.load(prefsLocalDeviceId, prefsLocalDeviceId, repository.rootDir)
            _userProfile.value = loadedProfile
            publishLocalPresence(loadedProfile)
            repository.refreshPeerPresences()
            
            initializeCryptoKeys()

            // Periodic refresh for discovery and connection status
            launch {
                while (isActive) {
                    refreshFriends()
                    delay(30000) // Match the delay in Screen
                }
            }
        }

        viewModelScope.launch {
            repository.profilesVersion.collect {
                refreshFriends()
            }
        }

        // Auto-discovery from mesh beacons, Syncthing local discovery, and hotspot unicast probes
        viewModelScope.launch(Dispatchers.IO) {
            discoveredDevices.collect { discovered ->
                if (discovered.isNotEmpty()) {
                    val api = restApi
                    if (api != null && api.isConfigLoaded) {
                        val bannedIds = repository.bannedDeviceIds.value
                        val hotspotPeers = _hotspotDiscoveredPeers.value
                        discovered.forEach { id ->
                            if (id !in bannedIds) {
                                addFriendInternal(api, id, hotspotPeers[id])
                            }
                        }
                    }
                }
            }
        }
    }

    fun showMyId() { _uiEvents.value = UiEvent.ShowMyId }
    fun scanQrCode() { _uiEvents.value = UiEvent.ScanQrCode }
    fun manageFriends() { _uiEvents.value = UiEvent.ManageFriends }
    fun openWebGui() { _uiEvents.value = UiEvent.OpenWebGui }
    fun openChess() { _uiEvents.value = UiEvent.OpenChess }
    fun editProfile() { _uiEvents.value = UiEvent.EditProfile }

    fun setSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun getRootDir(): File = repository.rootDir

    var vaultViewMode: String
        get() = prefs?.getString(Constants.PREF_VAULT_VIEW_MODE, "LIST") ?: "LIST"
        set(value) {
            prefs?.edit()?.putString(Constants.PREF_VAULT_VIEW_MODE, value)?.apply()
        }

    fun addCalendarEvent(event: CalendarEvent) {
        viewModelScope.launch(Dispatchers.IO) {
            event.toFile(repository.rootDir)
            repository.refresh()
            forceSync()
        }
    }

    fun getCalendarEvents(): List<CalendarEvent> {
        val files = repository.rootDir.listFiles { _, name -> name.endsWith(".cal") } ?: emptyArray()
        return files.mapNotNull { CalendarEvent.fromFile(it) }.sortedBy { it.date }
    }

    fun shareChessGame(): File? {
        val id = prefsLocalDeviceId
        if (id.isBlank()) return null
        val timestamp = System.currentTimeMillis()
        val file = File(repository.rootDir, "${timestamp}_${id}.chess")
        try {
            file.writeText("rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1", Charsets.UTF_8)
            repository.refresh()
            return file
        } catch (e: Exception) { 
            Log.e("LinkThingVM", "Fail share chess", e)
            return null
        }
    }

    fun refreshFriends() {
        viewModelScope.launch(Dispatchers.IO) {
            val api = restApi ?: return@launch
            val bannedIds = repository.bannedDeviceIds.value
            
            if (api.isConfigLoaded) {
                // Ensure bootstrap nodes are always added
                val allDevicesPre = api.getDevices(true)
                val allDeviceIds = allDevicesPre.map { it.deviceID }
                Constants.LINKTHING_BOOTSTRAP_IDS.forEach { bootstrapId ->
                    if (bootstrapId !in allDeviceIds && bootstrapId != prefsLocalDeviceId) {
                        addFriendInternal(api, bootstrapId)
                    }
                }

                // Prime the cache with a single call for all devices
                api.getRemoteDeviceStatus("") 
                delay(500) // Small delay to let async Rest calls settle if they were needed

                val allDevices = api.getDevices(true)
                val others = allDevices.filter { it.deviceID != prefsLocalDeviceId && !bannedIds.contains(it.deviceID) }.map { device ->
                    val conn = api.getRemoteDeviceStatus(device.deviceID)
                    device.numConnections = if (conn.connected) 1 else 0
                    device
                }
                _friends.value = others
                _localDevice.value = allDevices.find { it.deviceID == prefsLocalDeviceId }

                // Sincronizza la macchina a stati di classificazione dei peer
                val connectedIds = others.filter { (it.numConnections ?: 0) > 0 }.map { it.deviceID }.toSet()
                repository.syncKnownPeers(others.map { it.deviceID }, connectedIds)
                repository.refreshPeerPresences()
                val folderStatus = api.getFolderStatus(Constants.LINKTHING_FOLDER_ID)?.key
                repository.onLocalFolderStateChanged(folderStatus?.state)
                others.forEach { device ->
                    val alreadySynced = api.isRemoteDeviceIndexSynced(device.deviceID, Constants.LINKTHING_FOLDER_ID)
                    if (alreadySynced) {
                        repository.onPeerIndexSyncSignal(device.deviceID, true)
                    } else if (device.deviceID in connectedIds &&
                        repository.getPeerRole(device.deviceID) == PeerRole.UNKNOWN) {
                        api.queryFolderCompletion(device.deviceID, Constants.LINKTHING_FOLDER_ID) { info ->
                            if (info != null) {
                                repository.onPeerIndexSyncSignal(device.deviceID, info.indexSynced)
                            }
                        }
                    }
                }
                
                // Fetch Syncthing local discovery
                api.getDiscoveredDevices { result ->
                    if (result != null) {
                        val discoveredIds = result.keys
                        _syncthingDiscoveredIds.value = discoveredIds
                        
                        val friendIds = others.map { it.deviceID }.toSet()
                        discoveredIds.forEach { id ->
                            if (id != prefsLocalDeviceId && id !in friendIds && id !in toastedDiscoveryIds) {
                                toastedDiscoveryIds.add(id)
                                viewModelScope.launch(Dispatchers.Main) {
                                    _uiEvents.value = UiEvent.DeviceDiscovered(id)
                                }
                            }
                        }
                    }
                }

                // Load profiles with new grammar
                val profiles = others.associate { it.deviceID to UserProfile.load(it.deviceID, prefsLocalDeviceId, repository.rootDir) }
                _friendProfiles.value = profiles
                val myProfile = UserProfile.load(prefsLocalDeviceId, prefsLocalDeviceId, repository.rootDir)
                _userProfile.value = myProfile
                publishLocalPresence(myProfile)

                // Load all multiple identities
                val allIdentities = (others.map { it.deviceID } + prefsLocalDeviceId).associateWith { 
                    UserProfile.loadAll(it, repository.rootDir)
                }
                _allProfiles.value = allIdentities

                val myPub = prefs.getString(Constants.PREF_DH_PUBLIC_KEY, null)
                repository.updateBeacons(others, myPub) // Announce our friends to the mesh + our public key fallback
                repository.refreshBeacons() // Update topology and beacon data
                
                var configChanged = false
                others.forEach { device ->
                    if (!device.autoAcceptFolders) {
                        device.autoAcceptFolders = true
                        api.updateDevice(device)
                        configChanged = true
                    }
                }
                val folder = api.getFolderByID(Constants.LINKTHING_FOLDER_ID)
                if (folder != null) {
                    others.forEach { device ->
                        if (folder.getDevice(device.deviceID) == null) {
                            folder.addDevice(device)
                            configChanged = true
                        }
                    }
                    if (configChanged) api.updateFolder(folder)
                }
                if (configChanged) api.sendConfig()
            }
        }
    }

    fun updateMyProfile(profile: UserProfile) {
        viewModelScope.launch(Dispatchers.IO) {
            val myId = prefsLocalDeviceId
            if (myId.isBlank()) return@launch
            // By default, assigning to myself
            UserProfile.save(profile.copy(deviceId = myId), myId, repository.rootDir)
            _userProfile.value = profile.copy(deviceId = myId)
            publishLocalPresence(profile.copy(deviceId = myId))
            refreshFriends()
        }
    }

    private fun publishLocalPresence(profile: UserProfile) {
        val app = getApplication<Application>()
        val versionName = try {
            app.packageManager.getPackageInfo(app.packageName, 0).versionName
        } catch (_: Exception) {
            null
        }
        val displayName = profile.getDisplayName().takeIf {
            it.isNotBlank() && it != profile.deviceId.take(8)
        } ?: (_localDevice.value?.name?.takeIf { it.isNotBlank() } ?: "")
        repository.publishLocalPresence(displayName = displayName, appVersion = versionName)
    }

    fun getPeerRole(deviceId: String): PeerRole = repository.getPeerRole(deviceId)

    fun updateFriendProfile(friendDeviceId: String, profile: UserProfile) {
        viewModelScope.launch(Dispatchers.IO) {
            // Disclosure from ME about THEM
            UserProfile.save(profile, prefsLocalDeviceId, repository.rootDir)
            refreshFriends()
        }
    }

    fun updateMyPhoto(photoFile: File) {
        viewModelScope.launch(Dispatchers.IO) {
            val timestamp = System.currentTimeMillis()
            val destFile = File(repository.rootDir, "${prefsLocalDeviceId}_${prefsLocalDeviceId}_$timestamp.jpg")
            
            // Clean up old photos for this device/discloser
            repository.rootDir.listFiles { _, name -> 
                name.startsWith("${prefsLocalDeviceId}_${prefsLocalDeviceId}") && 
                (name.endsWith(".jpg") || name.endsWith(".jpeg") || name.endsWith(".png") || name.endsWith(".webp"))
            }?.forEach { it.delete() }

            photoFile.copyTo(destFile, overwrite = true)
            photoFile.delete() // Clean up temp cropped file
            
            refreshFriends()
            
            // Clear cache for the new image path
            withContext(Dispatchers.Main) {
                android.widget.Toast.makeText(getApplication(), "Foto profilo aggiornata", android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun updateFriendPhoto(friendDeviceId: String, photoFile: File) {
        viewModelScope.launch(Dispatchers.IO) {
            val timestamp = System.currentTimeMillis()
            val destFile = File(repository.rootDir, "${friendDeviceId}_${prefsLocalDeviceId}_$timestamp.jpg")
            
            // Clean up old photos
            repository.rootDir.listFiles { _, name -> 
                name.startsWith("${friendDeviceId}_${prefsLocalDeviceId}") && 
                (name.endsWith(".jpg") || name.endsWith(".jpeg") || name.endsWith(".png") || name.endsWith(".webp"))
            }?.forEach { it.delete() }

            photoFile.copyTo(destFile, overwrite = true)
            photoFile.delete() // Clean up temp cropped file
            
            refreshFriends()

            withContext(Dispatchers.Main) {
                android.widget.Toast.makeText(getApplication(), "Foto caricata", android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun deleteIdentity(deviceId: String, discloserId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val isBootstrapper = Constants.isBootstrapId(prefsLocalDeviceId)
            if (isBootstrapper && deviceId != prefsLocalDeviceId) {
                // If bootstrapper deletes someone else, it's a ban
                // REQUIREMENT: A bootstrapper cannot ban another bootstrapper
                if (Constants.isBootstrapId(deviceId)) {
                    withContext(Dispatchers.Main) {
                        android.widget.Toast.makeText(getApplication(), "Impossibile bannare un altro bootstrapper", android.widget.Toast.LENGTH_LONG).show()
                    }
                    return@launch
                }

                val banFile = File(repository.rootDir, "$deviceId.ban")
                if (!banFile.exists()) {
                    try {
                        banFile.writeText("Banned by bootstrapper $prefsLocalDeviceId at ${System.currentTimeMillis()}")
                    } catch (e: Exception) {
                        Log.e("LinkThingVM", "Fail to create ban file", e)
                    }
                }
            } else if (isBootstrapper && deviceId == prefsLocalDeviceId) {
                // REQUIREMENT: A bootstrapper cannot auto-ban
                withContext(Dispatchers.Main) {
                    android.widget.Toast.makeText(getApplication(), "Un bootstrapper non può auto-bannarsi", android.widget.Toast.LENGTH_LONG).show()
                }
                return@launch
            }
            
            UserProfile.delete(deviceId, discloserId, repository.rootDir)
            refreshFriends()
            repository.refresh()
        }
    }

    fun getFriends(): List<Device> = _friends.value
    fun getLocalDeviceId(): String = prefsLocalDeviceId

    fun removeFriend(deviceId: String) {
        val api = restApi ?: return
        val folder = api.getFolderByID(Constants.LINKTHING_FOLDER_ID)
        if (folder != null) {
            folder.removeDevice(deviceId)
            configRouter.updateFolder(api, folder)
        }
        configRouter.removeDevice(api, deviceId)
        refreshFriends()
    }

    fun toggleDevicePause(deviceId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val api = restApi ?: return@launch
            val device = _friends.value.find { it.deviceID == deviceId } ?: return@launch
            device.paused = !device.paused
            configRouter.updateDevice(api, device)
            api.sendConfig()
            refreshFriends()
        }
    }

    fun addFriend(deviceId: String) {
        val api = restApi ?: return
        addFriendInternal(api, deviceId, _hotspotDiscoveredPeers.value[deviceId])
        refreshFriends()
    }

    private fun applyDiscoveredHotspotPeer(deviceId: String, directAddress: String) {
        val api = restApi ?: return
        if (!api.isConfigLoaded) return
        if (deviceId == prefsLocalDeviceId) return
        if (deviceId in repository.bannedDeviceIds.value) return
        if (lastAppliedHotspotAddresses[deviceId] == directAddress) return
        addFriendInternal(api, deviceId, directAddress)
        lastAppliedHotspotAddresses[deviceId] = directAddress
    }

    private fun addFriendInternal(api: RestApi, deviceId: String, directAddress: String? = null) {
        val currentDevices = api.getDevices(true)
        val existing = currentDevices.find { it.deviceID == deviceId }
        if (existing != null) {
            if (!directAddress.isNullOrBlank()) {
                val updatedAddresses = LinkedHashSet<String>()
                updatedAddresses.add(directAddress)
                existing.addresses?.forEach { addr ->
                    if (!addr.isNullOrBlank()) {
                        updatedAddresses.add(addr)
                    }
                }
                updatedAddresses.add("dynamic")
                if (existing.addresses == null || existing.addresses.toSet() != updatedAddresses) {
                    existing.addresses = updatedAddresses.toList()
                    configRouter.updateDevice(api, existing)
                }
                lastAppliedHotspotAddresses[deviceId] = directAddress
            }
            ensureFolderExists(api)
            return
        }

        val hasIntroducer = currentDevices.any { it.introducer }
        val device = Device()
        device.deviceID = deviceId
        device.name = if (Constants.isBootstrapId(deviceId)) "EtherMesh Bootstrapper" else "Amico (${deviceId.take(7)})"
        device.addresses = if (!directAddress.isNullOrBlank()) listOf(directAddress, "dynamic") else listOf("dynamic")
        device.autoAcceptFolders = true

        // Stabilize: Only one device should be the introducer in the mesh to avoid endless gossip loops
        device.introducer = !hasIntroducer

        configRouter.updateDevice(api, device)
        if (!directAddress.isNullOrBlank()) {
            lastAppliedHotspotAddresses[deviceId] = directAddress
        }
        ensureFolderExists(api)
    }

    fun clearUiEvent() { _uiEvents.value = null }

    private fun initializeCryptoKeys() {
        val storedPriv = prefs.getString(Constants.PREF_DH_PRIVATE_KEY, null)
        val storedPub = prefs.getString(Constants.PREF_DH_PUBLIC_KEY, null)

        if (storedPriv == null || storedPub == null) {
            val keyPair = CryptoUtils.generateKeyPair()
            val privStr = CryptoUtils.privateKeyToString(keyPair.private)
            val pubStr = CryptoUtils.publicKeyToString(keyPair.public)
            
            prefs.edit()
                .putString(Constants.PREF_DH_PRIVATE_KEY, privStr)
                .putString(Constants.PREF_DH_PUBLIC_KEY, pubStr)
                .apply()
            
            _privateKey.value = keyPair.private
            
            // Auto-update profile with public key
            val currentProfile = _userProfile.value
            if (currentProfile.publicKey != pubStr) {
                updateMyProfile(currentProfile.copy(publicKey = pubStr))
            }
        } else {
            try {
                _privateKey.value = CryptoUtils.stringToPrivateKey(storedPriv)
                
                // Ensure profile has public key
                val currentProfile = _userProfile.value
                if (currentProfile.publicKey != storedPub) {
                    updateMyProfile(currentProfile.copy(publicKey = storedPub))
                }
            } catch (e: Exception) {
                Log.e("LinkThingVM", "Error loading DH keys", e)
            }
        }
    }

    fun sendMail(recipientId: String, content: String) {
        if (repository.getPeerRole(recipientId) == PeerRole.INFRASTRUCTURE) {
            Log.d("LinkThingVM", "Blocked mail/invite to infrastructure node $recipientId")
            return
        }
        val myPriv = _privateKey.value ?: return
        val recipientProfile = _friendProfiles.value[recipientId]
        val recipientPubStr = recipientProfile?.publicKey
        
        if (recipientPubStr == null) {
            viewModelScope.launch(Dispatchers.Main) {
                android.widget.Toast.makeText(getApplication(), getApplication<Application>().getString(com.fmorea.syncthing.R.string.error_missing_public_key), android.widget.Toast.LENGTH_LONG).show()
            }
            // Auto-request the key when it's missing
            repository.requestPublicKey(recipientId)
            return
        }
        
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val recipientPub = CryptoUtils.stringToPublicKey(recipientPubStr)
                val sharedSecret = CryptoUtils.getSharedSecret(myPriv, recipientPub)
                val encryptedContent = CryptoUtils.encrypt(content, sharedSecret)
                
                repository.sendMail(recipientId, encryptedContent)
            } catch (e: Exception) {
                Log.e("LinkThingVM", "Error sending mail", e)
            }
        }
    }

    private var lastApiInstance: RestApi? = null

    fun updateSyncStatus(state: SyncthingService.State, completion: Int, api: RestApi?, explanation: String = "") {
        this.restApi = api
        if (state == SyncthingService.State.ACTIVE && api != null && api.isConfigLoaded()) {
            if (lastApiInstance != api) {
                lastApiInstance = api
                viewModelScope.launch(Dispatchers.IO) {
                    refreshFriends()
                    ensureFolderExists(api)
                    repository.refresh()
                }
            }
        } else if (state != SyncthingService.State.ACTIVE) {
            lastApiInstance = null
        }
        _syncStatus.value = when (state) {
            SyncthingService.State.ACTIVE -> {
                if (completion < 100 && completion >= 0) "Sincronizzazione in corso ($completion%)"
                else "Attivo"
            }
            SyncthingService.State.STARTING -> "Avvio di Syncthing..."
            SyncthingService.State.INIT -> "Inizializzazione..."
            SyncthingService.State.ERROR -> "Errore di sistema"
            SyncthingService.State.DISABLED -> {
                if (explanation.isNotBlank()) {
                    val reasonLabel = getApplication<Application>().getString(com.fmorea.syncthing.R.string.reason)
                    "$reasonLabel ${explanation.trim().replace("\n", " ")}"
                } else "Servizio Disattivato"
            }
            else -> "Offline"
        }
    }

    private fun ensureFolderExists(api: RestApi) {
        val folder = api.getFolderByID(Constants.LINKTHING_FOLDER_ID)
        val allConfiguredDevices = api.getDevices(false)
        val allNonLocalDevices = (allConfiguredDevices + getFriends()).distinctBy { it.deviceID }
        val rootDir = File(getApplication<Application>().filesDir, Constants.LINKTHING_DIR_NAME)
        if (!rootDir.exists()) rootDir.mkdirs()
        val marker = File(rootDir, ".stfolder")
        if (!marker.exists()) try { marker.mkdirs() } catch (e: Exception) {}
        if (folder == null) {
            val newFolder = Folder()
            newFolder.id = Constants.LINKTHING_FOLDER_ID
            newFolder.label = "LinkThing"
            newFolder.path = rootDir.absolutePath
            newFolder.type = Constants.FOLDER_TYPE_SEND_RECEIVE
            newFolder.fsWatcherEnabled = true
            newFolder.fsWatcherDelayS = 1.0f
            newFolder.rescanIntervalS = 60
            allNonLocalDevices.forEach { newFolder.addDevice(it) }
            configRouter.addFolder(api, newFolder)
        } else {
            var changed = false
            if (folder.path != rootDir.absolutePath) {
                folder.path = rootDir.absolutePath
                changed = true
            }
            allNonLocalDevices.forEach { friend ->
                if (folder.getDevice(friend.deviceID) == null) {
                    folder.addDevice(friend)
                    changed = true
                }
            }
            if (folder.rescanIntervalS != 60) { folder.rescanIntervalS = 60; changed = true }
            if (changed) configRouter.updateFolder(api, folder)
        }
    }

    fun requestPublicKey(peerId: String) {
        repository.requestPublicKey(peerId)
    }

    fun sendMessage(content: String, replyTo: LinkThingMessage? = null) { 
        if (content.isNotBlank()) repository.sendMessage(content, replyTo) 
    }
    fun sendAttachment(uri: android.net.Uri, recipientId: String? = null) { 
        repository.sendAttachment(uri, recipientId) 
    }
    fun sendAudio(file: File) { repository.saveAudioRecording(file) }
    fun deleteMessage(message: LinkThingMessage) { repository.deleteMessage(message) }
    fun deleteMessages(messages: List<LinkThingMessage>) { repository.deleteMessages(messages) }
    fun editMessage(message: LinkThingMessage, newContent: String) { if (newContent.isNotBlank()) repository.editMessage(message, newContent) }
    fun loadMoreMessages() { repository.loadMore() }
    
    fun findMessageForFile(file: File): LinkThingMessage? {
        val inCache = messages.value.find { it.isAttachment && it.file?.absolutePath == file.absolutePath }
        if (inCache != null) return inCache
        
        // If not in current visible messages, try to find it on disk manually
        return if (file.exists()) {
            LinkThingMessage.fromFile(file, prefsLocalDeviceId)
        } else null
    }

    fun forceSync() {
        viewModelScope.launch(Dispatchers.IO) {
            val api = restApi ?: return@launch
            if (api.isConfigLoaded) { api.rescanAll(); refreshFriends(); repository.refresh() }
        }
    }
    override fun onCleared() {
        super.onCleared()
        try {
            val lbm = LocalBroadcastManager.getInstance(getApplication())
            lbm.unregisterReceiver(peerDiscoveredReceiver)
            lbm.unregisterReceiver(peerSyncReceiver)
        } catch (_: Exception) {
        }
        repository.stop()
    }
}
