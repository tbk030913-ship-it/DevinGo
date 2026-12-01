package com.devingo.app.ui

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * View options for the running turn's step-by-step rows (T4.2), isolated
 * per sessionId: ChatScreen writes (header tap folds the live turn back to
 * its compact row; the "更早 K 步" row lifts the step cap) and SessionStore's
 * off-main model combine reads, feeding both sets to buildTranscriptModel
 * as structural inputs. Two sessions never see each other's options, and
 * ChatScreen needs no store round-trip — the model rebuild reflects each
 * write on its own.
 */
internal object LiveTurnViewOptions {

    /** Both sets key on Turn.key (the item id — not stable across replays,
     *  which is fine: a re-replayed live turn re-expands on its own). */
    data class Options(
        /** Live turns the user folded to the compact single Work row. */
        val collapsedLiveTurns: Set<Long> = emptySet(),
        /** Live turns whose older steps were unfolded past LIVE_STEP_CAP. */
        val showAllLiveSteps: Set<Long> = emptySet(),
    )

    private val lock = Any()
    private val flows = HashMap<String, MutableStateFlow<Options>>()

    /** The session's options flow — created on first access, shared by
     *  ChatScreen (writes) and SessionStore (reads). */
    fun flow(sessionId: String): MutableStateFlow<Options> =
        synchronized(lock) {
            flows.getOrPut(sessionId) { MutableStateFlow(Options()) }
        }

    /** Header tap — fold the live turn to its compact row / unfold back. */
    fun toggleCollapsed(sessionId: String, turnKey: Long) {
        flow(sessionId).update { o ->
            o.copy(
                collapsedLiveTurns =
                    if (turnKey in o.collapsedLiveTurns) {
                        o.collapsedLiveTurns - turnKey
                    } else {
                        o.collapsedLiveTurns + turnKey
                    },
            )
        }
    }

    /** The "更早 K 步" fold line was tapped — lift LIVE_STEP_CAP for it. */
    fun showAll(sessionId: String, turnKey: Long) {
        flow(sessionId).update { o ->
            o.copy(showAllLiveSteps = o.showAllLiveSteps + turnKey)
        }
    }

    /** Drop the session's options — for the store's teardown path. */
    fun release(sessionId: String) {
        synchronized(lock) { flows.remove(sessionId) }
    }
}
