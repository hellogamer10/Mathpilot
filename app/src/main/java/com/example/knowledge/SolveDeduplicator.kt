package com.example.knowledge

import com.example.math.MathSolveResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.ConcurrentHashMap

/**
 * Guarantees single-flight execution per `(modeKey, fingerprint)`:
 * concurrent OCR ticks or UI triggers share the exact same in-flight execution
 * rather than spawning duplicate computation or duplicate API calls.
 */
internal object SolveDeduplicator {

    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<MathSolveResult>>()

    suspend fun runSingleFlight(
        fingerprint: String,
        modeKey: String,
        block: () -> MathSolveResult
    ): MathSolveResult {
        val compositeKey = "$modeKey:$fingerprint"
        val created = CompletableDeferred<MathSolveResult>()
        val existing = inFlight.putIfAbsent(compositeKey, created)
        if (existing != null) {
            ApiUsageTracker.recordDedupPrevented()
            return existing.await()
        }

        return try {
            val result = block()
            created.complete(result)
            result
        } catch (ce: CancellationException) {
            created.cancel(ce)
            throw ce
        } catch (t: Throwable) {
            created.completeExceptionally(t)
            throw t
        } finally {
            inFlight.remove(compositeKey, created)
        }
    }

    fun clearActiveForTest() {
        inFlight.values.forEach { it.cancel() }
        inFlight.clear()
    }
}
