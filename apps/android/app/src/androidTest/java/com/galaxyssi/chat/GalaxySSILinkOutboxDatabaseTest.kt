package com.galaxyssi.chat

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class GalaxySSILinkOutboxDatabaseTest {
    @Test fun messageBehindFullChunkLookaheadIsEligibleWithoutBypassingDependencies() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "mqtt_chunk_priority_${System.nanoTime()}.db"
        val now = System.currentTimeMillis()
        try {
            GalaxySSILinkOutboxDatabase(context, name).use { db ->
                repeat(52) {
                    db.insert(item(it, now).put("receipt_binding", "peer").put("payload_type", "input_attachment_chunk"))
                }
                assertFalse(db.canEnqueue("peer", false, "input_attachment_chunk"))
                assertTrue(db.canEnqueue("peer", false, "text"))
                db.insert(item(52, now).put("payload_type", "text")
                    .put("blocked_by_attachment_transfers", JSONArray().put("a".repeat(64))))
                db.insert(item(53, now).put("payload_type", "text").put("topic", "opaque-topic-0"))
                db.insert(item(54, now).put("payload_type", "desktop_tool_call_request"))
                val rows = db.retryCandidates(now, true, 6, 9, 4)
                val pending = GalaxySSILinkDeliveryStore.pendingFromArray(rows, now)
                assertEquals(listOf("message-53", "message-54", "message-0", "message-1"),
                    pending.take(4).map { it.messageId })
                assertEquals(34, pending.size)
            }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun capabilityBacklogCompactsWithoutTouchingMessagesAttachmentsOrOtherPairs() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "mqtt_capabilities_${System.nanoTime()}.db"
        val now = System.currentTimeMillis()
        fun declaration(index: Int, route: String = "a") = item(index, now).put("receipt_binding", route)
            .put("payload_type", "artifact_blob_capability").put("client_source_message_id", 0)
        try {
            GalaxySSILinkOutboxDatabase(context, name).use { db ->
                repeat(64) { db.insert(declaration(it)) }
                db.insert(declaration(64, "b"))
                db.insert(declaration(65).put("client_source_message_id", 123))
                db.insert(declaration(66).put("attachment_transfer_id", "f".repeat(64)))
                db.insert(declaration(67).put("attempts", 1))
                db.insert(declaration(68).put("blocked_by_attachment_transfers", JSONArray().put("f".repeat(64))))
                db.insert(declaration(69).put("receipt_binding", ""))
                db.insert(item(70, now).put("payload_type", "text").put("receipt_binding", "a"))
                assertFalse(db.canEnqueue("a", false))
                assertTrue(db.canEnqueue("a", true, "artifact_blob_capability"))
                assertFalse(db.canEnqueue("a", true, "text"))
            }
            GalaxySSILinkOutboxDatabase(context, name).use { db ->
                fun snapshot(): Map<String, String> {
                    val rows = db.readAll()
                    return (0 until rows.length()).associate { index ->
                        val row = rows.getJSONObject(index)
                        row.getString("message_id") to row.toString()
                    }
                }
                val original = snapshot().filterKeys { it.removePrefix("message-").toInt() in 63..70 }
                val redundant = db.redundantUnsentCapabilities()
                assertEquals(63, redundant.size)
                redundant.forEach(db::delete)
                assertEquals(8, db.count())
                val remaining = snapshot()
                original.forEach { (id, value) -> assertEquals(value, remaining[id]) }
                assertTrue(db.canEnqueue("a", false))
                assertTrue(db.redundantUnsentCapabilities().isEmpty())
                db.insert(declaration(71))
                assertEquals(listOf("message-63"), db.redundantUnsentCapabilities())
            }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun legacyUncorrelatedBacklogIsHeldWithoutDeletingRealMessagesOrAttachments() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "mqtt_hold_${System.nanoTime()}.db"
        val now = System.currentTimeMillis()
        try {
            GalaxySSILinkOutboxDatabase(context, name).use { db ->
                repeat(100) { db.insert(item(it, now - 86_400_000).put("client_source_message_id", 0)) }
                db.insert(item(100, now - 86_400_000).put("client_source_message_id", 911))
                db.insert(item(101, now - 86_400_000).put("client_source_message_id", 0)
                    .put("attachment_transfer_id", "a".repeat(64)))
                db.insert(item(102, now - 86_400_000).put("client_source_message_id", 0).put("payload_type", "text"))
                assertEquals(100, db.holdStaleUncorrelated(now))
                assertEquals(103, db.count())
                assertEquals(3, db.retryCandidates(now, true, 6, 9, 128).length())
                db.makePendingImmediatelyRetryable(now + 30_000)
                assertEquals(3, db.retryCandidates(now + 30_000, true, 6, 9, 128).length())
                assertEquals("held_unclassified", db.readAll().getJSONObject(0).getString("status"))
            }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun perPeerCapacityReservesControlSlotsAndDoesNotBlockAnotherPeer() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "mqtt_capacity_${System.nanoTime()}.db"
        val now = System.currentTimeMillis()
        try {
            GalaxySSILinkOutboxDatabase(context, name).use { db ->
                repeat(56) { db.insert(item(it, now).put("receipt_binding", "a")) }
                assertFalse(db.canEnqueue("a", false))
                assertTrue(db.canEnqueue("a", true))
                assertTrue(db.canEnqueue("b", false))
                repeat(8) { db.insert(item(it + 56, now).put("receipt_binding", "a")) }
                assertFalse(db.canEnqueue("a", true))
                db.delete("message-0")
                assertTrue(db.canEnqueue("a", true))
            }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun messageTrafficSurvivesDatabaseReopenAndRetrySelection() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "mqtt_traffic_${System.nanoTime()}.db"
        val now = System.currentTimeMillis()
        val kinds = MqttMultipathPolicy.Traffic.entries.map { it.name.lowercase(java.util.Locale.ROOT) }
        try {
            GalaxySSILinkOutboxDatabase(context, name).use { database ->
                kinds.forEachIndexed { index, kind ->
                    database.insert(item(index, now).put("transport_traffic", kind))
                }
            }
            GalaxySSILinkOutboxDatabase(context, name).use { database ->
                val pending = GalaxySSILinkDeliveryStore.pendingFromArray(database.retryCandidates(now, true, 6, 9, 16), now)
                    .associateBy { it.messageId }
                assertEquals(kinds.size, pending.size)
                kinds.forEachIndexed { index, kind ->
                    assertEquals(kind, pending.getValue("message-$index").transportTraffic)
                    assertEquals("encrypted-wire-$index", pending.getValue("message-$index").wirePayload)
                }
            }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun onlyExactReceiptBindingAndHashCanDeleteDurableOutboxRow() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "mqtt_receipt_${System.nanoTime()}.db"
        try {
            GalaxySSILinkOutboxDatabase(context, name).use { database ->
                database.insert(item(1, System.currentTimeMillis()).put("receipt_binding", "a".repeat(64))
                    .put("receipt_hash", "b".repeat(64)))
            }
            GalaxySSILinkOutboxDatabase(context, name).use { database ->
                assertTrue(database.deleteForVerifiedReceipt("message-1", "c".repeat(64), "b".repeat(64)) == null)
                assertTrue(database.deleteForVerifiedReceipt("message-1", "a".repeat(64), "c".repeat(64)) == null)
                assertTrue(database.deleteForVerifiedReceipt("message-other", "a".repeat(64), "b".repeat(64)) == null)
                assertTrue(database.contains("message-1"))
                assertTrue(database.deleteForVerifiedReceipt("message-1", "a".repeat(64), "b".repeat(64)) != null)
                assertFalse(database.contains("message-1"))
                assertTrue(database.deleteForVerifiedReceipt("message-1", "a".repeat(64), "b".repeat(64)) == null)
            }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun outboxWithoutProofCannotBeRemovedByNetworkReceipt() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "mqtt_receipt_absent_${System.nanoTime()}.db"
        try {
            GalaxySSILinkOutboxDatabase(context, name).use { database ->
                database.insert(item(1, System.currentTimeMillis()))
                assertTrue(database.deleteForVerifiedReceipt("message-1", "", "") == null)
                assertTrue(database.deleteForVerifiedReceipt("message-1", "a".repeat(64), "b".repeat(64)) == null)
                assertTrue(database.contains("message-1"))
            }
        } finally { context.deleteDatabase(name) }
    }
    @Test fun bulkWakeReadsIndexedScheduleInsteadOfStaleEncryptedRetryDate() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "mqtt_wake_${System.nanoTime()}.db"
        try {
            GalaxySSILinkOutboxDatabase(context, name).use { database ->
                val now = System.currentTimeMillis()
                database.insert(item(1, now).put("status", "publishing").put("next_attempt_at", now + 60_000))
                database.makePendingImmediatelyRetryable(now)
                val result = database.retryCandidates(now, true, 6, 9, 4)
                assertEquals(1, result.length())
                assertEquals(now, result.getJSONObject(0).getLong("next_attempt_at"))
                assertEquals("queued", result.getJSONObject(0).getString("status"))
                assertEquals(1, GalaxySSILinkDeliveryStore.pendingFromArray(result, now).size)
            }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun deferredOfflineRowsCannotStarveOlderDueRowsPastLookahead() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "mqtt_fair_${System.nanoTime()}.db"
        try {
            GalaxySSILinkOutboxDatabase(context, name).use { database ->
                val now = System.currentTimeMillis()
                repeat(40) { database.insert(item(it, now + it).put("next_attempt_at", now)) }
                repeat(32) { index -> database.update("message-$index") { it.put("next_attempt_at", now + 5_000) } }
                val result = database.retryCandidates(now + 6_000, true, 6, 9, 4)
                assertEquals("message-32", result.getJSONObject(0).getString("message_id"))
                assertEquals(0, result.getJSONObject(0).getInt("attempts"))
            }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun repeatedPathWakePreservesReceiptWindowAndUnsentWorkIsImmediate() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "mqtt_wake_backoff_${System.nanoTime()}.db"
        try {
            GalaxySSILinkOutboxDatabase(context, name).use { database ->
                val now = System.currentTimeMillis()
                database.insert(item(1, now).put("attempts", 4).put("next_attempt_at", now + 300_000))
                database.insert(item(2, now).put("next_attempt_at", now + 300_000))
                repeat(20) { database.makePendingImmediatelyRetryable(now + it * 500) }
                val early = database.retryCandidates(now + 10_000, true, 6, 9, 4)
                assertEquals(1, early.length())
                assertEquals("message-2", early.getJSONObject(0).getString("message_id"))
                assertEquals(1, database.retryCandidates(now + 30_000, true, 6, 9, 4).length())
                assertEquals(2, database.retryCandidates(now + 300_000, true, 6, 9, 4).length())
                assertTrue(database.contains("message-1"))
            }
        } finally { context.deleteDatabase(name) }
    }

    @Test
    fun indexedOutboxUpdatesOneRowWithoutRewritingTheQueue() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val databaseName = "galaxyssi_outbox_test_${System.nanoTime()}.db"
        val database = GalaxySSILinkOutboxDatabase(context, databaseName)
        try {
            val now = System.currentTimeMillis()
            repeat(1_000) { index ->
                assertTrue(database.insert(item(index, now + index)))
            }
            assertEquals(1_000, database.count())
            assertTrue(database.hasClientSourceMessageId(1_500L))
            assertFalse(database.hasClientSourceMessageId(9_999L))

            val startedAt = SystemClock.elapsedRealtimeNanos()
            repeat(1_000) { index ->
                assertTrue(database.update("message-$index") { value ->
                    value.put("attempts", value.optInt("attempts") + 1)
                    value.put("status", "publishing")
                })
            }
            val elapsedMillis = (SystemClock.elapsedRealtimeNanos() - startedAt) / 1_000_000L
            assertTrue("1,000 indexed updates took ${elapsedMillis}ms", elapsedMillis < 30_000L)

            val candidates = database.retryCandidates(
                nowMillis = now + 2_000L,
                allowValidatedNetworkMessages = true,
                maxAttempts = 6,
                attachmentMaxAttempts = 6,
                limit = 20
            )
            assertEquals(160, candidates.length())

            repeat(500) { index -> assertTrue(database.delete("message-$index") != null) }
            assertEquals(500, database.count())
        } finally {
            database.close()
            context.deleteDatabase(databaseName)
        }
    }

    @Test
    fun replaceAllPreservesEncryptedOutboxItems() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val databaseName = "galaxyssi_outbox_replace_test_${System.nanoTime()}.db"
        val database = GalaxySSILinkOutboxDatabase(context, databaseName)
        try {
            val now = System.currentTimeMillis()
            val expected = JSONArray().put(item(1, now)).put(item(2, now + 1L))
            database.replaceAll(expected)
            val restored = database.readAll()
            assertEquals(2, restored.length())
            assertEquals("encrypted-wire-1", restored.getJSONObject(0).getString("wire_payload"))
            assertEquals("encrypted-wire-2", restored.getJSONObject(1).getString("wire_payload"))
        } finally {
            database.close()
            context.deleteDatabase(databaseName)
        }
    }

    @Test
    fun deletesOnlyRequestedClientSourceMessagesAcrossSqlBatches() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val databaseName = "galaxyssi_outbox_batch_delete_test_${System.nanoTime()}.db"
        val database = GalaxySSILinkOutboxDatabase(context, databaseName)
        try {
            val now = System.currentTimeMillis()
            repeat(1_200) { index -> assertTrue(database.insert(item(index, now + index))) }
            val requested = (0 until 1_200 step 2).map { 1_000L + it }
            val deletedMessageIds = mutableSetOf<String>()
            val removed = database.deleteByClientSourceMessageIds(requested) { item ->
                deletedMessageIds += item.getString("message_id")
            }

            assertEquals(600, removed)
            assertEquals(600, deletedMessageIds.size)
            assertEquals(600, database.count())
            assertFalse(database.hasClientSourceMessageId(1_000L))
            assertTrue(database.hasClientSourceMessageId(1_001L))
            assertFalse(database.hasClientSourceMessageId(2_198L))
            assertTrue(database.hasClientSourceMessageId(2_199L))
        } finally {
            database.close()
            context.deleteDatabase(databaseName)
        }
    }

    @Test
    fun bulkDeleteReturnsWalStorageAfterQueueCleanup() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val databaseName = "galaxyssi_outbox_checkpoint_test_${System.nanoTime()}.db"
        val database = GalaxySSILinkOutboxDatabase(context, databaseName)
        try {
            val now = System.currentTimeMillis()
            repeat(1_200) { index -> assertTrue(database.insert(item(index, now + index))) }

            assertEquals(
                1_200,
                database.deleteByClientSourceMessageIds((1_000L until 2_200L).toList())
            )

            assertEquals(0, database.count())
            val wal = context.getDatabasePath("$databaseName-wal")
            assertTrue("Bulk cleanup retained ${wal.length()} WAL bytes", wal.length() <= 64 * 1024L)
        } finally {
            database.close()
            context.deleteDatabase(databaseName)
        }
    }

    @Test
    fun versionOneUpgradePreservesQueuedItems() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val databaseName = "galaxyssi_outbox_upgrade_test_${System.nanoTime()}.db"
        GalaxySSILinkOutboxDatabase(context, databaseName).use { database ->
            assertTrue(database.insert(item(7, System.currentTimeMillis())))
        }
        SQLiteDatabase.openDatabase(
            context.getDatabasePath(databaseName).absolutePath,
            null,
            SQLiteDatabase.OPEN_READWRITE
        ).use { database ->
              database.execSQL("DROP TABLE IF EXISTS row_storage_metadata")
              database.execSQL("DROP INDEX IF EXISTS outbox_route_capacity")
              database.execSQL("DROP INDEX IF EXISTS outbox_attachment_part")
              database.execSQL("ALTER TABLE outbox_messages DROP COLUMN attachment_chunk_index")
              database.execSQL("ALTER TABLE outbox_messages DROP COLUMN route_scope")
              database.execSQL("ALTER TABLE outbox_messages DROP COLUMN payload_type")
            database.execSQL("PRAGMA user_version = 1")
        }

        try {
            GalaxySSILinkOutboxDatabase(context, databaseName).use { upgraded ->
                assertEquals(1, upgraded.count())
                val restored = upgraded.readAll()
                assertEquals(1, restored.length())
                assertEquals("encrypted-wire-7", restored.getJSONObject(0).getString("wire_payload"))
            }
        } finally {
            context.deleteDatabase(databaseName)
        }
    }

    @Test
    fun versionThreeUpgradePreservesPendingCiphertext() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "galaxyssi_outbox_v3_test_${System.nanoTime()}.db"
        try {
            GalaxySSILinkOutboxDatabase(context, name).use { database ->
                assertTrue(database.insert(item(9, System.currentTimeMillis())
                    .put("receipt_binding", "pair")
                    .put("attachment_transfer_id", "transfer")
                    .put("payload_type", "input_attachment_chunk")))
            }
            SQLiteDatabase.openDatabase(context.getDatabasePath(name).absolutePath, null,
                SQLiteDatabase.OPEN_READWRITE).use { database ->
                database.execSQL("DROP INDEX outbox_attachment_part")
                database.execSQL("ALTER TABLE outbox_messages DROP COLUMN attachment_chunk_index")
                database.execSQL("PRAGMA user_version = 3")
            }
            GalaxySSILinkOutboxDatabase(context, name).use { upgraded ->
                assertEquals(1, upgraded.count())
                assertEquals("encrypted-wire-9", upgraded.readAll().getJSONObject(0).getString("wire_payload"))
                assertFalse(upgraded.hasAttachmentChunk("pair", "transfer", 0))
                assertTrue(upgraded.insert(item(10, System.currentTimeMillis())
                    .put("receipt_binding", "pair").put("attachment_transfer_id", "transfer")
                    .put("payload_type", "input_attachment_chunk").put("attachment_chunk_index", 0)))
                assertTrue(upgraded.hasAttachmentChunk("pair", "transfer", 0))
                assertEquals(2, upgraded.count())
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    private fun item(index: Int, createdAt: Long): JSONObject = JSONObject()
        .put("message_id", "message-$index")
        .put("topic", "opaque-topic-${index % 3}")
        .put("status", "queued")
        .put("attempts", 0)
        .put("requires_validated_network", false)
        .put("client_source_message_id", 1_000L + index)
        .put("contact_id", "contact-${index % 3}")
        .put("broker_ack_timeout_millis", 12_000L)
        .put("next_attempt_at", createdAt)
        .put("created_at", createdAt)
        .put("updated_at", createdAt)
        .put("wire_payload", "encrypted-wire-$index")
}
