package zw.co.unipay.payments.ui

import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import zw.co.unipay.payments.switching.CardSale

// Without the words that the screen takes for a payment that did not happen and offers to retry.

internal const val NOT_COMPLETED =
    "The payment was not completed, and the customer's money is being returned. You can take payment again."

internal const val NOT_KNOWN_TO_BE_COMPLETED =
    "The connection was lost before the payment was complete. If it did not go through, the customer gets the money " +
        "back automatically. Check with the bank before you take payment again."

internal const val MONEY_GOES_BACK = "The customer's money is being returned."

/**
 * Runs the terminal and, when the bank approved, has the switch confirm that the sale stands. Only
 * then is it a [CardPaymentResult.Success].
 *
 * An approval that the card itself then refused is not confirmed, so the switch gives the money back.
 */
internal suspend fun payAndConfirm(
    run: CardRun,
    receiptNumber: String,
    onConfirming: () -> Unit,
    pay: suspend () -> CardPaymentResult,
): CardPaymentResult {
    val sale = CardSale(receiptNumber)
    val result = CardSale.open(sale, pay)
    val isCompleted = sale.isCompleted ?: return result
    if (result is CardPaymentResult.Error) return result.copy(errorMessage = "${result.errorMessage} $MONEY_GOES_BACK")
    if (result !is CardPaymentResult.Success) return result

    run.bankWasAsked = true
    run.isConfirming = true
    onConfirming()
    return when (unlessLeft(run.left, isCompleted)) {
        true -> result
        false -> CardPaymentResult.Error(NOT_COMPLETED)
        null -> CardPaymentResult.Error(NOT_KNOWN_TO_BE_COMPLETED)
    }
}

/** What [ask] answers, or null once the cashier has [left]; then it is no longer asked either. */
private suspend fun unlessLeft(left: Job, ask: suspend () -> Boolean): Boolean? {
    if (left.isCompleted) return null
    return coroutineScope {
        val answer = async { ask() }
        select {
            // The first of two that are ready is taken: an answer that is there counts.
            answer.onAwait { it }
            left.onJoin { null }
        }.also { answer.cancel() }
    }
}
