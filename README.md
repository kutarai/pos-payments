# Payments

Taking money, on any terminal.

Card (EMV contact, contactless and magstripe), mobile money, QR and cash — the flow, the switch
conversation, the screens and the slip. Nothing in here knows what make of terminal it is running
on, and nothing in here knows what is being sold.

Used by two applications today: SynergyPOS, at the point of sale, and ProCity, which takes the
same payments on the same counter. It is a library rather than part of either because two
copies of a payment flow drift apart in exactly the places that cost money.

## What is in it

| Package | What it holds |
|---|---|
| `model` | `Money`, the `Payment` kinds, transaction type and status |
| `terminal` | The ports a terminal implements — identity, PIN pad, scanner, onboard printer (lines, rows, QR codes), and an optional customer-facing display — and the `Terminals` registry an application's start-up fills; also `HardwareSerial` (choosing a trustworthy serial from what a unit reports), `PinEncryptionScheme` and the terminal's identity snapshot |
| `card` | The EMV port, the `CardPaymentDriver` a screen drives and its registry, the drivers that guard or refuse it, TLV parsing, the flow rules every make shares, and `EmvConfiguration`: the one source of the AID table and CA public keys that each device library adapts for its own kernel |
| `switching` | gRPC to the payment switch, and the protos both sides share |
| `qr` | EMVCo QR payloads and the bitmap a customer scans |
| `cash` | `CashTender` — what is owed, what was handed over, what goes back |
| `ui` | The card screen and the payment dialogs (mobile money, QR, cash, crypto, banking). The QR and crypto dialogs also put their code on the terminal's customer display, if it has one, for exactly as long as they show it |

Printing — the Bluetooth and Wi-Fi Direct transports, printer settings, ESC/POS and the setup
screen — lives in the sibling `Printers` library (`../Printers`), which both hosts use directly.

## When a card sale is approved

The switch holds an approved purchase until the till says that it has the approval, and reverses it
when it has not heard so within a minute. So the card screen shows "Approved" only after the switch
has answered that the sale is completed. Between the two it shows "Confirming payment…" and asks every
two seconds until there is an answer. That is normally over at once; it is there for a line that drops.

The card screen and the mobile money dialog do this themselves. **A device library needs nothing for
it**: its driver calls `SwitchIntegration.performOnlineAuthorisation` and returns its result, as ever.
An application that calls a `CardPaymentDriver` without the card screen does not confirm, and the
switch then counts a sale as completed once its answer has gone out. A switch that is too old to ask for
a confirmation is not sent one.

Give the payment its receipt number, as `PaymentConfig.receiptNumber` or, for `CardPaymentActivity`,
`EXTRA_RECEIPT_NUMBER`. It goes with the sale to the switch and on to the merchant's settlement.

## Supporting a new terminal

A terminal is its own library, beside [CS20](../CS20) (Ciontek) and [Z108](../Z108) (ZCS SmartPos).
It implements `card.CardPaymentDriver`, and as much of `terminal` as the hardware has, and reads the
EMV tables from `EmvConfiguration` rather than keeping its own. It exposes
`zw.co.unipay.terminal.TerminalSupport`, under that same fully-qualified name in every device
library, and declares its vendor's manifest components in its own `AndroidManifest.xml`. The
application then registers it, once, at start-up, naming no vendor:

```kotlin
TerminalSupport.install(applicationContext, switchIntegration) { merchantConfigNow() }
```

`install` fills the two registries, `CardPaymentDrivers` and `Terminals`; every payment screen asks
them, so nothing above the driver changes. An application build depends on exactly one device
library. See either library's README for what `install` registers and why the two differ.

## Using it

Either include the build, or point a project directory at it:

```kotlin
// settings.gradle.kts
include(":payments")
project(":payments").projectDir = file("/path/to/shared/Payments/payments")
```

Applications that run on a terminal depend on that terminal's device library (`CS20` or `Z108`),
which exposes this as `api`.

## Building on its own

```
./gradlew :payments:assembleDebug :payments:testDebugUnitTest
```

The tests are the arithmetic, the wire formats and the rules that must not differ between makes of
terminal: cash tender, EMV QR payloads, switch requests and reversals, the EMV tables and TLV data,
the guarding and refusing card drivers, the `Terminals` registry, serial selection, the PIN
encryption scheme, the identity snapshot, and when a card sale counts as approved. They need no device, and they are the ones worth
running before anything reaches a counter.
