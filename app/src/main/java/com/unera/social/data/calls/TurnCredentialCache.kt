package com.unera.social.data.calls

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Caches short-lived Cloudflare TURN credentials until `expires_at - 120s`
 * and deduplicates concurrent TURN credential fetches per call_id so retries
 * and network switches reuse the same credentials without redundant billing.
 */
class TurnCredentialCache(
    private val safetyMarginMs: Long = 120_000L,
    private val nowMs: () -> Long = { System.currentTimeMillis() }
) {
    private val mutex = Mutex()
    private val cachedByCallId = mutableMapOf<String, IceServersResponse>()
    private val inFlightByCallId = mutableMapOf<String, CompletableDeferred<IceServersResponse>>()

    /**
     * Returns valid cached TURN credentials if not expired (with 120s safety margin).
     */
    suspend fun getValidCached(callId: String): IceServersResponse? = mutex.withLock {
        val entry = cachedByCallId[callId] ?: return@withLock null
        if (!entry.hasTurn) return@withLock null
        val expiresAt = entry.expiresAtMs
        if (expiresAt > 0L && nowMs() >= (expiresAt - safetyMarginMs)) {
            cachedByCallId.remove(callId)
            return@withLock null
        }
        entry
    }

    /**
     * Deduplicates concurrent TURN fetches for the same callId.
     * Invokes `onResult(response, reusedFromCache)` once per caller.
     */
    suspend fun getOrFetch(
        callId: String,
        fetcher: suspend () -> IceServersResponse
    ): Pair<IceServersResponse, Boolean> {
        val deferred: CompletableDeferred<IceServersResponse>
        val isLeader: Boolean

        mutex.withLock {
            val existing = cachedByCallId[callId]
            if (existing != null && existing.hasTurn &&
                (existing.expiresAtMs <= 0L || nowMs() < (existing.expiresAtMs - safetyMarginMs))
            ) {
                return Pair(existing, true)
            }
            cachedByCallId.remove(callId)

            val active = inFlightByCallId[callId]
            if (active != null) {
                deferred = active
                isLeader = false
            } else {
                deferred = CompletableDeferred()
                inFlightByCallId[callId] = deferred
                isLeader = true
            }
        }

        if (!isLeader) {
            val res = deferred.await()
            return Pair(res, res.hasTurn)
        }

        return try {
            val fetched = fetcher()
            val normalized = if (fetched.hasTurn && fetched.expiresAtMs <= 0L && fetched.ttlSeconds > 0L) {
                fetched.copy(expiresAtMs = nowMs() + fetched.ttlSeconds * 1000L)
            } else {
                fetched
            }
            mutex.withLock {
                if (normalized.hasTurn) {
                    cachedByCallId[callId] = normalized
                }
                inFlightByCallId.remove(callId)
            }
            deferred.complete(normalized)
            Pair(normalized, false)
        } catch (t: Throwable) {
            mutex.withLock {
                inFlightByCallId.remove(callId)
            }
            deferred.completeExceptionally(t)
            throw t
        }
    }

    suspend fun clearCall(callId: String) = mutex.withLock {
        cachedByCallId.remove(callId)
        inFlightByCallId.remove(callId)
    }

    suspend fun clearAll() = mutex.withLock {
        cachedByCallId.clear()
        inFlightByCallId.clear()
    }
}
