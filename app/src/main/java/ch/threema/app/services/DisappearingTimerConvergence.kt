package ch.threema.app.services

/**
 * F1Whisper: the whole 1:1 disappearing-timer convergence decision, in one pure place.
 *
 * A 1:1 conversation has ONE shared timer — [ch.threema.storage.models.ContactModel.disappearingMessagesTimerSeconds] —
 * that governs BOTH the outgoing and the incoming freeze, and an incoming `0x85` overwrites it **unconditionally**, OFF
 * included. Pure last-writer-wins, byte-for-byte the model `IncomingGroupDisappearingTimerTask` has used for groups since
 * v6.4.3-29. [ch.threema.storage.models.ContactModel.peerDisappearingTimerSeconds] is now dead for 1:1 too: no code reads
 * or writes it.
 *
 * [changesSharedTimer] is therefore NOT an adopt gate. It answers a different question — "did this conversation's timer
 * actually move?" — and gates only the status row, so a redelivered or re-asserted advertisement that lands on the value
 * already in force is applied silently instead of printing a row out of nowhere.
 *
 * **Why there is no adopt gate.** A peer can adopt our timer without advertising it. If it advertises OFF, adopts
 * our 30 s timer, then turns it OFF again, comparing with its last advertisement would drop a genuine change.
 * The four-byte `0x85` body has no logical clock to distinguish that change from an older client's periodic re-assert.
 *
 * This object has NO Android imports so the decision is directly JVM-testable
 * (see `DisappearingTimerConvergenceTest` / `DisappearingTimerConvergenceScenarioTest`), following the same pattern as
 * `DatabaseUpdateToVersion90135.planMigration` and `VoipCallLifecycleGate`.
 */
object DisappearingTimerConvergence {

    /**
     * Normalise an advertised wire value into the shared conversation-field encoding, where `null` means OFF
     * (the encoding the picker already renders via `DisappearingMessageUtil.indexForSeconds`).
     */
    @JvmStatic
    fun toSharedField(timerSeconds: Int): Int? = if (timerSeconds > 0) timerSeconds else null

    /**
     * Whether applying [advertised] actually changes the conversation's shared timer ([currentShared]). Gates the status
     * row only — never the adopt, which is unconditional.
     *
     * False covers both an at-least-once redelivery of a control message already applied and an un-updated peer's
     * re-assert of the value in force; adopting either is a no-op, so the only thing worth suppressing is the row.
     */
    @JvmStatic
    fun changesSharedTimer(currentShared: Int?, advertised: Int): Boolean =
        governingTimerSeconds(currentShared) != toSharedField(advertised)

    /**
     * The one timer that governs BOTH freeze directions for a 1:1 conversation, read from the shared field.
     * Returns `null` when the conversation timer is off.
     */
    @JvmStatic
    fun governingTimerSeconds(sharedField: Int?): Int? = sharedField?.takeIf { it > 0 }
}
