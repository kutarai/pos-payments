package zw.co.unipay.payments.switching

import android.util.Log
import io.grpc.ManagedChannel
import io.grpc.ManagedChannelBuilder
import zw.co.unipay.payments.grpc.payment.AcceptorAuthorisationRequest
import zw.co.unipay.payments.grpc.payment.AcceptorAuthorisationResponse
import zw.co.unipay.payments.grpc.payment.AcceptorReversalRequest
import zw.co.unipay.payments.grpc.payment.AcceptorReversalResponse
import zw.co.unipay.payments.grpc.payment.ConfirmApprovalRequest
import zw.co.unipay.payments.grpc.payment.PaymentServiceGrpc
import zw.co.unipay.payments.grpc.payment.PaymentServiceGrpcKt
import zw.co.unipay.payments.grpc.payment.MobileMoneyBankingRequest
import zw.co.unipay.payments.grpc.payment.MobileMoneyPaymentRequest
import zw.co.unipay.payments.grpc.payment.MobileMoneyPaymentUpdate
import zw.co.unipay.payments.grpc.payment.CryptoPaymentRequest
import zw.co.unipay.payments.grpc.payment.CryptoPaymentUpdate
import zw.co.unipay.payments.grpc.payment.QrPaymentRequest
import zw.co.unipay.payments.grpc.payment.QrPaymentUpdate
import zw.co.unipay.payments.grpc.payment.SaleOutcome
import zw.co.unipay.payments.grpc.terminal.HeartbeatRequest
import zw.co.unipay.payments.grpc.terminal.HeartbeatResponse
import zw.co.unipay.payments.grpc.terminal.RegisterQrSigningKeyRequest
import zw.co.unipay.payments.grpc.terminal.RegisterQrSigningKeyResponse
import zw.co.unipay.payments.grpc.terminal.TerminalManagementServiceGrpc
import zw.co.unipay.payments.grpc.terminal.TerminalRegistrationRequest
import zw.co.unipay.payments.grpc.terminal.TerminalRegistrationResponse
import zw.co.unipay.payments.terminal.Endpoint
import kotlinx.coroutines.flow.Flow
import java.util.concurrent.TimeUnit

/**
 * gRPC client wrapper for talking to the payment switch.
 *
 * Uses blocking stubs for card authorisation (called from EMV kernel's AIDL thread),
 * and Kotlin coroutine stubs for streaming operations (QR payments).
 */
class SwitchClient(private val endpointProvider: () -> Endpoint?) {

    companion object {
        private const val TAG = "SwitchClient"
        // Thirty, matching what the screens count down from. It was twenty while the QR
        // screen waited thirty, so on that method the RPC gave up ten seconds before the
        // countdown the cashier was watching had finished.
        private const val AUTHORISE_DEADLINE_SECONDS = 30L
        private const val MANAGEMENT_DEADLINE_SECONDS = 15L
        // Short, because it is asked again: on a line that has died, the next try opens a new one.
        private const val CONFIRM_DEADLINE_SECONDS = 5L
    }

    private var currentEndpoint: Endpoint? = null
    private var currentChannel: ManagedChannel? = null

    /**
     * The channel for the endpoint the policy names right now.
     *
     * Held rather than rebuilt per call, and rebuilt rather than held forever: this was a `lazy`
     * over a constructor argument, which pinned the first address for the life of the process. A
     * fleet re-pointed at a new switch would have followed its policy only after a restart, which
     * for an unattended terminal means a site visit.
     */
    @Synchronized
    private fun channel(): ManagedChannel {
        val endpoint = endpointProvider()
            ?: throw IllegalStateException("No switch endpoint configured for this terminal")

        val existing = currentChannel
        if (existing != null && endpoint == currentEndpoint && !existing.isShutdown) return existing

        existing?.shutdown()
        Log.d(TAG, "Opening channel to ${endpoint.host}:${endpoint.port}")

        // TLS, verified against the device's trust store. This channel carries card
        // authorisations — PAN, expiry, the EMV cryptogram and the response that decides whether a
        // customer is charged. In plaintext all of that is readable by anything between the till
        // and the switch, and an authorisation response is forgeable by anything that can answer
        // faster than the switch.
        return ManagedChannelBuilder.forAddress(endpoint.host, endpoint.port)
            .useTransportSecurity()
            .build()
            .also {
                currentChannel = it
                currentEndpoint = endpoint
            }
    }

    private fun paymentStub(): PaymentServiceGrpc.PaymentServiceBlockingStub =
        PaymentServiceGrpc.newBlockingStub(channel())

    private fun paymentCoroutineStub(): PaymentServiceGrpcKt.PaymentServiceCoroutineStub =
        PaymentServiceGrpcKt.PaymentServiceCoroutineStub(channel())

    private fun terminalStub(): TerminalManagementServiceGrpc.TerminalManagementServiceBlockingStub =
        TerminalManagementServiceGrpc.newBlockingStub(channel())

    fun authorise(request: AcceptorAuthorisationRequest): AcceptorAuthorisationResponse {
        Log.d(TAG, "Sending authorisation: exchangeId=${request.header.exchangeId}")
        // Deliberately not withWaitForReady. That queued the call against a channel that could
        // not connect and let it run to the deadline, so every connection-level fault — wrong
        // host, dead port, untrusted certificate — arrived as an identical DEADLINE_EXCEEDED
        // after 20 seconds with the real cause discarded. A self-signed switch certificate went
        // undiagnosed that way, looking for all the world like the switch being down.
        //
        // Without it the RPC fails as soon as the connection does, carrying the cause, which is
        // what the UNAVAILABLE branch in SwitchIntegration was always written to expect.
        return paymentStub()
            .withDeadlineAfter(AUTHORISE_DEADLINE_SECONDS, TimeUnit.SECONDS)
            .authorise(request)
    }

    /**
     * Tells the switch that this till has the approval of a sale, and asks whether the sale is
     * completed. [exchangeId] is the authorisation's, or a mobile money payment's reference. Can be
     * asked again and again, and can be cancelled.
     */
    suspend fun confirmApproval(deviceId: String, exchangeId: String): SaleOutcome {
        Log.d(TAG, "Confirming approval: exchangeId=$exchangeId")
        return paymentCoroutineStub()
            .withDeadlineAfter(CONFIRM_DEADLINE_SECONDS, TimeUnit.SECONDS)
            .confirmApproval(
                ConfirmApprovalRequest.newBuilder().setDeviceId(deviceId).setExchangeId(exchangeId).build()
            )
            .outcome
    }

    /**
     * Ask the switch to reverse a card transaction whose authorisation got no answer.
     *
     * `accepted` means the switch has durably queued it and will retry the bank until it settles
     * — not that the bank has reversed it yet. A short deadline: this is retried by the caller,
     * and is often sent at exactly the moment the line to the switch is struggling.
     */
    fun reverse(request: AcceptorReversalRequest): AcceptorReversalResponse {
        Log.d(TAG, "Sending reversal: exchangeId=${request.exchangeId}, reason=${request.reason}")
        return paymentStub()
            .withDeadlineAfter(MANAGEMENT_DEADLINE_SECONDS, TimeUnit.SECONDS)
            .reverse(request)
    }

    /**
     * Open a server-streaming call for QR payment confirmation.
     * Returns a Flow that emits QrPaymentUpdate messages from the switch.
     * When the caller cancels the coroutine scope, the stream is closed,
     * signalling the switch to mark the payment as TIMED_OUT.
     */
    fun waitForQrPayment(request: QrPaymentRequest): Flow<QrPaymentUpdate> {
        Log.d(TAG, "Opening QR payment stream: ref=${request.paymentReference}")
        return paymentCoroutineStub().waitForQrPayment(request)
    }

    /**
     * Open a server-streaming call for push-initiated mobile money payment.
     * Returns a Flow that emits MobileMoneyPaymentUpdate messages from the switch.
     * When the caller cancels the coroutine scope (20s terminal timeout), the stream
     * is closed, signalling the switch to mark the payment as TIMED_OUT.
     */
    fun initiateMobileMoneyPayment(request: MobileMoneyPaymentRequest): Flow<MobileMoneyPaymentUpdate> {
        Log.d(TAG, "Opening mobile money payment stream: ref=${request.paymentReference}, mobile=${request.mobileNumber}")
        return paymentCoroutineStub().initiateMobileMoneyPayment(request)
    }

    /**
     * Open a server-streaming call for a cash out, cash in or balance enquiry on a customer's
     * mobile wallet. PENDING arrives once the switch has recorded it and sent it to the provider;
     * the outcome follows. Closing the stream before then leaves the provider's answer unknown.
     */
    fun initiateMobileMoneyBanking(request: MobileMoneyBankingRequest): Flow<MobileMoneyPaymentUpdate> {
        Log.d(TAG, "Opening mobile money banking stream: op=${request.operation}, " +
            "ref=${request.paymentReference}, mobile=${request.mobileNumber}")
        return paymentCoroutineStub().initiateMobileMoneyBanking(request)
    }

    /**
     * Open a server-streaming call for a crypto payment.
     *
     * The switch issues the receiving address and watches the chain; the till only
     * renders what comes back and waits. Cancelling the scope closes the stream,
     * which tells the switch nobody is watching for this payment any more.
     */
    fun initiateCryptoPayment(request: CryptoPaymentRequest): Flow<CryptoPaymentUpdate> {
        Log.d(TAG, "Opening crypto payment stream: ref=${request.paymentReference}")
        return paymentCoroutineStub().initiateCryptoPayment(request)
    }

    fun register(request: TerminalRegistrationRequest): TerminalRegistrationResponse {
        Log.d(TAG, "Registering terminal: ${request.deviceId}")
        return terminalStub()
            .withDeadlineAfter(MANAGEMENT_DEADLINE_SECONDS, TimeUnit.SECONDS)
            .register(request)
    }

    fun heartbeat(request: HeartbeatRequest): HeartbeatResponse {
        return terminalStub()
            .withDeadlineAfter(MANAGEMENT_DEADLINE_SECONDS, TimeUnit.SECONDS)
            .heartbeat(request)
    }

    fun registerQrSigningKey(request: RegisterQrSigningKeyRequest): RegisterQrSigningKeyResponse {
        Log.d(TAG, "Registering QR signing key: ${request.deviceId}")
        return terminalStub()
            .withDeadlineAfter(MANAGEMENT_DEADLINE_SECONDS, TimeUnit.SECONDS)
            .registerQrSigningKey(request)
    }

    fun shutdown() {
        // Take the channel and clear the state under the lock, then wait outside it. Draining a
        // channel takes seconds, and holding the monitor across that wait would park the EMV
        // kernel's binder thread in channel() for the duration — a dialog dismissed mid
        // authorisation is exactly when both happen at once.
        val open = synchronized(this) {
            val channel = currentChannel
            currentChannel = null
            currentEndpoint = null
            channel
        } ?: return

        try {
            open.shutdown().awaitTermination(5, TimeUnit.SECONDS)
        } catch (e: Exception) {
            Log.w(TAG, "Error shutting down gRPC channel", e)
            open.shutdownNow()
        }
    }

    /**
     * Close without waiting. For callers on a thread that must not block — Compose runs
     * onDispose on the main thread, and a channel whose transport is already dead takes the
     * full grace period to close politely, which is an ANR rather than a tidy shutdown.
     */
    @Synchronized
    fun shutdownNow() {
        val open = currentChannel ?: return
        currentChannel = null
        currentEndpoint = null
        open.shutdownNow()
    }
}
