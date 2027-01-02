package zw.co.unipay.payments.switching

import android.util.Log
import com.google.protobuf.ByteString
import zw.co.unipay.payments.card.AccountBalance
import zw.co.unipay.payments.card.CardTransactionType
import zw.co.unipay.payments.card.TerminalConfig
import zw.co.unipay.payments.grpc.payment.*
import io.grpc.Status
import io.grpc.StatusRuntimeException
import java.time.Instant
import java.util.UUID

/**
 * Orchestrates online authorisation via the payment switch.
 *
 * Called from [onOnlineProc] on the EMV kernel's binder thread.
 * All calls are synchronous/blocking.
 */
class SwitchIntegration(
    private val switchClient: SwitchClient,
    private val reversals: TerminalReversals = TerminalReversals(switchClient),
) {

    companion object {
        private const val TAG = "SwitchIntegration"

        /**
         * Transactions that are reversed when their authorisation goes unanswered. A withdrawal
         * the bank approved without the terminal hearing it is an account debited for cash that
         * was never handed over.
         */
        internal val REVERSED_ON_NO_ANSWER = setOf(CardTransactionType.CASH_WITHDRAWAL)

        /**
         * Failures after which nobody knows whether the switch acted. A refusal — an argument it
         * rejected, a call it does not have — is a definite no and needs nothing undone; these
         * may have reached the bank. Reversing one that did not is harmless: the bank declines a
         * reversal of nothing.
         */
        internal val UNKNOWN_OUTCOME = setOf(
            Status.Code.DEADLINE_EXCEEDED,
            Status.Code.UNAVAILABLE,
            Status.Code.UNKNOWN,
            Status.Code.INTERNAL,
            Status.Code.CANCELLED,
            Status.Code.ABORTED,
            Status.Code.DATA_LOSS,
        )

        internal fun shouldReverse(transactionType: CardTransactionType, code: Status.Code): Boolean =
            transactionType in REVERSED_ON_NO_ANSWER && code in UNKNOWN_OUTCOME
    }

    /**
     * Result of an online authorisation attempt, ready for
     * [EMVOptV2.importOnlineProcStatus].
     */
    data class OnlineProcResult(
        val status: Int,                   // 0=approved, 1=declined, 2=unable to go online
        val responseTags: Array<String>,
        val responseValues: Array<String>,
        val authorisationCode: String?,
        val displayMessage: String?,
        /**
         * The bank said yes. Not the same as having an [authorisationCode]: an approved balance
         * enquiry comes back with none, and neither does a bank that leaves the field empty.
         */
        val bankApproved: Boolean = false,
        /** What the bank says the account holds, when it said. */
        val balance: AccountBalance? = null,
        /** The authorisation got no answer and a reversal of it is on its way to the switch. */
        val reversalSent: Boolean = false,
    )

    /**
     * Build an ISO 20022 AcceptorAuthorisationRequest from EMV kernel data,
     * send it to the switch, and map the response for the EMV kernel.
     */
    fun performOnlineAuthorisation(
        terminalConfig: TerminalConfig,
        emvTlvData: Map<String, String>,
        pan: String,
        encryptedPinBlock: ByteArray?,
        dukptKsn: ByteArray?,
        cardEntryMode: String?,
        amount: Long,
        transactionType: CardTransactionType = CardTransactionType.PURCHASE,
    ): OnlineProcResult {
        val sale = CardSale.current
        // Outside the try, so a failure can still say which exchange it was reversing.
        var request: AcceptorAuthorisationRequest? = null
        return try {
            request = buildAuthorisationRequest(
                terminalConfig, emvTlvData, pan, encryptedPinBlock, dukptKsn, cardEntryMode, amount,
                transactionType, sale,
            )

            Log.d(TAG, "Authorisation request: PAN=${maskPan(pan)}, " +
                "type=${transactionType.switchCode}, amount=$amount, entry=$cardEntryMode")

            // What the issuer will recompute the cryptogram from. Logged in full because it is
            // the only artefact that explains a refused cryptogram, and because it carries no
            // PAN — 5A and 57 are not among the tags read into RAW_TLV.
            val kernelIcc = emvTlvData["RAW_TLV"].orEmpty()
            val icc = zw.co.unipay.payments.card.IccData.sanitise(kernelIcc)
            Log.d(TAG, "ICC data: kernel=${kernelIcc.length / 2}B sent=${icc.hex.length / 2}B" +
                (if (icc.droppedEmpty.isNotEmpty()) " droppedEmpty=${icc.droppedEmpty}" else "") +
                (icc.problem?.let { " PROBLEM=$it" } ?: ""))
            Log.d(TAG, "ICC kernel hex: $kernelIcc")
            if (icc.hex != kernelIcc) Log.d(TAG, "ICC sent hex:   ${icc.hex}")

            val response = switchClient.authorise(request)

            // emvResponseCode and displayMessage carry the reason. Logging only the verdict left
            // "DECL, authCode=" as the whole story, with nothing to say whether it was the amount,
            // the merchant category or an absent session.
            Log.d(TAG, "Authorisation response: ${response.result.response}, " +
                "authCode=${response.result.authorisationCode}, " +
                "emvResponseCode=${response.result.emvResponseCode}, " +
                "message=${response.displayMessage}")

            if (response.awaitsConfirmation && response.result.response == ResponseCode.APPR) {
                val exchangeId = request.header.exchangeId
                sale?.isCompleted = {
                    askUntilKnown { switchClient.confirmApproval(terminalConfig.deviceId, exchangeId) }
                }
            }

            mapResponse(response)

        } catch (e: StatusRuntimeException) {
            Log.e(TAG, "gRPC error: ${e.status}", e)
            // Distinguish "couldn't connect to switch" from "connected but slow".
            //   UNAVAILABLE / DNS / connection refused → switch offline.
            //   DEADLINE_EXCEEDED → connected but no response in time.
            //   anything else    → generic communication error.
            val msg = when (e.status.code) {
                io.grpc.Status.Code.UNAVAILABLE       -> "Bank offline"
                io.grpc.Status.Code.DEADLINE_EXCEEDED -> "Bank did not respond in time"
                // Include the gRPC status code + first 80 chars of the description
                // so the device-side error tells us why instead of just "Communication error".
                else -> "Communication error: ${e.status.code} ${e.status.description?.take(80) ?: ""}"
            }

            val sent = request
            val reversed = sent != null && shouldReverse(transactionType, e.status.code)
            if (reversed) {
                Log.w(TAG, "No answer to ${transactionType.switchCode} " +
                    "exchangeId=${sent!!.header.exchangeId} (${e.status.code}) — sending a reversal")
                reversals.send(reversalFor(sent, pan, terminalConfig, "terminal timeout: ${e.status.code}"))
            }

            OnlineProcResult(
                status = 2,
                responseTags = arrayOf("8A"),
                responseValues = arrayOf("3936"), // "96" = system malfunction (ASCII)
                authorisationCode = null,
                // The words the card screen classifies by come first and are unchanged.
                displayMessage = if (reversed) "$msg — the withdrawal is being reversed" else msg,
                reversalSent = reversed,
            )
        } catch (e: Exception) {
            Log.e(TAG, "Unexpected error during authorisation", e)
            OnlineProcResult(
                status = 2,
                responseTags = arrayOf("8A"),
                responseValues = arrayOf("3936"),
                authorisationCode = null,
                displayMessage = "System error"
            )
        }
    }

    /**
     * The reversal advice for an authorisation that went unanswered. It names the original by
     * the exchange id the switch recorded it under, and carries the PAN because the switch does
     * not keep one. Kept free of logging, like the request builder, so tests can call it.
     */
    internal fun reversalFor(
        original: AcceptorAuthorisationRequest,
        pan: String,
        config: TerminalConfig,
        reason: String,
    ): AcceptorReversalRequest = AcceptorReversalRequest.newBuilder()
        .setDeviceId(config.deviceId)
        .setMerchantId(config.merchantId)
        .setExchangeId(original.header.exchangeId)
        .setTransactionReference(original.transaction.transactionReference)
        .setPan(pan)
        .setAmount(original.transaction.amount)
        .setCurrency(original.transaction.currency)
        .setReason(reason)
        .build()

    // ── Build protobuf request from EMV data ──────────────────────────

    internal fun buildAuthorisationRequest(
        config: TerminalConfig,
        emvTlvData: Map<String, String>,
        pan: String,
        encryptedPinBlock: ByteArray?,
        dukptKsn: ByteArray?,
        cardEntryMode: String?,
        amount: Long,
        transactionType: CardTransactionType = CardTransactionType.PURCHASE,
        sale: CardSale? = null,
    ): AcceptorAuthorisationRequest {
        val exchangeId = UUID.randomUUID().toString()
        val now = Instant.now().toString()
        val transactionRef = "TXN${System.currentTimeMillis()}"

        // CVM method from tag 9F34 (CVM Results) or PIN block presence
        val cvmMethod = determineCvmMethod(emvTlvData["9F34"], encryptedPinBlock)

        // Card data from EMV tags
        val expiryDate = emvTlvData["5F24"]?.take(4) ?: ""   // YYMM
        val track2 = emvTlvData["57"] ?: ""
        val panSeqNo = emvTlvData["5F34"] ?: ""

        // The BER-TLV the issuer recomputes the cryptogram from — parsed rather than
        // forwarded. The kernel answers getTlvList with one entry per tag ASKED FOR, so every
        // tag the card did not supply comes back with length zero; shipping that verbatim sent
        // an empty Issuer Application Data and an empty ATC to an issuer being asked to verify
        // a cryptogram against them. See IccData.
        // Kept free of logging on purpose: this function is what the tests call to assert what
        // the issuer receives, and a Log call in here is not mocked on the JVM.
        val cleanIcc = zw.co.unipay.payments.card.IccData.forIssuer(emvTlvData["RAW_TLV"].orEmpty())
        val iccData = if (cleanIcc.isEmpty()) ByteArray(0) else hexToBytes(cleanIcc)

        // Map card entry mode string to protobuf enum
        val entryMode = when (cardEntryMode) {
            "ICC" -> CardDataEntryMode.CICC
            "NFC" -> CardDataEntryMode.ECTL_ENTRY
            "MCR" -> CardDataEntryMode.MGST_ENTRY
            else -> CardDataEntryMode.CICC
        }

        // Always send the ISO 4217 NUMERIC code (3 digits) so the switch
        // can't mis-parse alpha labels.
        //   - If config.currencyCode is already numeric ("840" / "0840"),
        //     strip a leading "0" to normalise to 3 digits.
        //   - If it came through as alpha ("USD"), translate.
        val currencyNumeric = run {
            val cc = config.currencyCode.uppercase()
            when {
                cc.length == 4 && cc.startsWith("0") && cc.drop(1).all { it.isDigit() } -> cc.drop(1)
                cc.length == 3 && cc.all { it.isDigit() } -> cc
                else -> when (cc) {
                    "USD" -> "840"
                    "ZWG" -> "924"
                    "ZWL" -> "932"
                    "ZAR" -> "710"
                    "EUR" -> "978"
                    "CNY", "RMB" -> "156"
                    "GBP" -> "826"
                    else  -> "840"
                }
            }
        }

        return AcceptorAuthorisationRequest.newBuilder().apply {
            confirmsApproval = sale != null && transactionType == CardTransactionType.PURCHASE

            header = MessageHeader.newBuilder().apply {
                messageFunction = "AUTQ"
                protocolVersion = "14.0"
                this.exchangeId = exchangeId
                creationDateTime = now
                // The switch reads its device identity from here. It read a terminal id for as
                // long as this said config.terminalId, and its device lookup never matched.
                initiatingPartyId = config.deviceId
            }.build()

            environment = Environment.newBuilder().apply {
                merchant = Merchant.newBuilder().apply {
                    id = config.merchantId
                    commonName = config.merchantName
                    categoryCode = config.merchantCategoryCode
                }.build()

                poi = PointOfInteraction.newBuilder().apply {
                    id = config.terminalId
                    this.deviceId = config.deviceId
                    this.terminalId = config.terminalId
                    this.serialNumber = config.serialNumber
                    addCardReadingCapabilities(CardReadingCapability.ICC)
                    addCardReadingCapabilities(CardReadingCapability.ECTL)
                    addCardReadingCapabilities(CardReadingCapability.MGST)
                    addCvmCapabilities(CvmCapability.NPIN)
                    addCvmCapabilities(CvmCapability.NOCV)
                }.build()

                card = CardData.newBuilder().apply {
                    this.pan = pan
                    cardSequenceNumber = panSeqNo
                    this.expiryDate = expiryDate
                    track2EquivalentData = track2
                }.build()

                cardholderAuth = CardholderAuthentication.newBuilder().apply {
                    method = cvmMethod
                    if (encryptedPinBlock != null) {
                        this.encryptedPinBlock = ByteString.copyFrom(encryptedPinBlock)
                        pinFormat = "ISO0"
                    }
                    // When the terminal used ServiceGetDukptPinBlock, attach the
                    // KSN so the switch tells its HSM to derive the matching
                    // per-transaction key instead of using the static MK/SK WK.
                    if (dukptKsn != null && dukptKsn.isNotEmpty()) {
                        this.dukptKsn = ByteString.copyFrom(dukptKsn)
                    }
                }.build()
            }.build()

            context = PaymentContext.newBuilder().apply {
                cardDataEntryMode = entryMode
            }.build()

            transaction = Transaction.newBuilder().apply {
                this.transactionType = transactionType.switchCode
                transactionDateTime = now
                transactionReference = transactionRef
                invoiceNumber = sale?.receiptNumber.orEmpty()
                currency = currencyNumeric
                // A balance enquiry moves nothing. Zero rather than whatever the caller held, so
                // a stale amount can never reach the bank looking like a debit.
                this.amount = if (transactionType.movesMoney) amount else 0L
                if (iccData.isNotEmpty()) {
                    iccRelatedData = ByteString.copyFrom(iccData)
                }
            }.build()
        }.build()
    }

    // ── Map switch response to EMV kernel format ──────────────────────

    private fun mapResponse(response: AcceptorAuthorisationResponse): OnlineProcResult {
        val result = response.result
        val emvResponseCode = result.emvResponseCode.ifEmpty { "3030" }

        val status = when (result.response) {
            ResponseCode.APPR -> 0  // Approved
            ResponseCode.DECL -> 1  // Declined
            ResponseCode.PRMS -> 0  // Partial approval (treat as approved for EMV kernel)
            ResponseCode.TECH -> 2  // Technical error — unable to go online
            else -> 2
        }

        return OnlineProcResult(
            status = status,
            responseTags = arrayOf("8A"),
            responseValues = arrayOf(emvResponseCode),
            authorisationCode = result.authorisationCode.ifEmpty { null },
            displayMessage = response.displayMessage.ifEmpty { null },
            bankApproved = result.response == ResponseCode.APPR || result.response == ResponseCode.PRMS,
            balance = balanceOf(response),
        )
    }

    /**
     * The balance in the response, or null when the bank sent none.
     *
     * Proto3 cannot tell an absent number from zero, so the currency decides: the switch sets it
     * whenever the bank returned a balance, and an account genuinely at zero still has one. A
     * ledger of zero is read as "not sent" — the switch's own convention for that field — since
     * showing a book balance of nothing is worse than showing none.
     */
    internal fun balanceOf(response: AcceptorAuthorisationResponse): AccountBalance? {
        if (response.balanceCurrency.isBlank()) return null
        return AccountBalance(
            available = response.availableBalance,
            ledger = response.ledgerBalance.takeIf { it != 0L },
            currency = response.balanceCurrency,
        )
    }

    // ── Helpers ───────────────────────────────────────────────────────

    private fun determineCvmMethod(
        cvmResults: String?,
        encryptedPinBlock: ByteArray?
    ): CvmMethod {
        // If we have an encrypted PIN block, it was online PIN
        if (encryptedPinBlock != null && encryptedPinBlock.isNotEmpty()) {
            return CvmMethod.ONLINE_PIN
        }

        // Parse CVM Results tag (9F34): first byte indicates the method performed
        if (cvmResults != null && cvmResults.length >= 2) {
            val cvmByte = try {
                cvmResults.substring(0, 2).toInt(16)
            } catch (_: Exception) { 0 }

            return when (cvmByte) {
                0x01, 0x02 -> CvmMethod.OFFLINE_PIN
                0x04 -> CvmMethod.ONLINE_PIN
                0x1E -> CvmMethod.SIGNATURE
                0x1F -> CvmMethod.NO_CVM_PERFORMED
                else -> CvmMethod.NO_CVM_PERFORMED
            }
        }

        return CvmMethod.NO_CVM_PERFORMED
    }

    private fun maskPan(pan: String): String {
        if (pan.length < 8) return "****"
        return "${pan.take(6)}${"*".repeat(pan.length - 10)}${pan.takeLast(4)}"
    }

    private fun hexToBytes(hex: String): ByteArray {
        val len = hex.length
        val data = ByteArray(len / 2)
        var i = 0
        while (i < len) {
            data[i / 2] = ((Character.digit(hex[i], 16) shl 4) +
                Character.digit(hex[i + 1], 16)).toByte()
            i += 2
        }
        return data
    }
}
