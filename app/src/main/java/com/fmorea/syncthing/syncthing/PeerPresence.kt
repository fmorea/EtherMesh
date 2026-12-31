package com.fmorea.syncthing.syncthing

import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Classificazione architetturale dei nodi rilevati da Syncthing.
 * Principio: "Chi non si dichiara è Infrastruttura".
 */
enum class PeerRole {
    /** Appena connesso o in attesa del completamento della prima sincronizzazione dell'indice. */
    UNKNOWN,

    /** Sincronizzazione iniziale completata e nessun file di presenza presente: nodo trasporto/storage. */
    INFRASTRUCTURE,

    /** File .linkthing/peers/<DEVICE_ID>.json presente e valido: peer EtherMesh attivo. */
    ACTIVE_PEER
}

/**
 * Schema JSON minimale, leggero ed estensibile per il file di presenza immutabile
 * `.linkthing/peers/<DEVICE_ID>.json`.
 * Ogni nodo scrive esclusivamente il proprio file per evitare conflitti di scrittura.
 */
data class PeerPresence(
    @SerializedName("schemaVersion")
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    @SerializedName("deviceId")
    val deviceId: String = "",
    @SerializedName("displayName")
    val displayName: String = "",
    @SerializedName("timestamp")
    val timestamp: Long = 0L,
    @SerializedName("capabilities")
    val capabilities: List<String> = DEFAULT_CAPABILITIES,
    @SerializedName("appVersion")
    val appVersion: String? = null,
    @SerializedName("ext")
    val extensions: Map<String, String> = emptyMap()
) {
    /**
     * Verifica se i campi semantici coincidono, evitando riscritture inutili del file
     * (preserva immutabilità, timestamp originale e riduce il traffico di sync).
     */
    fun hasSameIdentityMetadata(other: PeerPresence): Boolean {
        return schemaVersion == other.schemaVersion &&
            deviceId.equals(other.deviceId, ignoreCase = true) &&
            displayName == other.displayName &&
            capabilities.toSet() == other.capabilities.toSet() &&
            appVersion == other.appVersion &&
            extensions == other.extensions
    }

    fun supports(capability: String): Boolean {
        return capabilities.any { it.equals(capability, ignoreCase = true) }
    }

    companion object {
        const val CURRENT_SCHEMA_VERSION = 1
        val DEFAULT_CAPABILITIES = listOf("chat", "mail", "vault", "calendar", "chess")

        private val gson = Gson()

        fun isValidPresenceFileName(fileName: String): Boolean {
            if (!fileName.endsWith(".json")) return false
            if (fileName.startsWith(".")) return false
            if (fileName.contains(".syncthing.")) return false
            if (fileName.contains(".sync-conflict-")) return false
            val baseName = fileName.removeSuffix(".json")
            return baseName.isNotBlank() && !baseName.contains(File.separatorChar)
        }

        fun deviceIdFromFileName(fileName: String): String? {
            if (!isValidPresenceFileName(fileName)) return null
            return fileName.removeSuffix(".json").ifBlank { null }
        }

        fun fileForDevice(peersDir: File, deviceId: String): File {
            return File(peersDir, "$deviceId.json")
        }

        /**
         * Legge e valida il file di presenza per [expectedDeviceId].
         * Scarta file malformati o con deviceId non corrispondente al nome file.
         */
        fun readFromFile(file: File, expectedDeviceId: String? = null): PeerPresence? {
            if (!file.isFile || !isValidPresenceFileName(file.name)) return null
            val idFromName = deviceIdFromFileName(file.name) ?: return null
            if (expectedDeviceId != null && !idFromName.equals(expectedDeviceId, ignoreCase = true)) {
                return null
            }
            return try {
                val content = file.readText(Charsets.UTF_8)
                val parsed = gson.fromJson(content, PeerPresence::class.java) ?: return null
                if (parsed.schemaVersion < 1 || parsed.deviceId.isBlank()) return null
                if (!parsed.deviceId.equals(idFromName, ignoreCase = true)) return null
                @Suppress("USELESS_ELVIS")
                parsed.copy(
                    capabilities = parsed.capabilities ?: emptyList(),
                    extensions = parsed.extensions ?: emptyMap()
                )
            } catch (_: Exception) {
                null
            }
        }

        /**
         * Scrive atomicamente il file di presenza del nodo locale solo se assente o se
         * i metadati identitari/capacità sono effettivamente cambiati.
         *
         * @return true se il file è stato scritto/aggiornato, false se già immutato o errore.
         */
        fun writeIfChanged(peersDir: File, presence: PeerPresence): Boolean {
            if (presence.deviceId.isBlank()) return false
            if (!peersDir.exists() && !peersDir.mkdirs()) return false

            val targetFile = fileForDevice(peersDir, presence.deviceId)
            val existing = readFromFile(targetFile, presence.deviceId)
            if (existing != null && existing.hasSameIdentityMetadata(presence)) {
                return false
            }

            // Scrive in un file nascosto temporaneo nella stessa directory padre (.linkthing)
            // così Syncthing e FileObserver non lo interpretano come file di presenza parziale.
            val stagingDir = peersDir.parentFile ?: peersDir
            val tempFile = File(stagingDir, ".${presence.deviceId}.presence.tmp")
            return try {
                val normalized = presence.copy(
                    timestamp = if (presence.timestamp > 0L) presence.timestamp else System.currentTimeMillis()
                )
                tempFile.writeText(gson.toJson(normalized), Charsets.UTF_8)
                if (!tempFile.renameTo(targetFile)) {
                    tempFile.copyTo(targetFile, overwrite = true)
                    tempFile.delete()
                }
                true
            } catch (_: Exception) {
                tempFile.delete()
                false
            }
        }

        fun scanAll(peersDir: File): Map<String, PeerPresence> {
            val files = peersDir.listFiles { _, name -> isValidPresenceFileName(name) }
                ?: return emptyMap()
            val result = mutableMapOf<String, PeerPresence>()
            files.forEach { file ->
                val presence = readFromFile(file)
                if (presence != null) {
                    result[presence.deviceId] = presence
                }
            }
            return result
        }
    }
}

/**
 * Snapshot immutabile dello stato di classificazione di un peer remoto.
 */
data class PeerStatus(
    val deviceId: String,
    val role: PeerRole,
    val presence: PeerPresence? = null,
    val connected: Boolean = false,
    val initialIndexSynced: Boolean = false,
    val warmUpStartedAt: Long = 0L,
    val lastUpdatedAt: Long = 0L
)

/**
 * Macchina a stati deterministica per la classificazione dei peer remoti.
 *
 * Regole:
 * 1. Presenza JSON valida trovata -> promozione istantanea a [PeerRole.ACTIVE_PEER]
 *    sia da [PeerRole.UNKNOWN] sia da [PeerRole.INFRASTRUCTURE].
 * 2. Nuovo peer senza file di presenza -> resta [PeerRole.UNKNOWN] finché:
 *    - la prima sincronizzazione dell'indice con quel peer non è confermata, E
 *    - la cartella locale ha terminato il pull/scan iniziale (o non ha byte mancanti), E
 *    - la finestra di warm-up ([warmUpGraceMs]) è trascorsa (evita falsi positivi durante il sync).
 * 3. Dopo il warm-up senza file di presenza -> transizione a [PeerRole.INFRASTRUCTURE].
 */
class PeerClassifier(
    private val warmUpGraceMs: Long = DEFAULT_WARM_UP_GRACE_MS,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    private data class MutablePeerState(
        var role: PeerRole = PeerRole.UNKNOWN,
        var presence: PeerPresence? = null,
        var connected: Boolean = false,
        var initialIndexSynced: Boolean = false,
        var indexSyncedAt: Long? = null,
        var warmUpStartedAt: Long = 0L,
        var lastUpdatedAt: Long = 0L
    ) {
        fun toSnapshot(deviceId: String): PeerStatus = PeerStatus(
            deviceId = deviceId,
            role = role,
            presence = presence,
            connected = connected,
            initialIndexSynced = initialIndexSynced,
            warmUpStartedAt = warmUpStartedAt,
            lastUpdatedAt = lastUpdatedAt
        )
    }

    private val lock = Any()
    private val states = ConcurrentHashMap<String, MutablePeerState>()

    @Volatile
    private var localFolderIdle: Boolean = true

    fun registerPeers(deviceIds: Collection<String>, localDeviceId: String = ""): Boolean =
        synchronized(lock) {
            val now = clock()
            var changed = false
            deviceIds.forEach { id ->
                if (id.isBlank() || id == localDeviceId) return@forEach
                if (!states.containsKey(id)) {
                    states[id] = MutablePeerState(
                        role = PeerRole.UNKNOWN,
                        warmUpStartedAt = now,
                        lastUpdatedAt = now
                    )
                    changed = true
                }
            }
            changed
        }

    fun retainOnly(deviceIds: Set<String>): Boolean = synchronized(lock) {
        val before = states.size
        states.keys.retainAll(deviceIds)
        states.size != before
    }

    fun setLocalFolderState(state: String?): Boolean = synchronized(lock) {
        val normalized = state?.lowercase() ?: ""
        val isIdle = normalized.isBlank() ||
            (!normalized.contains("sync") && !normalized.contains("scan"))
        val changed = (isIdle != localFolderIdle)
        localFolderIdle = isIdle
        if (isIdle) {
            return evaluatePendingLocked(clock()) || changed
        }
        return changed
    }

    fun setPeerConnected(deviceId: String, connected: Boolean, localDeviceId: String = ""): Boolean =
        synchronized(lock) {
            if (deviceId.isBlank() || deviceId == localDeviceId) return false
            val now = clock()
            val entry = getOrCreateLocked(deviceId, now)
            if (entry.connected == connected) return false
            entry.connected = connected
            entry.lastUpdatedAt = now
            return true
        }

    /**
     * Segnala il completamento (o avanzamento) della sincronizzazione dell'indice
     * della cartella LinkThing per [deviceId].
     */
    fun onIndexSyncSignal(
        deviceId: String,
        completed: Boolean,
        localDeviceId: String = ""
    ): Boolean = synchronized(lock) {
        if (deviceId.isBlank() || deviceId == localDeviceId) return false
        val now = clock()
        val entry = getOrCreateLocked(deviceId, now)
        var changed = false

        if (completed && !entry.initialIndexSynced) {
            entry.initialIndexSynced = true
            entry.indexSyncedAt = now
            entry.lastUpdatedAt = now
            changed = true
        }
        if (evaluateEntryLocked(entry, now)) {
            changed = true
        }
        return changed
    }

    /**
     * Promuove istantaneamente il peer a [PeerRole.ACTIVE_PEER] appena appare un file valido.
     */
    fun onPresenceDetected(presence: PeerPresence, localDeviceId: String = ""): Boolean =
        synchronized(lock) {
            val id = presence.deviceId
            if (id.isBlank() || id == localDeviceId) return false
            val now = clock()
            val entry = getOrCreateLocked(id, now)
            val changed = entry.role != PeerRole.ACTIVE_PEER || entry.presence != presence
            entry.role = PeerRole.ACTIVE_PEER
            entry.presence = presence
            entry.lastUpdatedAt = now
            return changed
        }

    /**
     * Gestisce la rimozione esplicita del file di presenza per [deviceId].
     */
    fun onPresenceRemoved(deviceId: String): Boolean = synchronized(lock) {
        val entry = states[deviceId] ?: return false
        if (entry.presence == null && entry.role != PeerRole.ACTIVE_PEER) return false
        val now = clock()
        entry.presence = null
        entry.role = if (canClassifyAsInfrastructureLocked(entry, now)) {
            PeerRole.INFRASTRUCTURE
        } else {
            PeerRole.UNKNOWN
        }
        entry.lastUpdatedAt = now
        return true
    }

    /**
     * Riconcilia tutti i file di presenza presenti su disco con lo stato in memoria.
     */
    fun reconcilePresences(
        presencesOnDisk: Map<String, PeerPresence>,
        localDeviceId: String = ""
    ): Boolean = synchronized(lock) {
        val now = clock()
        var changed = false

        presencesOnDisk.forEach { (id, presence) ->
            if (id.isBlank() || id == localDeviceId) return@forEach
            val entry = getOrCreateLocked(id, now)
            if (entry.role != PeerRole.ACTIVE_PEER || entry.presence != presence) {
                entry.role = PeerRole.ACTIVE_PEER
                entry.presence = presence
                entry.lastUpdatedAt = now
                changed = true
            }
        }

        states.forEach { (id, entry) ->
            if (entry.role == PeerRole.ACTIVE_PEER && !presencesOnDisk.containsKey(id)) {
                entry.presence = null
                entry.role = if (canClassifyAsInfrastructureLocked(entry, now)) {
                    PeerRole.INFRASTRUCTURE
                } else {
                    PeerRole.UNKNOWN
                }
                entry.lastUpdatedAt = now
                changed = true
            }
        }

        if (evaluatePendingLocked(now)) {
            changed = true
        }
        return changed
    }

    /**
     * Rivaluta i peer ancora in [PeerRole.UNKNOWN] la cui finestra di warm-up è scaduta.
     */
    fun evaluatePending(): Boolean = synchronized(lock) {
        evaluatePendingLocked(clock())
    }

    /**
     * Restituisce i millisecondi mancanti prima della prossima scadenza di warm-up,
     * oppure null se nessun peer ha un timer pendente.
     */
    fun nextWarmUpCheckDelayMs(): Long? = synchronized(lock) {
        val now = clock()
        var minDelay: Long? = null
        states.values.forEach { entry ->
            if (entry.role == PeerRole.UNKNOWN && entry.initialIndexSynced) {
                val syncedAt = entry.indexSyncedAt ?: now
                val remaining = (syncedAt + warmUpGraceMs) - now
                val clamped = remaining.coerceAtLeast(0L)
                val currentMin = minDelay
                if (currentMin == null || clamped < currentMin) {
                    minDelay = clamped
                }
            }
        }
        minDelay
    }

    fun getRole(deviceId: String): PeerRole = synchronized(lock) {
        states[deviceId]?.role ?: PeerRole.UNKNOWN
    }

    fun snapshot(): Map<String, PeerStatus> = synchronized(lock) {
        states.mapValues { (id, entry) -> entry.toSnapshot(id) }
    }

    private fun getOrCreateLocked(deviceId: String, now: Long): MutablePeerState {
        return states.getOrPut(deviceId) {
            MutablePeerState(
                role = PeerRole.UNKNOWN,
                warmUpStartedAt = now,
                lastUpdatedAt = now
            )
        }
    }

    private fun evaluatePendingLocked(now: Long): Boolean {
        var changed = false
        states.values.forEach { entry ->
            if (evaluateEntryLocked(entry, now)) {
                changed = true
            }
        }
        return changed
    }

    private fun evaluateEntryLocked(entry: MutablePeerState, now: Long): Boolean {
        if (entry.role != PeerRole.UNKNOWN) return false
        if (canClassifyAsInfrastructureLocked(entry, now)) {
            entry.role = PeerRole.INFRASTRUCTURE
            entry.lastUpdatedAt = now
            return true
        }
        return false
    }

    private fun canClassifyAsInfrastructureLocked(entry: MutablePeerState, now: Long): Boolean {
        if (entry.presence != null) return false
        if (!entry.initialIndexSynced) return false
        if (!localFolderIdle) return false
        val syncedAt = entry.indexSyncedAt ?: return false
        return (now - syncedAt) >= warmUpGraceMs
    }

    companion object {
        const val DEFAULT_WARM_UP_GRACE_MS = 5_000L
    }
}
