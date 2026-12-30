package com.metrolist.shared.deviceconnect

import com.metrolist.shared.db.HistorySyncBatch
import com.metrolist.shared.db.MusicDatabase
import com.metrolist.shared.db.exportHistorySyncBatch
import com.metrolist.shared.db.exportHistorySyncRecords
import com.metrolist.shared.db.mergeHistorySyncBatch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlin.concurrent.Volatile

internal const val HISTORY_SYNC_VERSION = 1
private const val HISTORY_SYNC_BATCH_SIZE = 200
private const val HISTORY_SYNC_REPLY_TIMEOUT_MS = 60_000L

@Serializable
internal enum class HistorySyncMessageType { PULL, PAGE, PUSH, SAVED, ERROR }

@Serializable
internal data class HistorySyncMessage(
    val requestId: String,
    val type: HistorySyncMessageType,
    val cursor: String? = null,
    val batch: HistorySyncBatch? = null,
) {
    fun validate() {
        require(requestId.length == 24 && requestId.fromBase64().size == 16)
        require(requestId.fromBase64().toBase64() == requestId)
        require(cursor == null || cursor.length <= 128)
        require((type == HistorySyncMessageType.PAGE || type == HistorySyncMessageType.PUSH) == (batch != null))
        require(type == HistorySyncMessageType.PULL || cursor == null)
        require(batch == null || batch.records.size <= HISTORY_SYNC_BATCH_SIZE)
    }
}

@Serializable
internal data class HistoryChunkPayload(
    val chunk: PlaybackChunkPayload,
)

/**
 * Each page is acknowledged after its database transaction, so a retry is safe.
 *
 * The first exchange of a connection reads the peer's whole history. Later automatic ones only push records the peer
 * does not have yet, because the peer pushes its own changes the same way.
 */
internal class DeviceConnectHistoryExchange(
    private val database: () -> MusicDatabase?,
    private val isAuthorized: suspend () -> Boolean,
    private val send: suspend (HistorySyncMessage) -> Boolean,
) {
    private val syncMutex = Mutex()
    private val responseMutex = Mutex()
    private var pending: Pair<String, CompletableDeferred<HistorySyncMessage>>? = null
    private var closed = false

    // Record ids the peer has, with whether it knows them as deleted.
    private val peerMutex = Mutex()
    private val peerRecords = mutableMapOf<String, Boolean>()

    @Volatile private var pulled = false

    /** True when [synchronize] would exchange something without a [synchronize] `full` request. */
    suspend fun hasChanges(): Boolean = !pulled || database()?.let { pendingSyncIds(it).isNotEmpty() } == true

    /** Set [full] to read the peer's whole history again instead of only sending what it is missing. */
    suspend fun synchronize(full: Boolean = false): Boolean =
        syncMutex.withLock {
            if (closed || !isAuthorized()) return@withLock false
            try {
                val db = checkNotNull(database())
                if (full || !pulled) pull(db)
                for (syncIds in pendingSyncIds(db).chunked(HISTORY_SYNC_BATCH_SIZE)) {
                    val batch = db.exportHistorySyncRecords(syncIds)
                    val response = request(HistorySyncMessageType.PUSH, batch = batch)
                    check(response.type == HistorySyncMessageType.SAVED)
                    rememberPeerRecords(batch)
                }
                true
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                false
            }
        }

    private suspend fun pull(db: MusicDatabase) {
        pulled = false
        peerMutex.withLock { peerRecords.clear() }
        var cursor: String? = null
        do {
            val response = request(HistorySyncMessageType.PULL, cursor = cursor)
            check(response.type == HistorySyncMessageType.PAGE)
            val batch = checkNotNull(response.batch)
            db.mergeHistorySyncBatch(batch)
            rememberPeerRecords(batch)
            check(batch.nextCursor == null || cursor == null || batch.nextCursor > cursor)
            cursor = batch.nextCursor
        } while (cursor != null)
        pulled = true
    }

    private suspend fun pendingSyncIds(db: MusicDatabase): List<String> {
        val identities = db.dao().allHistorySyncIdentities()
        return peerMutex.withLock {
            identities.filter { peerRecords[it.syncId].let { deleted -> deleted == null || (it.deleted && !deleted) } }.map { it.syncId }
        }
    }

    private suspend fun rememberPeerRecords(batch: HistorySyncBatch) =
        peerMutex.withLock {
            // Deletions are permanent, so an older copy of the record never replaces one.
            batch.records.forEach { peerRecords[it.syncId] = it.deleted || peerRecords[it.syncId] == true }
        }

    private suspend fun request(
        type: HistorySyncMessageType,
        cursor: String? = null,
        batch: HistorySyncBatch? = null,
    ): HistorySyncMessage {
        check(isAuthorized())
        val id = DeviceCrypto.secureRandomBytes(16).toBase64()
        val reply = CompletableDeferred<HistorySyncMessage>()
        responseMutex.withLock {
            check(!closed && pending == null)
            pending = id to reply
        }
        try {
            check(send(HistorySyncMessage(id, type, cursor, batch)))
            return withTimeout(HISTORY_SYNC_REPLY_TIMEOUT_MS) { reply.await() }
        } finally {
            responseMutex.withLock {
                if (pending?.second === reply) pending = null
            }
        }
    }

    suspend fun receive(message: HistorySyncMessage) {
        message.validate()
        check(!closed && isAuthorized())
        when (message.type) {
            HistorySyncMessageType.PULL -> {
                respond(message) {
                    val batch = checkNotNull(database()).exportHistorySyncBatch(message.cursor, HISTORY_SYNC_BATCH_SIZE)
                    // A peer that fails to save this page asks for the whole history again.
                    rememberPeerRecords(batch)
                    HistorySyncMessage(message.requestId, HistorySyncMessageType.PAGE, batch = batch)
                }
            }

            HistorySyncMessageType.PUSH -> {
                respond(message) {
                    val batch = checkNotNull(message.batch)
                    checkNotNull(database()).mergeHistorySyncBatch(batch)
                    rememberPeerRecords(batch)
                    HistorySyncMessage(message.requestId, HistorySyncMessageType.SAVED)
                }
            }

            HistorySyncMessageType.PAGE, HistorySyncMessageType.SAVED, HistorySyncMessageType.ERROR -> {
                responseMutex.withLock {
                    val waiting = pending
                    check(waiting != null && waiting.first == message.requestId)
                    if (message.type == HistorySyncMessageType.ERROR) {
                        waiting.second.completeExceptionally(IllegalStateException("Peer rejected history synchronization"))
                    } else {
                        check(waiting.second.complete(message))
                    }
                }
            }
        }
    }

    private suspend fun respond(
        message: HistorySyncMessage,
        action: suspend () -> HistorySyncMessage,
    ) {
        val reply =
            try {
                action()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                HistorySyncMessage(message.requestId, HistorySyncMessageType.ERROR)
            }
        check(send(reply))
    }

    suspend fun close() {
        responseMutex.withLock {
            closed = true
            pending?.second?.completeExceptionally(IllegalStateException("History connection closed"))
            pending = null
        }
    }
}
