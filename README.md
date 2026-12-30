# Agent Pay Guard

An AI agent that can buy things, and a payment control layer that decides whether it may.

The agent proposes a purchase. A human approves a maximum price. The Guard, plain Java code with no AI in it, checks every rule and is the only part that can reach the payment provider.

In card terms: the agent can request a **card-not-present** purchase, but a separate authorization layer applies limits, velocity rules and duplicate checks, and answers with ISO 8583-style response codes.

**Demo project: test money only.** It refuses Stripe live keys. The shop and its games are invented.

![The agent proposes through the MCP server, you approve a maximum, and the Payment Guard checks the rules and pays through the Stripe sandbox](docs/architecture.png)

## How a purchase works

1. The agent searches the shop and proposes a product with a maximum price.
2. The Guard reads the title and price from the shop itself, not from the agent.
3. The human opens the approval page and enters the approval code.
4. The Guard signs a **mandate**: this product, this shop, this maximum, until this date, once.
5. It asks the shop for a signed **quote**, checks it against the mandate and the spending rules, then pays the quoted price.
6. If the price is too high, the approval stays valid and the purchase waits. For now, "Check price again" is a button.

The mandates are inspired by [AP2](https://github.com/google-agentic-commerce/AP2). This is not an AP2 implementation and is not compatible with it.

## If you work in payments

The closest equivalents to what you already know, and where they stop being equivalent:

| Payments concept | In this project | The difference |
|---|---|---|
| **Card-not-present (CNP)** | Every purchase is e-commerce: no chip, no terminal, no PIN | Sandbox only, with test cards |
| **Authorization host** | The Guard approves or declines each request | It works for the buyer, before the payment reaches the PSP. The issuer still makes its own decision |
| **ISO 8583 response codes (DE 39)** | Every refusal has one: 61, 65, 94... | Only the code meanings are reused. No ISO 8583 messages are exchanged |
| **Limits and velocity rules** | Amount per purchase, 30-day budget, purchases per day | Per user, not per card or BIN |
| **EMV cryptogram (ARQC)** | The signed mandate: proof bound to one purchase | An ARQC uses symmetric keys and covers an exact amount. The mandate uses ECDSA and covers a maximum |
| **Tokenization** | Optional Stripe token, capped at the exact price for one hour | A PSP token, not a network token from VTS or MDES |
| **Duplicate detection** | Idempotency key on the payment, single-use quotes | Replaces matching on STAN or RRN |
| **Timeout handling** | Unknown outcome counts as spent, then the same request is repeated | A card switch would usually send a reversal (0400) instead |
| **Authorization and capture** | Done in one step, close to a single-message flow | No separate capture, clearing or settlement logic |
| **3-D Secure** | A payment that needs a challenge is declined, as nobody is there to answer it | Handling the challenge is not built |
| **SCA and dynamic linking (PSD2)** | The planned passkey signs the shop and the maximum | Similar in spirit, not a compliance claim |
| **PCI DSS scope** | No card number is ever entered, stored or sent, only Stripe's test references | |

**Roles:** you are the cardholder, the fake shop is the merchant, and Stripe is the PSP. The agent is a new role: it initiates the purchase without being the payer.

**Out of scope:** chargebacks, refunds, clearing, settlement and reconciliation.

A "mandate" here has the AP2 meaning, a signed purchase approval. It is not a SEPA Direct Debit mandate.

## Run it

You need Java 17 or later and Python 3.10 or later.

```
./gradlew run            # Windows: gradlew.bat run
```

**On Windows, for a quick look:** double-click `start-windows.bat`. It builds the project and starts the Guard in its own window. Then connect an agent as shown below, or double-click `demo-windows.bat` for a script that plays the agent's part through the real MCP server.

The console shows the Guard's address and the approval code, which changes at each start. Type the code by hand: Ctrl+C there stops the Guard.

Then install the MCP server:

```
python -m venv .venv
.venv/bin/pip install -r mcp-server/requirements.txt      # Windows: .venv\Scripts\pip
```

Add it to Claude Desktop's configuration, with your own paths:

```json
{
  "mcpServers": {
    "agent-pay-guard": {
      "command": "C:\\path\\to\\agent-pay-guard\\.venv\\Scripts\\python.exe",
      "args": ["C:\\path\\to\\agent-pay-guard\\mcp-server\\server.py"]
    }
  }
}
```

Try: *"Find me the Orbit Salvage game and buy it if it costs less than 30 euros."*

To simulate a price drop:

```
curl -X POST http://127.0.0.1:8081/demo/price -d '{"sku":"ps5-lantern","amount_cents":2900}'
```

### With the Stripe sandbox

Without a key, payments go to a built-in simulator. To use Stripe, set `STRIPE_SECRET_KEY` to a sandbox key (`sk_test_` or `rk_test_`) before starting the Guard. To see a refusal, also set `STRIPE_TEST_PAYMENT_METHOD=pm_card_visa_chargeDeclined`.

### With shared payment tokens

Set `STRIPE_PAYMENT_MODE=shared_token` to pay the way [ACP](https://github.com/agentic-commerce-protocol/agentic-commerce-protocol), the protocol from OpenAI and Stripe, delegates payments. For each approved purchase, the Guard first gets a [shared payment token](https://docs.stripe.com/agentic-commerce/concepts/shared-payment-tokens) capped at the exact price and valid for one hour, then pays with that token instead of the card. The limit is then enforced twice: by the Guard, and by Stripe.

This covers ACP's delegated payment idea, not its checkout API. Stripe's sandbox helper plays the buyer's side and one Stripe account plays both roles; in production, the shop would charge the token itself. It is a Stripe preview feature and may need a [Stripe profile](https://docs.stripe.com/get-started/account/profile) on your account.

| Variable | Default |
|---|---|
| `STRIPE_SECRET_KEY` | none: uses the simulator |
| `STRIPE_PAYMENT_MODE` | `card` (or `shared_token`) |
| `STRIPE_TEST_PAYMENT_METHOD` | `pm_card_visa` |
| `GUARD_APPROVAL_CODE` | random at each start |
| `GUARD_PORT`, `SHOP_PORT` | `8080`, `8081` |
| `GUARD_DATA` | `data` |

If you change `GUARD_PORT`, `SHOP_PORT` or `GUARD_DATA`, give the MCP server matching `GUARD_URL`, `SHOP_URL` and `GUARD_AGENT_TOKEN_FILE` values.

## Authorization rules

Refusal codes follow the meaning of ISO 8583 response codes (data element 39). `00`, approved, is not shown: an approved purchase simply becomes `PAID`.

| Code | Refused because |
|---|---|
| 03 | Unknown merchant, or a quote from another one |
| 13 | Invalid amount or currency |
| 54 | Approval expired, or validity outside 1 hour to 30 days |
| 61 | Above 100 EUR per purchase, or 150 EUR over 30 days |
| 63 | Invalid signature, different product, or expired quote |
| 65 | More than 3 purchases a day, 5 pending approvals or 30 proposals an hour |
| 94 | Quote already used, or product already in an open purchase |

The limits are in `Policy.DEFAULT`.

## When a payment gets no answer

A timeout does not mean the payment failed. The purchase becomes `PAYMENT_UNKNOWN`, **counts as spent**, and can be retried with the same idempotency key, so the provider charges at most once. The event is written to disk before the call, so a crash in the middle is recovered the same way. After 23 hours a retry is refused, because Stripe may have forgotten the key.

## Audit log

`data/audit.log` is the only storage. Each line includes a hash of the one before, and the Guard refuses to start if the chain is broken.

## Known limits

- **The approval code is a stand-in for a passkey.** The Guard holds the mandate key, so a mandate proves that the Guard recorded an approval, not that the human signed it.
- **An agent with access to your files or screen is outside the protection.** It could read the signing key or see the code. Give it only the MCP server.
- **The audit log detects edits, not a full rewrite.** Someone who controls the file can recompute every hash, or cut lines off the end.
- **The automated tests use a local imitation of Stripe.** Card mode has also been run by hand against Stripe's sandbox. Shared payment tokens have not.

## Tests

```
./gradlew test
```

For the full chain, start the Guard with `GUARD_APPROVAL_CODE` set and an empty data folder, then run `scripts/e2e.py` with the same variable. CI runs both.

## Code map

| Path | Role |
|---|---|
| `core/Policy.java` | Spending rules, as pure functions |
| `core/PurchaseService.java` | Purchase life cycle and locking |
| `core/Mandate.java`, `Quote.java`, `Jws.java` | Signed approvals and offers |
| `core/EventLog.java` | Audit log and storage |
| `gateway/` | Stripe sandbox and simulator |
| `web/` | HTTP and approval page, separate from the rules |
| `shop/` | Fake merchant |
| `mcp-server/server.py` | The agent's three tools |

## Next: buying without you present

**Planned, not built yet.** Today, if the price is too high, you have to click "Check price again". The plan is to approve once and let the purchase happen later.

### Who does what

| Step | Who |
|---|---|
| Understand the request, find the product, propose it with your maximum | AI agent |
| Confirm the product, the maximum and the expiry date | You |
| Watch the price, check the rules, pay | Payment Guard |

The agent's job ends with the proposal. No AI is involved when money moves, so nothing written on a shop page can influence that moment.

### Automatic buying

A timer in the Guard will ask the shop for a new signed quote every few minutes, for each approved purchase that is waiting.

- Price above the maximum: keep waiting.
- Price at or below the maximum: run every check again, then pay once.
- Stop when the purchase is paid, cancelled or expired.

It only works while the Guard is running.

### Passkey approval

A passkey, such as Windows Hello, will replace the approval code. The challenge it signs will be derived from the product, the shop, the maximum and the expiry date, so changing any of them breaks the signature. The mandate will then prove that you approved it, not only that the Guard recorded an approval.

### Where the idea comes from

AP2 describes a "human not present" mode: the user signs limits in advance, and the purchase happens later within them. There is one deliberate difference. In AP2, the shopping agent completes the purchase with its own key, and the other parties check it against the user's limits. Here, the agent has no key, and the Guard completes the purchase.

### After that

- Demo dashboard: purchases, refusals with their codes, and the audit log
- Attack suite: hidden instructions, inflated prices, swapped merchants, replays

The Claude and Stripe logos in the diagram belong to their owners. This project is not affiliated with Anthropic or Stripe.
