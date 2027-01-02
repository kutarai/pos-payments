package zw.co.unipay.payments.ui

/**
 * How long a payment screen waits, in one place.
 *
 * These were three different numbers in three files — the card screen gave the switch twenty
 * seconds, mobile money twenty, QR thirty — for what is, from the counter's side, the same
 * wait: the money has left the terminal and the bank has not answered yet. A cashier who has
 * learned how long that takes on one method was learning the wrong number for the next.
 */
internal object PaymentWaits {

    /**
     * Waiting on the switch: an authorisation sent, an answer owed.
     *
     * Matches SwitchClient's own deadline, deliberately. A screen that counts past the deadline
     * shows a wait that cannot end in an answer, and one that counts short of it gives up on a
     * bank that was about to reply.
     */
    const val SWITCH_SECONDS = 30

    /**
     * What a card screen allows on top of [SWITCH_SECONDS] before it lets the cashier leave.
     *
     * The deadline is SwitchClient's and starts a moment after the screen's own count, so the
     * answer - also "no answer" - can come just after the count has reached nought.
     */
    const val SWITCH_GRACE_SECONDS = 5

    /**
     * Waiting on the switch to confirm an approved sale, before the cashier may leave.
     *
     * It takes a moment, unless the line has dropped. It is asked until it answers, also after this,
     * and whenever the line returns it has an answer: that the sale stands, or that it took too long
     * and the money goes back.
     */
    const val CONFIRM_SECONDS = 15

    /**
     * Waiting for a customer to present a card.
     *
     * The backstop, not the normal path: the driver has its own detect window and is expected
     * to answer first with something specific — a reader error, a code, a reason. This only
     * fires when the driver says nothing at all, so it has to outlast the driver's own bound
     * rather than expire alongside it. At one point both were thirty and they raced, and the
     * screen's generic "no card presented" won every time, throwing away the driver's answer.
     *
     * CS20 detects for 25 and gives up hard at 28, so this stays clear of both.
     */
    const val CARD_PRESENTATION_SECONDS = 30

    /**
     * Waiting for a crypto payment.
     *
     * Longer than the others on purpose, and it is the one wait that genuinely is a
     * different thing. The rest are a bank owing an answer. This one is a customer
     * unlocking a phone, opening a wallet, scanning, approving — and only then a
     * chain burying the transaction deeply enough to be money. Holding it to thirty
     * would give up on payments that were always going to arrive, while the customer
     * watched them arrive.
     */
    const val CRYPTO_SECONDS = 90
}
