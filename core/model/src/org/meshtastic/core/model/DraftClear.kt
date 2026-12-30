/*
 * Copyright (c) 2026 Meshtastic LLC
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package org.meshtastic.core.model

import kotlinx.coroutines.flow.MutableStateFlow

/**
 * One composer submission's authorization to clear the draft text it carries, owned by the send reserved for that
 * submission.
 *
 * Two submissions of the same text produce distinct instances, so object identity distinguishes an older submission
 * from a newer one even when the text repeats. [text] is the exact submitted text and [priorStoredDraft] is the stored
 * draft the composer last observed for the same backing storage and conversation, when known; both are safe to read
 * across threads. [invalidate] permanently retires the token, after which both stay null and gated clears do nothing.
 */
class DraftClear(text: String, priorStoredDraft: String? = null) {
    private data class State(val text: String, val priorStoredDraft: String?)

    private val state = MutableStateFlow<State?>(State(text, priorStoredDraft))

    /** The submitted text while this token is live, or null after [invalidate]. */
    val text: String?
        get() = state.value?.text

    /**
     * The exact stored draft this submission's composer had observed for the same storage and conversation before newer
     * keystrokes replaced it, or null when unknown or after [invalidate]. Matched exactly so a value written by someone
     * else cannot be cleared by approximation. [resolvePriorStoredDraft] fills an unknown value after the send started.
     */
    val priorStoredDraft: String?
        get() = state.value?.priorStoredDraft

    /**
     * Supplies a stored draft observed for this submission after the send started — for example read back from the
     * admitted database when the composer had no observation yet. Never overwrites a known value, and a retired token
     * stays retired.
     */
    fun resolvePriorStoredDraft(prior: String) {
        val current = state.value ?: return
        if (current.priorStoredDraft == null) state.value = current.copy(priorStoredDraft = prior)
    }

    /**
     * Returns true when this live token authorizes clearing [storedDraft]: the stored draft equals the positively known
     * [priorStoredDraft], or matches [text] modulo surrounding whitespace, since the composer submits trimmed text
     * while the stored draft keeps its exact keystrokes. An invalidated token never matches.
     */
    fun matchesStoredDraft(storedDraft: String): Boolean {
        val live = state.value ?: return false
        return live.priorStoredDraft == storedDraft || live.text.trim() == storedDraft.trim()
    }

    /** Permanently retires this token so its reads are null and later clears do nothing. Idempotent. */
    fun invalidate() {
        state.value = null
    }
}
