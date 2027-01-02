package zw.co.unipay.payments.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** One run of the card flow, as far as a Cancel has to know it. */
internal class CardRun(
    /** How the terminal says it ended. */
    val answer: Deferred<CardPaymentResult>,
) {
    @Volatile var hasCard = false
    /** From here on the customer may be charged, whatever the screen says. */
    @Volatile var bankWasAsked = false
    /** The bank has approved, and the switch is asked whether the sale stands. */
    @Volatile var isConfirming = false

    private val leaving = Job()
    /** Completed once the cashier no longer waits: an approval is not confirmed after that. */
    val left: Job get() = leaving

    fun leave() {
        leaving.complete()
    }
}

/** How long Cancel waits for the terminal to say how the payment ended. */
internal class CancelWaits(
    /** Nobody has presented a card, so there is nothing to lose. */
    val noCardMillis: Long = 300,
    /** The terminal has a card and may be about to ask the bank. */
    val cardMillis: Long = 3_000,
    /** The bank has been asked: until its answer is due. */
    val bankMillis: Long = (PaymentWaits.SWITCH_SECONDS + PaymentWaits.SWITCH_GRACE_SECONDS) * 1_000L,
    /** The cashier stops waiting for the confirmation: until the asking has stopped. */
    val leavingMillis: Long = 1_000,
)

/** Without the words that the screen takes for a payment that did not happen and offers to retry. */
internal const val BANK_HAS_NOT_ANSWERED =
    "The bank has not answered. The card may have been charged. Check with the bank before you take payment again."

/**
 * Whether the cashier can press Cancel.
 *
 * Not while the bank is asked, nor while its approval is confirmed: nothing the till does then takes
 * the question back, and an approval that arrived after a Cancel was lost - the customer charged, the
 * till saying "cancelled". Not once approved either, for the same reason. Again once the answer is
 * [bankIsOverdue], so that a terminal that never comes back does not hold the till.
 */
internal fun cancelOffered(state: FlowState, isCancelling: Boolean, bankIsOverdue: Boolean): Boolean = when {
    isCancelling || state == FlowState.APPROVED -> false
    state == FlowState.ONLINE_AUTH || state == FlowState.CONFIRMING -> bankIsOverdue
    else -> true
}

/**
 * Stops the terminal and says how the payment ended: null if it was cancelled and nobody was
 * charged, otherwise what has to be shown.
 *
 * A Cancel can be pressed just before the terminal goes to the bank, and not every kernel can be
 * stopped there. So the terminal's own ending is waited for, and an approval among them counts.
 */
internal suspend fun resultAfterCancel(
    cancel: suspend () -> Unit,
    run: CardRun?,
    waits: CancelWaits = CancelWaits(),
): CardPaymentResult? {
    try {
        cancel()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // It would not stop. How it ends matters all the more.
    }
    // The pause also lets the reader come to rest before another payment starts.
    if (run == null) { delay(waits.noCardMillis); return null }

    withTimeoutOrNull(waits.noCardMillis) { run.answer.join() }
    if (run.hasCard && !run.bankWasAsked) withTimeoutOrNull(waits.cardMillis) {
        while (!run.answer.isCompleted && !run.bankWasAsked) delay(20)
    }
    if (run.bankWasAsked) withTimeoutOrNull(waits.bankMillis) { run.answer.join() }

    // Nobody waits any more, so an approval that comes now must not be confirmed. One that is being
    // confirmed ends at once, and says whether the switch had answered.
    run.leave()
    if (run.isConfirming) withTimeoutOrNull(waits.leavingMillis) { run.answer.join() }

    val result = if (run.answer.isCompleted) run.answer.await() else null
    return when {
        result is CardPaymentResult.Success -> result
        !run.bankWasAsked -> null
        result == null -> CardPaymentResult.Error(BANK_HAS_NOT_ANSWERED)
        else -> result.takeIf { it is CardPaymentResult.Error }
    }
}
