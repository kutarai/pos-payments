package zw.co.unipay.payments.ui

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * An application that asks how the customer is paying on a list of its own opens the chosen
 * payment straight away, rather than showing the customer the same question twice. What it may
 * not do is open a payment the terminal cannot take: that opens the method list, which says why.
 */
class PaymentFlowStartTest {

    @Test
    fun `no start opens the method list, as it always has`() {
        assertEquals(PaymentStep.MethodSelection, firstStep(null, cardPaymentEnabled = true, electronicPaymentsEnabled = true))
    }

    @Test
    fun `each start opens its own payment on a terminal that can take it`() {
        assertEquals(PaymentStep.Card, firstStep(PaymentStart.Card, true, true))
        assertEquals(PaymentStep.Qr, firstStep(PaymentStart.Qr, true, true))
        assertEquals(PaymentStep.MobileMoney, firstStep(PaymentStart.MobileMoney, true, true))
        assertEquals(PaymentStep.CryptoNetwork, firstStep(PaymentStart.Crypto, true, true))
        assertEquals(PaymentStep.Cash, firstStep(PaymentStart.Cash, true, true))
    }

    @Test
    fun `a card start with no reader opens the list rather than a card screen that cannot finish`() {
        assertEquals(PaymentStep.MethodSelection, firstStep(PaymentStart.Card, cardPaymentEnabled = false, electronicPaymentsEnabled = true))
    }

    @Test
    fun `a terminal with no switch identity opens no electronic payment, only cash`() {
        for (start in listOf(PaymentStart.Card, PaymentStart.Qr, PaymentStart.MobileMoney, PaymentStart.Crypto)) {
            assertEquals(start.name, PaymentStep.MethodSelection, firstStep(start, cardPaymentEnabled = true, electronicPaymentsEnabled = false))
        }
        assertEquals(PaymentStep.Cash, firstStep(PaymentStart.Cash, cardPaymentEnabled = true, electronicPaymentsEnabled = false))
    }
}
