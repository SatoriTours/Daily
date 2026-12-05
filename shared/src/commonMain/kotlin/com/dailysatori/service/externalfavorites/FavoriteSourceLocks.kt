package com.dailysatori.service.externalfavorites

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * One writer lock per external favorite source. Sync, transport switch and any future source-scoped
 * mutation share this instance so an old transport can never commit after a switch has been accepted.
 * Different sources never wait for each other.
 */
class FavoriteSourceLocks {
    private val registry = Mutex()
    private val lifecycleLocks = mutableMapOf<Long, Mutex>()
    private val officialGates = mutableMapOf<Long, Mutex>()

    /**
     * Sync lifecycle / transport switch ownership. Calls that take this lock may later take the
     * official gate; the reverse direction is intentionally not used.
     */
    suspend fun <T> withLock(sourceId: Long, block: suspend () -> T): T {
        val lock = registry.withLock { lifecycleLocks.getOrPut(sourceId) { Mutex() } }
        return lock.withLock { block() }
    }

    /**
     * Permission to send an official X request or commit a transport switch for this source. Out-of-lock
     * article/organizer paths take only this gate and must not try to acquire [withLock] or a budget
     * while holding it.
     */
    suspend fun <T> withOfficialGate(sourceId: Long, block: suspend () -> T): T {
        val gate = registry.withLock { officialGates.getOrPut(sourceId) { Mutex() } }
        return gate.withLock { block() }
    }
}
