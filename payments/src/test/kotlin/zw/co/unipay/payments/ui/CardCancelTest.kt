package zw.co.unipay.payments.ui

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A payment the bank has approved is never reported as cancelled: the customer is charged, and a
 * till that says "cancelled" asks them for the money again.
 */
class CardCancelTest {

    private val approved = CardPaymentResult.Success(
        authorizationCode = "123456", cardLastFour = "1111", cardType = "VISA", emvData = emptyMap(),
    )
    private val quick = CancelWaits(noCardMillis = 40, cardMillis = 200, bankMillis = 400)

    // ── When the button is there ────────────────────────────────

    @Test
    fun `there is no Cancel while the bank is asked, nor once it has approved`() {
        assertFalse(cancelOffered(FlowState.ONLINE_AUTH, isCancelling = false, bankIsOverdue = false))
        assertFalse(cancelOffered(FlowState.CONFIRMING, isCancelling = false, bankIsOverdue = false))
        assertFalse(cancelOffered(FlowState.APPROVED, isCancelling = false, bankIsOverdue = false))
    }

    @Test
    fun `at every other moment there is`() {
        (FlowState.entries - FlowState.ONLINE_AUTH - FlowState.CONFIRMING - FlowState.APPROVED).forEach {
            assertTrue("$it", cancelOffered(it, isCancelling = false, bankIsOverdue = false))
        }
    }

    @Test
    fun `it cannot be pressed twice`() {
        FlowState.entries.forEach { assertFalse("$it", cancelOffered(it, isCancelling = true, bankIsOverdue = true)) }
    }

    @Test
    fun `a terminal that never answers does not hold the till for ever`() {
        assertTrue(cancelOffered(FlowState.ONLINE_AUTH, isCancelling = false, bankIsOverdue = true))
        assertTrue(cancelOffered(FlowState.CONFIRMING, isCancelling = false, bankIsOverdue = true))
    }

    // ── What a Cancel ends in ───────────────────────────────────

    private fun run(answer: CardPaymentResult? = null, hasCard: Boolean = true, bankWasAsked: Boolean = false) =
        CardRun(answer?.let { CompletableDeferred(it) } ?: CompletableDeferred()).also {
            it.hasCard = hasCard
            it.bankWasAsked = bankWasAsked
        }

    private fun CardRun.answers(result: CardPaymentResult) = (answer as CompletableDeferred).complete(result)

    @Test
    fun `an approval that comes after Cancel is kept`() = runBlocking {
        val run = run()
        launch {
            delay(60); run.bankWasAsked = true      // pressed just before the terminal went to the bank
            delay(300); run.answers(approved)
        }
        assertEquals(approved, resultAfterCancel({}, run, quick))
    }

    @Test
    fun `an approval by a terminal that was not seen to ask the bank is kept too`() = runBlocking {
        val run = run()
        launch { delay(100); run.answers(approved) }
        assertEquals(approved, resultAfterCancel({}, run, quick))
    }

    @Test
    fun `a refusal is shown once the bank was asked, for it can speak of money that has moved`() = runBlocking {
        val refused = CardPaymentResult.Error("The bank approved this and the card did not finish. Do not hand over cash.")
        assertEquals(refused, resultAfterCancel({}, run(refused, bankWasAsked = true), quick))
    }

    @Test
    fun `a bank that never answers is not the same as cancelled`() = runBlocking {
        val result = resultAfterCancel({}, run(bankWasAsked = true), quick)
        assertEquals(BANK_HAS_NOT_ANSWERED, (result as CardPaymentResult.Error).errorMessage)
    }

    @Test
    fun `before the bank was asked it is simply cancelled`() = runBlocking {
        assertNull(resultAfterCancel({}, null, quick))
        assertNull(resultAfterCancel({}, run(CardPaymentResult.Error("PIN Entry Cancelled")), quick))
        assertNull(resultAfterCancel({}, run(CardPaymentResult.Cancelled), quick))
        assertNull(resultAfterCancel({}, run(), quick))
    }

    @Test
    fun `with no card presented the cashier does not wait`() = runBlocking {
        val began = System.nanoTime()
        assertNull(resultAfterCancel({}, run(hasCard = false), CancelWaits(40, 5_000, 5_000)))
        assertTrue((System.nanoTime() - began) / 1_000_000 < 2_000)
    }

    @Test
    fun `a terminal that fails to stop is still waited for`() = runBlocking {
        assertEquals(approved, resultAfterCancel({ error("no reader") }, run(approved, bankWasAsked = true), quick))
    }
}
