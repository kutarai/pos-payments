package zw.co.unipay.payments.ui

import org.junit.Assert.assertEquals
import org.junit.Test
import zw.co.unipay.payments.grpc.payment.QrPaymentStatus
import zw.co.unipay.payments.grpc.payment.QrPaymentUpdate

/**
 * The till showed the code it built itself, not the one the national QR switch minted and sent
 * with QR_PENDING. The scheme knows only the switch's; a customer who scans the till's own pays
 * into a session that does not exist.
 */
class QrToDisplayTest {

    private fun pending(payload: String) =
        QrPaymentUpdate.newBuilder().setStatus(QrPaymentStatus.QR_PENDING).setQrPayload(payload).build()

    @Test
    fun `the code shown is the one the switch sent`() {
        val minted = "00020101021226330014zw.co.zimswitch0111SCHEME00016304ABCD"
        assertEquals(QrToDisplay.Code(minted), QrToDisplay.from(pending(minted)))
    }

    @Test
    fun `a switch that sends no code puts nothing on screen`() {
        assertEquals(QrToDisplay.NoCode, QrToDisplay.from(pending("")))
        assertEquals(QrToDisplay.NoCode, QrToDisplay.from(pending("   ")))
    }
}
