package zw.co.unipay.payments.switching

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import zw.co.unipay.payments.grpc.payment.SaleOutcome

/**
 * One card sale whose screen will confirm the approval.
 *
 * The switch holds an approved sale until the till says that it has the approval, and gives the
 * money back when it does not hear so within a minute. Only whoever shows the result can say it, so a
 * card screen [open]s one of these for each run of the terminal, and [SwitchIntegration] leaves the
 * approval in it. An application that calls a card driver without a screen opens none; the switch
 * then counts the sale as completed once its answer has gone out.
 */
internal class CardSale(
    /** The till's invoice or receipt number, which goes with the sale to the merchant's bank. */
    val receiptNumber: String = "",
) {
    /** Approved, and not completed until the switch has answered this question. */
    @Volatile var isCompleted: (suspend () -> Boolean)? = null

    companion object {
        /** The terminal takes one card at a time, and its kernel calls back on threads of its own. */
        @Volatile var current: CardSale? = null
            private set

        suspend fun <T> open(sale: CardSale, run: suspend () -> T): T {
            current = sale
            try {
                return run()
            } finally {
                if (current === sale) current = null
            }
        }
    }
}

/** Between one try and the next. Each has its own deadline too. */
internal const val ASK_AGAIN_MILLIS = 2_000L

/**
 * Asks the switch whether a sale is completed until it knows, over a line that may come and go. True
 * when it is. Stop it by cancelling the coroutine, and only after the cashier has been told that the
 * outcome is open: the switch completes the sale the moment it hears the question.
 */
internal suspend fun askUntilKnown(againMillis: Long = ASK_AGAIN_MILLIS, ask: suspend () -> SaleOutcome): Boolean {
    while (true) {
        try {
            when (ask()) {
                SaleOutcome.SALE_COMPLETED -> return true
                SaleOutcome.SALE_NOT_COMPLETED -> return false
                else -> {}
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("CardSale", "The switch could not be asked whether the sale is completed; asking again: $e")
        }
        delay(againMillis)
    }
}
