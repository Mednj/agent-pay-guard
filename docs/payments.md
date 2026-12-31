# Payments

How a purchase is authorized, routed and paid. All amounts are test money.

## Three layers of limits

As in card payments, several parties say yes, and none relies on the others.

| Layer | Who decides | Limits by default |
|---|---|---|
| **Authorization** | The Guard, for the user | 100 EUR per purchase, 150 EUR per 24 hours, 300 EUR per 30 days, 3 purchases per 24 hours, allowed merchant categories |
| **Switch** | The Guard, for each provider | Stripe: 100 EUR per payment, 200 EUR per day. Card host: 150 and 300 EUR |
| **Issuer** | The test card host, for the card | 200 EUR per payment, 400 EUR per day, 10 payments per day, balance, blocked categories |

### Merchant categories

Each shop is registered in the Guard with a merchant category code (MCC, ISO 18245). A shop cannot change its own. Allowed by default: 5734 software, 5815 digital media, 5816 digital games, 5931 second-hand goods, 5942 books, 5945 toy and game shops. The demo shop that sells prepaid cards is 6540, stored value, and is refused.

### When the user is not present

After an approval, the Guard can buy later without a click. Then stricter limits apply:

- 50 EUR per payment
- 80 EUR in total since the user's last approval
- a price more than 80% below the one first seen is suspicious

Breaking one is not a refusal. The purchase asks the user again, with code `1A`, like a card terminal that asks for the PIN. The idea comes from the contactless rules in European law ([RTS on strong customer authentication, article 11](https://www.legislation.gov.uk/eur/2018/389/article/11)): 50 EUR per payment, and a cap of 150 EUR or five payments since the last authentication. This is an analogy, not a compliance claim.

## PSD2 dynamic linking

In European law, a remote electronic payment that needs strong customer authentication must be linked to its amount and payee: [Delegated Regulation 2018/389](https://www.legislation.gov.uk/eur/2018/389/article/5), known as the RTS, article 5. The Guard applies the same idea with a passkey.

The passkey signs a WebAuthn challenge, which is the SHA-256 hash of the mandate:

```
{"action":"approve","jti":"mnd_...","sub":"pur_...","aud":"demo-games","sku":"ps5-orbit",
 "title":"Orbit Salvage (PS5)","max_amount":3000,"currency":"eur","exp":1798763730}
```

| Principle in the RTS | In this project |
|---|---|
| Two independent elements: knowledge, possession, inherence (article 4) | The device that holds the key, plus a fingerprint, face or PIN. The Guard refuses a signature made without that second step |
| The payer sees the amount and the payee (article 5) | Both are on the approval page. Windows Hello itself does not repeat them |
| The authentication code is specific to the amount and the payee | The signature covers the shop and the **maximum** amount |
| Any change to them invalidates it | The hash changes, so the signature fails. It is checked at approval, then again at payment |
| When the final amount is not known yet | The RTS lets a card payer consent to a maximum amount to be blocked. Here too, the signature covers a maximum, but no funds are blocked |

**Why this is not compliance**

- These duties apply to payment service providers. The Guard is not one: it works for the buyer, before the provider's own authentication.
- The provider does not see this signature. A real bank would still apply its own 3-D Secure.
- Buying days later without you is closer to a merchant-initiated payment, which has its own rules.
- Nothing here has been audited or certified.

**Checking it yourself:** `python scripts/verify_approvals.py data/audit.log` verifies every passkey signature in the log, without the Guard and without its keys.

## Response codes

They follow the meaning of ISO 8583 data element 39.

| Code | Meaning here |
|---|---|
| 03 | Unknown merchant, or a quote from another one |
| 13 | Invalid amount or currency |
| 54 | Approval expired, or validity outside 1 hour to 30 days |
| 57 | Merchant category not allowed |
| 61 | Above an amount limit |
| 62 | The user froze the agent |
| 63 | Invalid signature, different product, or expired quote |
| 65 | Too many purchases, pending approvals or proposals |
| 91 | Provider down, or its answer was lost and the payment reversed |
| 92 | No provider accepts this payment |
| 94 | Quote already used, or product already in an open purchase |
| 1A | The user must confirm again |

The issuer can also answer 14, 51 and others of its own. Visa uses `1A` for the same purpose.

## Payment switch

For each payment, the switch looks at the providers in order and skips one when:

- the amount or currency is outside its limits
- its daily volume is reached
- it failed three times in a row, for the next minute (circuit breaker)

**It moves to the next provider only when nothing was charged.** A technical refusal can be rerouted. A bank's refusal is final: trying another provider would be shopping around for a yes. An unknown result is never rerouted, because the first provider may have charged.

## ISO 8583 messages

The card host speaks ISO 8583:1987 over TCP: a two-byte length, a four-digit message type, hexadecimal bitmaps, then the fields in ASCII. Real networks each have their own variant, so this one is close to them but compatible with none.

| Message | Use |
|---|---|
| 0200 / 0210 | Financial request and answer: authorizes and captures in one message |
| 0400 / 0410 | Reversal and answer |
| 0401 | Repeated reversal |
| 0800 / 0810 | Network test |

| Field | Content |
|---|---|
| 2, 14 | Test card number and expiry. The number is masked in every screen and log |
| 3 | Processing code, `000000` for a purchase |
| 4, 49 | Amount in cents, and currency 978 (euro) |
| 7, 11, 37 | Transmission time, trace number (STAN), retrieval reference (RRN) |
| 18 | Merchant category code |
| 22 | Entry mode, `812`: e-commerce |
| 32, 42 | Acquirer and merchant identifiers |
| 38, 39 | Authorization code and response code |
| 48 | Private data: marks the payment as agent-initiated and carries the mandate id |
| 90 | In a reversal, identifies the original message |

From the demo, a payment whose answer is lost:

```
sent      0200 | 2=411111******1111 | 4=000000001999 | 11=030422 | 18=5816 | 22=812 | ...
received  No answer (0200)
sent      0400 | 2=411111******1111 | 4=000000001999 | 11=030422 | 90=0200030422...
received  0410 | 11=030422 | 39=00 | ...
```

The STAN and RRN are derived from the payment's idempotency key. A retry carries the same references, and the host answers as it did the first time instead of charging again.

## When a payment gets no answer

A timeout does not mean the payment failed.

- **Card host:** the Guard sends a reversal, up to three times. Confirmed, nothing was charged and the switch may try another provider. Not confirmed, the result is unknown.
- **Stripe:** there is no reversal. The same request is repeated with the same idempotency key.

An unknown payment becomes `PAYMENT_UNKNOWN` and **counts as spent** until it is resolved. The log is written before the payment is sent, so a crash in the middle is recovered the same way. After 23 hours a retry is refused, because Stripe may have forgotten the key.

## If you work in payments

| Payments concept | In this project | The difference |
|---|---|---|
| **Card-not-present (CNP)** | Every purchase is e-commerce: no chip, no terminal, no PIN | Test cards only |
| **Authorization host** | The Guard | It works for the buyer, before the payment reaches the provider. The issuer still decides |
| **EMV cryptogram (ARQC)** | The signed mandate: proof bound to one purchase | An ARQC uses symmetric keys and covers an exact amount. The mandate and the passkey use public-key signatures and cover a maximum |
| **Tokenization** | Optional Stripe token, capped at the exact price for one hour | A provider token, not a network token from VTS or MDES |
| **Authorization and capture** | One step, a single-message flow | No separate capture, clearing or settlement |
| **3-D Secure** | A payment that needs a challenge is declined | Handling the challenge is not built |
| **SCA and dynamic linking (PSD2)** | A passkey signs the shop and the maximum | The principle, not compliance: [details](#psd2-dynamic-linking) |
| **PCI DSS** | Only published test card numbers, held by the card host client. No real card number is ever entered, stored or sent | With real cards, this part would be in scope |

You are the cardholder, the demo shop is the merchant, and Stripe is the PSP. The agent is a new role: it initiates the purchase without being the payer.

**Out of scope:** chargebacks, refunds, clearing, settlement and reconciliation. A "mandate" here is a signed purchase approval, as in AP2. It is not a SEPA Direct Debit mandate.
