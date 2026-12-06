package com.dailysatori.core.startup

import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Property test for the process-owned startup state machine.
 *
 * The contract: business entry (any consumer of [StartupCoordinator.awaitReady]) and the maintenance
 * window stay closed until the single preparation attempt has finished; a start while preparing or
 * ready never triggers a second preparation; after Ready every waiting consumer is released with true,
 * and after a failure awaitReady returns false instead of blocking or opening the entry.
 *
 * The enumeration is exhaustive over all event sequences of a bounded length (virtual time, no
 * randomness), so a failure prints a replayable sequence. Virtual time bounds *when* the property is
 * observed; it does not model real I/O interleaving.
 */
private enum class StartupEvent { Start, StartAgain, Consumer, MaintenanceConsumer, ReleasePreparation, FailPreparation }

private const val MAX_SEQUENCE_LENGTH = 3
private const val BOUNDED_WAIT_MS = 120_000L

class StartupCoordinatorPropertyTest {
    @Test fun everyBoundedSequenceKeepsBusinessEntryClosedUntilReady() {
        val enumerated = sequences(MAX_SEQUENCE_LENGTH).filter { it.isNotEmpty() }
        enumerated.forEach(::replay)
        val events = StartupEvent.entries.size
        assertEquals(events + events * events + events * events * events, enumerated.size)
    }

    private fun replay(events: List<StartupEvent>) {
        val scheduler = TestCoroutineScheduler()
        val dispatcher = StandardTestDispatcher(scheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val release = CompletableDeferred<Unit>()
        var failing = false
        var releaseCompleted = false
        var preparations = 0
        var expectedPreparations = 0
        var modelState = StartupState.Idle
        var consumerRequests = 0
        var maintenanceRequests = 0
        val businessGrants = mutableListOf<StartupState>()
        val maintenanceGrants = mutableListOf<StartupState>()
        val startup = StartupCoordinator(scope, dispatcher) {
            preparations++
            if (failing) throw IOException("fixture preparation failure")
            release.await()
        }
        try {
            for ((index, event) in events.withIndex()) {
                val trace = events.take(index + 1).joinToString(" -> ")
                when (event) {
                    StartupEvent.Start, StartupEvent.StartAgain -> {
                        val active = modelState == StartupState.Preparing || modelState == StartupState.Ready
                        if (!active) {
                            expectedPreparations++
                            modelState = when {
                                failing -> StartupState.Failed
                                releaseCompleted -> StartupState.Ready
                                else -> StartupState.Preparing
                            }
                        }
                        startup.start()
                    }
                    StartupEvent.Consumer -> {
                        consumerRequests++
                        scope.launch { if (startup.awaitReady()) businessGrants += startup.state.value }
                    }
                    StartupEvent.MaintenanceConsumer -> {
                        maintenanceRequests++
                        scope.launch { if (startup.awaitMaintenanceWindow()) maintenanceGrants += startup.state.value }
                    }
                    StartupEvent.ReleasePreparation -> {
                        releaseCompleted = true
                        release.complete(Unit)
                        if (modelState == StartupState.Preparing) modelState = StartupState.Ready
                    }
                    StartupEvent.FailPreparation -> failing = true
                }
                scheduler.advanceTimeBy(BOUNDED_WAIT_MS)
                scheduler.runCurrent()

                assertEquals(
                    expectedPreparations, preparations,
                    "exactly one preparation per start that is not already preparing or ready at " + trace,
                )
                assertEquals(modelState, startup.state.value, "unexpected startup state at " + trace)
                assertTrue(businessGrants.all { it == StartupState.Ready }, "entry only opens when Ready at " + trace)
                assertTrue(maintenanceGrants.all { it == StartupState.Ready }, "maintenance only opens when Ready at " + trace)
                assertEquals(
                    if (modelState == StartupState.Ready) consumerRequests else 0,
                    businessGrants.size,
                    "every business consumer is released exactly when Ready at " + trace,
                )
                assertEquals(
                    if (modelState == StartupState.Ready) maintenanceRequests else 0,
                    maintenanceGrants.size,
                    "every maintenance consumer is released exactly when Ready at " + trace,
                )
            }

            // Final awaitReady outcome must match the contract, not just the absence of an early grant.
            val finalAwait = mutableListOf<Boolean>()
            scope.launch { finalAwait += startup.awaitReady() }
            scheduler.advanceTimeBy(BOUNDED_WAIT_MS)
            scheduler.runCurrent()
            val trace = events.joinToString(" -> ")
            when (modelState) {
                StartupState.Ready -> assertEquals(listOf(true), finalAwait, "awaitReady must return true after Ready at " + trace)
                StartupState.Failed -> assertEquals(listOf(false), finalAwait, "awaitReady must return false after failure at " + trace)
                StartupState.Preparing -> assertTrue(finalAwait.isEmpty(), "awaitReady must keep waiting while preparing at " + trace)
                StartupState.Idle -> assertTrue(finalAwait.isEmpty(), "awaitReady must keep waiting while idle at " + trace)
            }
            assertFalse(startup.isReady && modelState != StartupState.Ready, "isReady follows the contract at " + trace)
        } finally {
            scope.cancel()
        }
    }
}

/** All event sequences of length 0..[length], each exactly once. */
private fun sequences(length: Int): List<List<StartupEvent>> = (0..length).flatMap(::sequencesOfLength)

private fun sequencesOfLength(length: Int): List<List<StartupEvent>> =
    if (length == 0) listOf(emptyList())
    else sequencesOfLength(length - 1).flatMap { prefix -> StartupEvent.entries.map { prefix + it } }
