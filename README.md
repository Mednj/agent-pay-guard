# Agent Pay Guard

An AI agent that can buy things, and a payment control layer that decides whether it may.

The agent proposes a purchase. A human approves a maximum price. The **Payment Guard**, plain Java code with no AI in it, checks every rule, chooses a payment provider and pays.

In card terms: the agent can request a **card-not-present** purchase, but it goes through an **authorization layer** (limits, velocity, merchant categories) and a **payment switch** (provider limits, failover), with ISO 8583 response codes and reversals.

**Demo project: test money only.** It refuses Stripe live keys. The demo shops and games are invented.

[![Animated film: an AI agent wants to shop. The user keeps the card, approves one purchase with a fingerprint, the Payment Guard checks the rules, the provider and the bank authorise it, a trick is declined, and a lost payment is reversed](docs/demo.gif)](https://cdn.jsdelivr.net/gh/Mednj/agent-pay-guard@8fbffba/docs/demo.mp4)

**[Watch it with sound](https://cdn.jsdelivr.net/gh/Mednj/agent-pay-guard@8fbffba/docs/demo.mp4)** (1 min 22 s)

![The agent proposes through the MCP server, you approve a maximum, the Payment Guard authorizes, and the payment switch pays through the Stripe sandbox or an ISO 8583 test card host](docs/architecture.png)

## What it shows

| Question | Answer in this project |
|---|---|
| Who really approved it? | The human's passkey (Windows Hello, for example) signs the product, the shop, the maximum and the expiry date |
| What if the AI is tricked? | It can only propose. A hidden instruction on a shop page leads to a refusal, code 57 |
| What if the shop lies? | Prices are signed, and compared with what the human approved |
| What if the price drops tomorrow? | The Guard buys by itself, inside the approval and stricter limits |
| What if the bank's answer is lost? | It sends an ISO 8583 reversal. Without proof, the money counts as spent |
| What if a provider is down? | The switch tries the next one, but only when nothing was charged |
| Can anyone check afterwards? | Every decision and every rule result is in a hash-chained log |

The adversarial regression suite checks **26 defined scenarios** against a running Guard in CI. The build fails when a scenario does not meet its expected outcome. These checks cover the documented threat model, not every possible attack: [test scope and results](docs/security.md), [known limits](#known-limits).

![Dashboard with purchases, refusal codes, limits, the payment switch, ISO 8583 messages and the audit log](docs/dashboard.png)

## Try it

You need Java 17 or later and Python 3.10 or later.

**On Windows:** double-click `demo-windows.bat` for a guided demo of about five minutes. A script plays the agent through the real MCP server, and you play the user.

**On Linux or macOS:**

```
./gradlew installDist
python -m venv .venv && .venv/bin/pip install -r mcp-server/requirements.txt
GUARD_DATA=data-demo WATCH_SECONDS=2 build/install/agent-pay-guard/bin/agent-pay-guard
# in another terminal:
GUARD_DATA=data-demo .venv/bin/python scripts/demo_tour.py
```

The dashboard is at http://localhost:8080. The approval code is in the Guard's window and changes at each start. Type it by hand: Ctrl+C there stops the Guard.

### Approve with Windows Hello

Open http://localhost:8080/passkey and enter the approval code one last time. The browser then creates a passkey with Windows Hello, Touch ID or a security key. From then on **only the passkey can approve**, and the code no longer works.

Lost the passkey? Start the Guard once with `GUARD_RESET_PASSKEY=1`. Unpaid purchases that it approved are then refused.

### With Claude

Start the Guard (`start-windows.bat`, or `./gradlew run`), then add the MCP server to Claude Desktop's configuration, with your own paths:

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

The agent has five tools: search, propose, check, withdraw its own proposal, and read the limits. None of them pays.

## How a purchase works

1. The agent proposes a product with a maximum price. Its request is signed with its own key.
2. The Guard reads the title and price from the shop itself, not from the agent, and refuses early if a limit would be broken.
3. The human approves with a passkey, which signs a **mandate**: this product, this shop, this maximum, until this date, once. Before a passkey exists, a typed code approves.
4. The Guard asks the shop for a signed **quote** and checks it against the mandate and every limit. It also checks the passkey's signature again.
5. The switch picks a provider. The payment is written to the log, then sent.
6. If the price is above the maximum, the approval stays valid. The Guard asks for a new quote every 30 seconds and buys when the price is right.

### PSD2 dynamic linking

This project implements the idea behind **dynamic linking**, the PSD2 rule that ties a payment authentication to its amount and its payee ([RTS on strong customer authentication, article 5](https://www.legislation.gov.uk/eur/2018/389/article/5)). The passkey signs the shop and the maximum amount, and changing either breaks the signature.

It is an implementation of the principle, **not a compliant or certified solution**: [what matches and what does not](docs/payments.md#psd2-dynamic-linking).

The mandates are inspired by [AP2](https://github.com/google-agentic-commerce/AP2). This is not an AP2 implementation and is not compatible with it.

## Payment providers

| Provider | Used when | Notes |
|---|---|---|
| **Stripe sandbox** | `STRIPE_SECRET_KEY` is set to a sandbox key (`sk_test_` or `rk_test_`) | First choice. `STRIPE_PAYMENT_MODE=shared_token` pays with a token capped at the exact price, the idea behind [ACP](https://github.com/agentic-commerce-protocol/agentic-commerce-protocol)'s delegated payments |
| **ISO 8583 card host** | Always there, as second choice or on its own | Part of this project. It plays the issuing bank over TCP, with its own limits and test cards |

Two purchases approved in the Guard, as they appear in the Stripe sandbox. Claude proposed Tidal Racer:

![Stripe sandbox payments list: Tidal Racer (PS5) for 19.99 EUR and Orbit Salvage (PS5) for 27.99 EUR, both succeeded with the test card ending in 4242](docs/stripe-payments.png)

## Real offers from Deals Watcher

[Deals Watcher](https://github.com/Mednj/deals-watcher) is my app that finds deals on anything I search for on Leboncoin, Vinted and Dealabs. Connected to the Guard, its current deals become a shop, so the agent works with real offers.

1. In Deals Watcher, open **Settings, AI agent** and click **Create a key**.
2. Save the address and the key. On Windows, in a new terminal, then restart the Guard:

```
setx DEALS_URL "https://your-deals-watcher-address"
setx DEALS_TOKEN "the key"
```

Try: *"Show me my current deals, and propose the best one under 30 euros."*

The Guard follows the real price and pays **with test money**. These sellers cannot be paid through a sandbox, so the order says so and gives you the original link, where you buy it yourself. If Deals Watcher stops answering, nothing is bought at an old price.

## Settings

| Variable | Default |
|---|---|
| `STRIPE_SECRET_KEY` | none: uses the card host only |
| `STRIPE_PAYMENT_MODE` | `card` (or `shared_token`) |
| `STRIPE_TEST_PAYMENT_METHOD` | `pm_card_visa`. Use `pm_card_visa_chargeDeclined` to see a refusal |
| `TEST_CARD` | `active` (or `low-balance`, `blocked`, `expired`), for the card host |
| `DEALS_URL`, `DEALS_TOKEN` | none: Deals Watcher is off |
| `WATCH_SECONDS` | `30`, between two price checks |
| `GUARD_APPROVAL_CODE` | random at each start. Used until there is a passkey |
| `GUARD_RESET_PASSKEY` | none. `1` removes the passkey at start-up |
| `GUARD_DATA` | `data` |
| `GUARD_PORT`, `SHOP_PORT`, `SHOP2_PORT`, `DEALS_PORT` | `8080` to `8083` |
| `DEMO_PORT`, `CARD_HOST_PORT` | `8090`, `8583` |

Spending limits are in a file: copy `limits.example.properties` to `limits.properties`. If you change `GUARD_PORT` or `GUARD_DATA`, give the MCP server matching `GUARD_URL` and `AGENT_KEY_FILE` values.

## Documentation

- [Payments: authorization rules, PSD2 dynamic linking, switch, ISO 8583 messages, reversals](docs/payments.md)
- [Security: threat model, attack results, agent signatures](docs/security.md)
- [Demo script and interview questions](docs/demo.md)

## Known limits

- **Windows Hello does not show the amount.** You see it on the Guard's page, so a hacked Guard could show one amount and ask you to sign another.
- **Without a passkey, approval is weaker.** With the typed code, the log proves that the Guard recorded an approval, not that you signed it.
- **An agent with access to your files or screen is outside the protection.** It could read the Guard's keys, or see the code. It could not use your passkey without your fingerprint, face or PIN. Give it only the MCP servers.
- **The audit log detects edits, not a full rewrite.** Someone who controls the file can recompute every hash, or cut lines off the end.
- **The demo controls have no password.** Any program on the computer can change demo prices or break the test card host. They can never approve a purchase.
- **The card host is a simulation**, not a certified one, and it forgets its balances when it stops.
- **Shared payment tokens were only tested against a local imitation of Stripe.** Card mode was run by hand against Stripe's sandbox.

## Tests

```
./gradlew test
```

For the full chain, start the Guard with an empty data folder, `GUARD_APPROVAL_CODE` and `WATCH_SECONDS=1`, then run `scripts/e2e.py` or, on another empty folder, `scripts/attack_suite.py`, with the same variables. GitHub Actions runs all three.

## Code map

| Path | Role |
|---|---|
| `core/Policy.java` | Every spending rule, as pure functions |
| `core/PurchaseService.java` | Purchase life cycle, locking and automatic buying |
| `core/Mandate.java`, `Quote.java`, `Jws.java` | Signed approvals and offers |
| `core/Passkey.java` | Passkey signatures (WebAuthn) |
| `core/EventLog.java` | Audit log, and the only storage |
| `gateway/PaymentSwitch.java` | Provider choice, limits and circuit breaker |
| `gateway/StripeGateway.java` | Stripe sandbox |
| `iso/` | ISO 8583 messages, client and test card host |
| `web/` | Pages, agent API and signature checks |
| `shop/` | Demo shops and the Deals Watcher feed |
| `mcp-server/` | The agent's tools |

## Next

**Reconciliation.** Compare the Guard's log with the provider's own list of payments, and report every difference.

The Claude and Stripe logos in the diagram belong to their owners. This project is not affiliated with Anthropic, Stripe, Visa or Mastercard.
