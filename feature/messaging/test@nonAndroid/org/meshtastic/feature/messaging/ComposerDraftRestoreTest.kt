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
package org.meshtastic.feature.messaging

import org.meshtastic.core.model.DatabaseSource
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Deterministic tests for the composer's draft-restore arbitration. The adverse orderings — an edit the snapshot
 * collector has not drained, a refused pre-owner edit, a reset frame conflated with a later generation — are decided
 * from explicit field and publication inputs, so the production decision is pinned without depending on Compose's frame
 * timing.
 */
class ComposerDraftRestoreTest {

    private val sourceA = DatabaseSource()
    private val sourceB = DatabaseSource()

    @Test
    fun `an unreported clear of a nonempty prefill wins and consumes the pending prefill`() {
        val decision =
            decideDraftRestore(
                field = draftField(text = "", syncedText = PREFILL),
                publication = draftPublication(prefill = PREFILL),
            )

        assertEquals(
            DraftRestoreDecision.ForwardEdit(""),
            decision,
            "the undrained clear is forwarded as a user edit instead of re-adopting the prefill",
        )
    }

    @Test
    fun `unreported typing survives a same-source late load`() {
        val decision =
            decideDraftRestore(
                field = draftField(text = "typed in A", syncedText = PREFILL),
                publication = draftPublication(source = sourceA, prefill = PREFILL),
            )

        assertEquals(DraftRestoreDecision.ForwardEdit("typed in A"), decision)
    }

    @Test
    fun `an untouched initial prefill stays ahead of the stored draft`() {
        val decision =
            decideDraftRestore(
                field = draftField(text = PREFILL),
                publication = draftPublication(prefill = PREFILL),
            )

        assertEquals(DraftRestoreDecision.KeepPrefill(PREFILL), decision)
    }

    @Test
    fun `a recreated empty field reinstalls the untouched pending prefill`() {
        val decision =
            decideDraftRestore(
                field = draftField(text = ""),
                publication = draftPublication(prefill = PREFILL),
            )

        assertEquals(DraftRestoreDecision.KeepPrefill(PREFILL), decision)
    }

    @Test
    fun `typing refused under the restored source is adopted as the pending draft`() {
        val decision =
            decideDraftRestore(
                field =
                draftField(
                    text = "typed under A",
                    syncedText = PREFILL,
                    refusedEdit = RefusedComposerEdit(sourceA),
                ),
                publication = draftPublication(source = sourceA, prefill = PREFILL),
            )

        assertEquals(DraftRestoreDecision.AdoptRefusedEdit("typed under A"), decision)
    }

    @Test
    fun `typing refused under another source cannot claim the restored draft`() {
        val decision =
            decideDraftRestore(
                field =
                draftField(
                    text = "typed under B",
                    syncedText = PREFILL,
                    refusedEdit = RefusedComposerEdit(sourceB),
                ),
                publication = draftPublication(source = sourceA, prefill = PREFILL),
            )

        assertEquals(DraftRestoreDecision.Install(STORED_DRAFT), decision)
    }

    @Test
    fun `typing refused with no published source is not mistaken for an undrained edit`() {
        val decision =
            decideDraftRestore(
                field =
                draftField(
                    text = "typed before publication",
                    syncedText = PREFILL,
                    refusedEdit = RefusedComposerEdit(publishedSource = null),
                ),
                publication = draftPublication(source = sourceA, prefill = PREFILL),
            )

        assertEquals(
            DraftRestoreDecision.Install(STORED_DRAFT),
            decision,
            "a refused edit with null provenance must not be adopted under the source that publishes later",
        )
    }

    @Test
    fun `a reset publication installs its content ahead of an unsynchronized edit`() {
        val decision =
            decideDraftRestore(
                field =
                draftField(
                    text = "typed before reset",
                    syncedText = "",
                    appliedGeneration = 1L,
                    hasOwnership = true,
                ),
                publication =
                draftPublication(source = sourceB, storedText = "", generation = 1L, reset = true, prefill = null),
            )

        assertEquals(DraftRestoreDecision.Install(""), decision)
    }

    @Test
    fun `a later generation publication replaces old text ahead of unsynchronized edits`() {
        val decision =
            decideDraftRestore(
                field =
                draftField(
                    text = "typed in B",
                    syncedText = "",
                    appliedGeneration = 1L,
                    hasOwnership = true,
                ),
                publication =
                draftPublication(source = sourceB, storedText = "stored in B", generation = 2L, prefill = null),
            )

        assertEquals(DraftRestoreDecision.Install("stored in B"), decision)
    }

    @Test
    fun `a publication from a superseded generation is ignored`() {
        val decision =
            decideDraftRestore(
                field =
                draftField(
                    text = "typed in B",
                    syncedText = "",
                    appliedGeneration = 2L,
                    hasOwnership = true,
                ),
                publication =
                draftPublication(source = sourceB, storedText = "stored in B", generation = 1L, prefill = null),
            )

        assertEquals(DraftRestoreDecision.Ignore, decision)
    }

    @Test
    fun `a publication matching the field text aligns ownership without reporting an edit`() {
        val decision =
            decideDraftRestore(
                field =
                draftField(
                    text = "merged",
                    syncedText = "prefill",
                    appliedGeneration = 1L,
                    hasOwnership = true,
                ),
                publication = draftPublication(storedText = "merged", generation = 1L, prefill = null),
            )

        assertEquals(DraftRestoreDecision.SyncField, decision)
    }

    @Test
    fun consumedPrefillPublicationLeavesAnEmptyOwnedDraftAlone() {
        val decision =
            decideDraftRestore(
                field = draftField(text = "", syncedText = "", viewModelText = ""),
                publication = draftPublication(storedText = STORED_DRAFT, prefill = null),
            )

        assertEquals(
            DraftRestoreDecision.SyncField,
            decision,
            "an already consumed prefill must not be reinstalled over the accepted empty draft",
        )
    }

    @Test
    fun `a view-model-owned edit is not overwritten by the initial load`() {
        val decision =
            decideDraftRestore(
                field = draftField(text = "accepted", syncedText = "accepted", viewModelText = "accepted"),
                publication = draftPublication(prefill = null),
            )

        assertEquals(DraftRestoreDecision.SyncField, decision)
    }

    @Test
    fun `a view-model-owned same-generation edit is not overwritten by a late load publication`() {
        val decision =
            decideDraftRestore(
                field =
                draftField(
                    text = "accepted in B",
                    syncedText = "accepted in B",
                    appliedGeneration = 1L,
                    hasOwnership = true,
                    viewModelText = "accepted in B",
                ),
                publication =
                draftPublication(source = sourceB, storedText = "stored in B", generation = 1L, prefill = null),
            )

        assertEquals(DraftRestoreDecision.SyncField, decision)
    }

    @Test
    fun `typing after a reset survives the pending load of the same generation`() {
        val decision =
            decideDraftRestore(
                field =
                draftField(
                    text = "typed in B",
                    syncedText = "",
                    appliedGeneration = 1L,
                    hasOwnership = true,
                ),
                publication =
                draftPublication(source = sourceB, storedText = "stored in B", generation = 1L, prefill = null),
            )

        assertEquals(DraftRestoreDecision.ForwardEdit("typed in B"), decision)
    }

    private fun draftField(
        text: String = "",
        syncedText: String = text,
        appliedGeneration: Long? = null,
        hasOwnership: Boolean = false,
        refusedEdit: RefusedComposerEdit? = null,
        viewModelText: String? = null,
    ): ComposerDraftState = ComposerDraftState(
        text = text,
        syncedText = syncedText,
        appliedGeneration = appliedGeneration,
        hasOwnership = hasOwnership,
        refusedEdit = refusedEdit,
        viewModelText = viewModelText,
    )

    private fun draftPublication(
        source: DatabaseSource = sourceA,
        storedText: String = STORED_DRAFT,
        generation: Long = 0L,
        reset: Boolean = false,
        prefill: String? = null,
    ): DraftPublication = DraftPublication(
        source = source,
        storedText = storedText,
        generation = generation,
        reset = reset,
        prefill = prefill,
    )

    private companion object {
        const val PREFILL = "prefill A"
        const val STORED_DRAFT = "draft in A"
    }
}
