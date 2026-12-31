package com.fmorea.syncthing.syncthing

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.ui.platform.LocalContext
import android.content.Intent
import android.graphics.BitmapFactory
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import com.fmorea.syncthing.activities.SyncthingActivity
import com.fmorea.syncthing.model.Device
import com.fmorea.syncthing.service.SyncthingService
import com.fmorea.syncthing.theme.ApplicationTheme
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.fmorea.syncthing.fragments.DeviceIdDialogFragment
import com.fmorea.syncthing.activities.QRScannerActivity
import android.app.Activity
import android.text.TextUtils
import android.widget.Toast
import com.fmorea.syncthing.util.ConfigRouter

class NetworkManagementActivity : SyncthingActivity(), SyncthingService.OnServiceStateChangeListener {
    
    private lateinit var viewModel: LinkThingViewModel
    private var scannedDeviceId = mutableStateOf("")
    private val QR_SCAN_REQUEST_CODE = 403

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        
        viewModel = ViewModelProvider(this).get(LinkThingViewModel::class.java)
        
        observeViewModelEvents()
        
        setContent {
            ApplicationTheme {
                NetworkManagementScreen(
                    viewModel = viewModel,
                    scannedDeviceId = scannedDeviceId.value,
                    onBack = { finish() }
                )
            }
        }
    }

    private fun observeViewModelEvents() {
        viewModel.uiEvents.observe(this) { event ->
            if (event == null) return@observe

            when (event) {
                is LinkThingViewModel.UiEvent.ShowMyId -> showQrCodeDialog()
                is LinkThingViewModel.UiEvent.ScanQrCode -> {
                    startActivityForResult(QRScannerActivity.intent(this), QR_SCAN_REQUEST_CODE)
                }
                else -> {}
            }
            viewModel.clearUiEvent()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == QR_SCAN_REQUEST_CODE && resultCode == Activity.RESULT_OK && data != null) {
            val code = data.getStringExtra(QRScannerActivity.QR_RESULT_ARG)
            if (code != null) {
                scannedDeviceId.value = code
            }
        }
    }

    private fun showQrCodeDialog() {
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(this)
        val deviceId = prefs.getString(com.fmorea.syncthing.service.Constants.PREF_LOCAL_DEVICE_ID, "")
        if (TextUtils.isEmpty(deviceId)) {
            Toast.makeText(this, com.fmorea.syncthing.R.string.could_not_access_deviceid, Toast.LENGTH_SHORT).show()
            return
        }
      
        val config = ConfigRouter(this)
        val devices = config.getDevices(getApi(), true)
        var deviceName = ""

        for (d in devices) {
            if (d.deviceID == deviceId) {
                deviceName = d.displayName
                break
            }
        }

        DeviceIdDialogFragment.show(
                supportFragmentManager,
                deviceName.trim(),
                deviceId!!,
                true
        )
    }

    override fun onServiceConnected(name: android.content.ComponentName?, service: android.os.IBinder?) {
        super.onServiceConnected(name, service)
        val explanation = if (getService() != null) getService().getRunDecisionExplanation() else ""
        viewModel.updateSyncStatus(SyncthingService.State.ACTIVE, 100, getApi(), explanation)
        viewModel.refreshFriends()
    }

    override fun onServiceStateChange(currentState: SyncthingService.State) {
        val explanation = if (getService() != null) getService().getRunDecisionExplanation() else ""
        viewModel.updateSyncStatus(currentState, 100, getApi(), explanation)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NetworkManagementScreen(
    viewModel: LinkThingViewModel,
    scannedDeviceId: String = "",
    onBack: () -> Unit
) {
    val friends by viewModel.friends.collectAsState()
    val activePeers by viewModel.activePeers.collectAsState()
    val unknownPeers by viewModel.unknownPeers.collectAsState()
    val infrastructureNodes by viewModel.infrastructureNodes.collectAsState()
    val peerStatuses by viewModel.peerStatuses.collectAsState()
    val localDevice by viewModel.localDevice.collectAsState()
    val topology by viewModel.meshTopology.collectAsState()
    val discoveredIds by viewModel.discoveredDevices.collectAsState()
    val userProfile by viewModel.userProfile.collectAsState()
    val friendProfiles by viewModel.friendProfiles.collectAsState()
    val allProfiles by viewModel.allProfiles.collectAsState()
    var showInfrastructureSection by remember { mutableStateOf(false) }
    
    // Map of deviceId -> display name for the whole network
    val deviceNames = remember(friends, peerStatuses, localDevice, userProfile, friendProfiles) {
        val map = friends.associate { device ->
            val presenceName = peerStatuses[device.deviceID]?.presence?.displayName?.takeIf { it.isNotBlank() }
            val profileName = friendProfiles[device.deviceID]?.getDisplayName()?.takeIf { it != device.deviceID.take(8) }
            device.deviceID to (profileName ?: presenceName ?: device.getDisplayName())
        }.toMutableMap()
        localDevice?.let { map[it.deviceID] = userProfile.getDisplayName() }
        map
    }

    var showConfirmDelete by remember { mutableStateOf<String?>(null) }
    
    var showEditProfileDialog by remember { mutableStateOf(false) }
    var showAddFriendDialog by remember { mutableStateOf(false) }
    var viewingIdentitiesForDeviceId by remember { mutableStateOf<String?>(null) }
    var editingProfileForDeviceId by remember { mutableStateOf<String?>(null) }

    // Open dialog automatically if we have a scanned ID
    LaunchedEffect(scannedDeviceId) {
        if (scannedDeviceId.isNotBlank()) {
            showAddFriendDialog = true
        }
    }

    if (showEditProfileDialog) {
        EditProfileDialog(
            profile = userProfile,
            isMe = true,
            onDismiss = { showEditProfileDialog = false },
            onSave = { viewModel.updateMyProfile(it) },
            onPhotoSelected = { viewModel.updateMyPhoto(it) }
        )
    }

    if (editingProfileForDeviceId != null) {
        val targetId = editingProfileForDeviceId!!
        val profileToEdit = friendProfiles[targetId] ?: UserProfile(targetId)
        EditProfileDialog(
            profile = profileToEdit,
            isMe = false,
            onDismiss = { editingProfileForDeviceId = null },
            onSave = { viewModel.updateFriendProfile(targetId, it) },
            onPhotoSelected = { viewModel.updateFriendPhoto(targetId, it) }
        )
    }

    if (showAddFriendDialog) {
        AddFriendDialog(
            initialDeviceId = scannedDeviceId,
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

    if (showConfirmDelete != null) {
        AlertDialog(
            onDismissRequest = { showConfirmDelete = null },
            title = { Text("Rimuovi dal Network") },
            text = { Text("Sei sicuro di voler rimuovere questo dispositivo? Non potrai più scambiare messaggi con lui.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.removeFriend(showConfirmDelete!!)
                        showConfirmDelete = null
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                ) { Text("Rimuovi") }
            },
            dismissButton = {
                TextButton(onClick = { showConfirmDelete = null }) { Text("Annulla") }
            }
        )
    }

    if (viewingIdentitiesForDeviceId != null) {
        val targetDeviceId = viewingIdentitiesForDeviceId!!
        val profiles = allProfiles[targetDeviceId] ?: emptyList()
        AlertDialog(
            onDismissRequest = { viewingIdentitiesForDeviceId = null },
            title = { Text("Gestione Identità") },
            text = {
                LazyColumn {
                    items(profiles) { profile ->
                        val isOwner = profile.discloserId == targetDeviceId
                        val isVerifiedByMe = profile.discloserId == localDevice?.deviceID
                        
                        val identityType = when {
                            isOwner -> "Identità Autodeterminata"
                            isVerifiedByMe -> "Identità Verificata (da te)"
                            else -> "Identità Segnalata da: ${deviceNames[profile.discloserId] ?: profile.discloserId.take(8)}"
                        }

                        ListItem(
                            headlineContent = { 
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(profile.getDisplayName())
                                    if (isVerifiedByMe) {
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Icon(Icons.Default.Verified, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(16.dp))
                                    }
                                }
                            },
                            supportingContent = { Text(identityType) },
                            trailingContent = {
                                if (!isOwner) {
                                    IconButton(onClick = { viewModel.deleteIdentity(targetDeviceId, profile.discloserId) }) {
                                        Icon(Icons.Default.Delete, null, tint = MaterialTheme.colorScheme.error)
                                    }
                                }
                            }
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { viewingIdentitiesForDeviceId = null }) { Text("Chiudi") }
            }
        )
    }

    Scaffold(
        modifier = Modifier.navigationBarsPadding(),
        topBar = {
            TopAppBar(
                title = { Text("Network") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Indietro")
                    }
                },
                actions = {
                    IconButton(onClick = { showAddFriendDialog = true }) {
                        Icon(Icons.Default.PersonAdd, contentDescription = "Aggiungi Amico")
                    }
                    IconButton(onClick = { viewModel.showMyId() }) {
                        Icon(Icons.Default.QrCode, contentDescription = "Il Mio QR")
                    }
                    IconButton(onClick = { showEditProfileDialog = true }) {
                        Icon(Icons.Default.AccountCircle, contentDescription = "Modifica Profilo")
                    }
                    IconButton(onClick = { viewModel.refreshFriends() }) {
                        Icon(Icons.Default.Sync, contentDescription = "Aggiorna")
                    }
                }
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            item {
                SectionHeader("IL MIO PROFILO")
            }

            if (localDevice != null) {
                item {
                    DeviceItem(
                        device = localDevice!!,
                        isMe = true,
                        profile = userProfile,
                        myDeviceId = localDevice!!.deviceID,
                        allProfiles = allProfiles[localDevice!!.deviceID] ?: emptyList(),
                        introducedBy = null,
                        deviceNames = deviceNames,
                        onDelete = {},
                        onEditProfile = { showEditProfileDialog = true },
                        onViewIdentities = { viewingIdentitiesForDeviceId = localDevice!!.deviceID }
                    )
                }
            } else {
                item {
                    ListItem(headlineContent = { Text("Caricamento info profilo...") })
                }
            }

            item {
                SectionHeader("CONTATTI / PEER ATTIVI (${activePeers.size})")
            }

            if (activePeers.isEmpty()) {
                item {
                    Text(
                        "Nessun peer EtherMesh attivo rilevato.",
                        modifier = Modifier.padding(16.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                items(activePeers, key = { "active_${it.deviceID}" }) { device ->
                    DeviceItem(
                        device = device,
                        isMe = false,
                        profile = friendProfiles[device.deviceID],
                        myDeviceId = localDevice?.deviceID ?: "",
                        allProfiles = allProfiles[device.deviceID] ?: emptyList(),
                        introducedBy = topology[device.deviceID],
                        deviceNames = deviceNames,
                        onDelete = { showConfirmDelete = device.deviceID },
                        onEditProfile = { editingProfileForDeviceId = device.deviceID },
                        onViewIdentities = { viewingIdentitiesForDeviceId = device.deviceID },
                        onVerify = { viewModel.updateFriendProfile(device.deviceID, it) },
                        onTogglePause = { viewModel.toggleDevicePause(device.deviceID) }
                    )
                }
            }

            if (unknownPeers.isNotEmpty()) {
                item {
                    SectionHeader("IN VERIFICA (${unknownPeers.size})")
                }
                items(unknownPeers, key = { "unknown_${it.deviceID}" }) { device ->
                    UnknownPeerItem(
                        device = device,
                        onDelete = { showConfirmDelete = device.deviceID }
                    )
                }
            }

            if (infrastructureNodes.isNotEmpty()) {
                item {
                    val onlineInfraCount = infrastructureNodes.count { (it.numConnections ?: 0) > 0 }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { showInfrastructureSection = !showInfrastructureSection }
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "NODI INFRASTRUTTURA / RELAY (${infrastructureNodes.size})",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.outline
                            )
                            Text(
                                text = "Diagnostica rete • $onlineInfraCount online • Solo trasporto",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Icon(
                            imageVector = if (showInfrastructureSection) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.outline
                        )
                    }
                }
                if (showInfrastructureSection) {
                    items(infrastructureNodes, key = { "infra_${it.deviceID}" }) { device ->
                        InfrastructureNodeItem(
                            device = device,
                            introducedBy = topology[device.deviceID],
                            deviceNames = deviceNames,
                            onTogglePause = { viewModel.toggleDevicePause(device.deviceID) },
                            onDelete = { showConfirmDelete = device.deviceID }
                        )
                    }
                }
            }

            if (discoveredIds.isNotEmpty()) {
                item {
                    SectionHeader("DISPOSITIVI SCOPERTI (MESH)")
                }
                items(discoveredIds.toList()) { deviceId ->
                    DiscoveredDeviceItem(
                        deviceId = deviceId,
                        introducedBy = topology[deviceId],
                        deviceNames = deviceNames,
                        onAdd = { viewModel.addFriend(deviceId) }
                    )
                }
            }
            
            item {
                Spacer(modifier = Modifier.height(32.dp))
                Card(
                    modifier = Modifier.padding(16.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            "Info Network",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            "I peer con file di presenza (.linkthing/peers/<ID>.json) compaiono tra i contatti attivi. I nodi Syncthing standard senza dichiarazione sono usati solo come infrastruttura di trasporto e storage.",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            }
        }
    }
}
