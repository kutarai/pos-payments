package zw.co.unipay.payments.ui

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import zw.co.unipay.payments.grpc.payment.SaleOutcome
import zw.co.unipay.payments.switching.CardSale
import zw.co.unipay.payments.switching.askUntilKnown

/**
 * An approved sale counts once the switch has confirmed it. What the till shows and what the switch
 * holds must be the same: "approved" is never shown for a sale that is reversed, and a sale that the
 * cashier was told is open is not confirmed behind their back.
 */
class CardConfirmationTest {

    private val approved = CardPaymentResult.Success(authorizationCode = "123456", cardLastFour = "1111", cardType = "VISA")

    private fun run() = CardRun(CompletableDeferred())

    /** A terminal whose bank approves, and then answers [result]. */
    private fun terminal(result: CardPaymentResult, isCompleted: suspend () -> Boolean): suspend () -> CardPaymentResult = {
        CardSale.current!!.isCompleted = isCompleted
        result
    }

    @Test
    fun `it is approved once the switch has confirmed it`() = runBlocking {
        val run = run()
        var shown = 0
        assertEquals(approved, payAndConfirm(run, "RCT-1", { shown++ }, terminal(approved) { true }))
        assertEquals(1, shown)
        assertNull("the next payment has nothing of this one", CardSale.current)
    }

    @Test
    fun `it is not approved when the switch says that it was too late`() = runBlocking {
        val result = payAndConfirm(run(), "", {}, terminal(approved) { false })
        assertEquals(NOT_COMPLETED, (result as CardPaymentResult.Error).errorMessage)
    }

    @Test
    fun `an approval that the switch does not want confirmed stands by itself`() = runBlocking {
        assertEquals(approved, payAndConfirm(run(), "", { error("nothing to confirm") }, { approved }))
    }

    @Test
    fun `what the card refused is not confirmed, so the money goes back`() = runBlocking {
        val asked = AtomicInteger()
        val refused = terminal(CardPaymentResult.Error("Card declined")) { asked.incrementAndGet(); true }
        val result = payAndConfirm(run(), "", {}, refused)
        assertEquals("Card declined $MONEY_GOES_BACK", (result as CardPaymentResult.Error).errorMessage)
        assertEquals(CardPaymentResult.Cancelled, payAndConfirm(run(), "", {}, terminal(CardPaymentResult.Cancelled) { asked.incrementAndGet(); true }))
        assertEquals(0, asked.get())
    }

    @Test
    fun `it is not confirmed when the cashier was told before that the bank has not answered`() = runBlocking {
        val asked = AtomicInteger()
        val run = run()
        run.leave()
        val result = payAndConfirm(run, "", {}, terminal(approved) { asked.incrementAndGet(); true })
        assertEquals(NOT_KNOWN_TO_BE_COMPLETED, (result as CardPaymentResult.Error).errorMessage)
        assertEquals(0, asked.get())
    }

    @Test
    fun `a cashier who stops waiting stops the asking`() = runBlocking {
        val answer = CompletableDeferred<CardPaymentResult>()
        val run = CardRun(answer)
        val stopped = CompletableDeferred<Unit>()
        val confirming = CompletableDeferred<Unit>()
        coroutineScope {
            async {
                answer.complete(payAndConfirm(run, "", { confirming.complete(Unit) }, terminal(approved) {
                    try { awaitCancellation() } finally { stopped.complete(Unit) }
                }))
            }
            confirming.await()
            val result = resultAfterCancel({}, run, CancelWaits(noCardMillis = 40, cardMillis = 40, bankMillis = 0))
            assertTrue("asked no longer before it is said", stopped.isCompleted)
            assertEquals(NOT_KNOWN_TO_BE_COMPLETED, (result as CardPaymentResult.Error).errorMessage)
        }
    }

    @Test
    fun `the cashier's Cancel does not lose an approval that is confirmed at that moment`() = runBlocking {
        val answer = CompletableDeferred<CardPaymentResult>()
        val run = CardRun(answer)
        coroutineScope {
            async { answer.complete(payAndConfirm(run, "", {}, terminal(approved) { delay(100); true })) }
            delay(20)
            assertEquals(approved, resultAfterCancel({}, run, CancelWaits(noCardMillis = 10, cardMillis = 10, bankMillis = 5_000)))
        }
    }

    @Test
    fun `it says nothing that the screen takes for a payment to try again at once`() {
        val retried = listOf("Bank offline", "UNAVAILABLE", "did not respond", "DEADLINE_EXCEEDED", "timeout", "Unable to go online", "No card detected")
        for (message in listOf(NOT_COMPLETED, NOT_KNOWN_TO_BE_COMPLETED, BANK_HAS_NOT_ANSWERED))
            retried.forEach { assertFalse(message.contains(it, ignoreCase = true)) }
    }

    @Test
    fun `the switch is asked again over a bad line until it knows`() = runBlocking {
        val answers = ArrayDeque(listOf<() -> SaleOutcome>(
            { error("no line") }, { SaleOutcome.SALE_OUTCOME_UNSPECIFIED }, { error("no line") }, { SaleOutcome.SALE_COMPLETED },
        ))
        assertTrue(askUntilKnown(againMillis = 1) { answers.removeFirst()() })
        assertTrue(answers.isEmpty())
        assertFalse(askUntilKnown(againMillis = 1) { SaleOutcome.SALE_NOT_COMPLETED })
    }
}
