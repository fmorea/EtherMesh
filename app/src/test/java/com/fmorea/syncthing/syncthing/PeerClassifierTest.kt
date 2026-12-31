package com.fmorea.syncthing.syncthing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class PeerClassifierTest {

    private val localId = "LOCALAA-BBBBBBB-CCCCCCC-DDDDDDD-EEEEEEE-FFFFFFF-GGGGGGG-HHHHHHH"
    private val vpsId = "VPSNODE-BBBBBBB-CCCCCCC-DDDDDDD-EEEEEEE-FFFFFFF-GGGGGGG-HHHHHHH"
    private val peerId = "PEERONE-BBBBBBB-CCCCCCC-DDDDDDD-EEEEEEE-FFFFFFF-GGGGGGG-HHHHHHH"

    @Test
    fun `new peer starts as UNKNOWN and stays UNKNOWN before warm-up completes`() {
        var now = 1_000L
        val classifier = PeerClassifier(warmUpGraceMs = 5_000L, clock = { now })

        classifier.registerPeers(listOf(vpsId), localId)
        assertEquals(PeerRole.UNKNOWN, classifier.getRole(vpsId))

        // Index sync not completed yet, even if lots of time passes
        now += 60_000L
        classifier.evaluatePending()
        assertEquals(PeerRole.UNKNOWN, classifier.getRole(vpsId))

        // Index sync completes, but warm-up grace window has NOT elapsed yet
        classifier.onIndexSyncSignal(vpsId, completed = true, localDeviceId = localId)
        assertEquals(PeerRole.UNKNOWN, classifier.getRole(vpsId))

        // Still inside grace window
        now += 4_999L
        assertFalse(classifier.evaluatePending())
        assertEquals(PeerRole.UNKNOWN, classifier.getRole(vpsId))

        // Local folder still syncing -> still UNKNOWN even past grace window
        now += 10L
        classifier.setLocalFolderState("syncing")
        assertFalse(classifier.evaluatePending())
        assertEquals(PeerRole.UNKNOWN, classifier.getRole(vpsId))

        // Local folder becomes idle after grace window -> transitions to INFRASTRUCTURE
        classifier.setLocalFolderState("idle")
        assertEquals(PeerRole.INFRASTRUCTURE, classifier.getRole(vpsId))
    }

    @Test
    fun `presence file promotes UNKNOWN and INFRASTRUCTURE instantly to ACTIVE_PEER`() {
        var now = 1_000L
        val classifier = PeerClassifier(warmUpGraceMs = 5_000L, clock = { now })

        // Case 1: UNKNOWN -> ACTIVE_PEER instantly
        classifier.registerPeers(listOf(peerId), localId)
        assertEquals(PeerRole.UNKNOWN, classifier.getRole(peerId))
        val peerPresence = PeerPresence(deviceId = peerId, displayName = "Alice", timestamp = now)
        assertTrue(classifier.onPresenceDetected(peerPresence, localId))
        assertEquals(PeerRole.ACTIVE_PEER, classifier.getRole(peerId))

        // Case 2: INFRASTRUCTURE -> ACTIVE_PEER instantly
        classifier.registerPeers(listOf(vpsId), localId)
        classifier.onIndexSyncSignal(vpsId, completed = true, localDeviceId = localId)
        now += 6_000L
        classifier.evaluatePending()
        assertEquals(PeerRole.INFRASTRUCTURE, classifier.getRole(vpsId))

        val vpsPresence = PeerPresence(deviceId = vpsId, displayName = "HomeNode", timestamp = now)
        assertTrue(classifier.onPresenceDetected(vpsPresence, localId))
        assertEquals(PeerRole.ACTIVE_PEER, classifier.getRole(vpsId))
        assertEquals("HomeNode", classifier.snapshot()[vpsId]?.presence?.displayName)
    }

    @Test
    fun `removing presence demotes according to sync status`() {
        var now = 1_000L
        val classifier = PeerClassifier(warmUpGraceMs = 5_000L, clock = { now })

        classifier.onPresenceDetected(PeerPresence(deviceId = peerId, displayName = "Bob", timestamp = now), localId)
        assertEquals(PeerRole.ACTIVE_PEER, classifier.getRole(peerId))
        classifier.onPresenceRemoved(peerId)
        assertEquals(PeerRole.UNKNOWN, classifier.getRole(peerId))

        classifier.onPresenceDetected(PeerPresence(deviceId = vpsId, displayName = "NAS", timestamp = now), localId)
        classifier.onIndexSyncSignal(vpsId, completed = true, localDeviceId = localId)
        now += 6_000L
        classifier.onPresenceRemoved(vpsId)
        assertEquals(PeerRole.INFRASTRUCTURE, classifier.getRole(vpsId))
    }

    @Test
    fun `writeIfChanged is idempotent and preserves immutability`() {
        val tempRoot = Files.createTempDirectory("ethermesh_presence_test").toFile()
        try {
            val peersDir = File(tempRoot, ".linkthing/peers")
            val first = PeerPresence(
                deviceId = localId,
                displayName = "Mario",
                timestamp = 100L,
                capabilities = listOf("chat", "vault"),
                appVersion = "1.0.0"
            )
            assertTrue(PeerPresence.writeIfChanged(peersDir, first))

            // Same semantic metadata with a newer timestamp must NOT rewrite the file
            val duplicate = first.copy(timestamp = 999L)
            assertFalse(PeerPresence.writeIfChanged(peersDir, duplicate))

            val readBack = PeerPresence.readFromFile(PeerPresence.fileForDevice(peersDir, localId), localId)
            assertNotNull(readBack)
            assertEquals(100L, readBack?.timestamp)
            assertEquals("Mario", readBack?.displayName)

            // Changed display name DOES update the file
            val renamed = first.copy(displayName = "Mario Rossi", timestamp = 200L)
            assertTrue(PeerPresence.writeIfChanged(peersDir, renamed))
            val readRenamed = PeerPresence.readFromFile(PeerPresence.fileForDevice(peersDir, localId), localId)
            assertEquals("Mario Rossi", readRenamed?.displayName)
            assertEquals(200L, readRenamed?.timestamp)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `readFromFile rejects spoofed deviceId and invalid filenames`() {
        val tempRoot = Files.createTempDirectory("ethermesh_spoof_test").toFile()
        try {
            val peersDir = File(tempRoot, ".linkthing/peers").apply { mkdirs() }
            val spoofedFile = File(peersDir, "$vpsId.json")
            spoofedFile.writeText(
                """{"schemaVersion":1,"deviceId":"$peerId","displayName":"Fake","timestamp":1}"""
            )
            assertNull(PeerPresence.readFromFile(spoofedFile, vpsId))
            assertTrue(PeerPresence.scanAll(peersDir).isEmpty())

            assertFalse(PeerPresence.isValidPresenceFileName(".syncthing.$peerId.json.tmp"))
            assertFalse(PeerPresence.isValidPresenceFileName("$peerId.sync-conflict-20261231.json"))
            assertFalse(PeerPresence.isValidPresenceFileName(".$peerId.json"))
            assertTrue(PeerPresence.isValidPresenceFileName("$peerId.json"))
        } finally {
            tempRoot.deleteRecursively()
        }
    }
}
