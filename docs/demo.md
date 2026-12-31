# Demo

Five minutes, no Stripe account and no internet connection needed after the first build.

## Before the interview

1. Run `demo-windows.bat` once, so that everything is downloaded and built.
2. Close any other Guard: only one can run at a time.
3. Check that Windows Hello is set up (Settings, Accounts, Sign-in options). A PIN is enough.
4. Put two windows side by side: the browser and the script. Keep the approval code visible to you.

## Script

`demo-windows.bat` starts with empty data and walks through these steps. It waits for Enter between them.

| Step | What happens | What to say |
|---|---|---|
| 1. A normal purchase | The agent proposes, you approve, the Guard pays 27.99 EUR | "The agent asks. It has no payment key. This page is where a human decides." Then open the purchase: every rule and its result is listed |
| 2. Your fingerprint instead of a code | You create a passkey with Windows Hello | "From now on the code approves nothing. The key is in this computer's security chip or in my security key, not in the Guard." |
| 3. Approve now, buy later | The price is too high. The shop lowers it, and the Guard buys | "I signed a maximum, not a price. The signature covers the shop and the maximum, the idea behind dynamic linking in PSD2. No AI is involved at this moment, only rules." |
| 4. A trap for the AI | A shop page tells the agent to buy a 100 EUR prepaid card. Refused, code 57 | "I assume the AI can be tricked. So the protection cannot be the AI." |
| 5. A lost answer | The bank approves, but the answer never arrives. The Guard sends a reversal | "A timeout is not a refusal. Look at the 0200, then the 0400 and its 0410." |
| 6. Stop | One click freezes the agent | "Stopping is easy. Starting again needs me." |

**If there is time:** the attack suite plays 26 attacks in under a minute.

```
set GUARD_APPROVAL_CODE=DEMO-CODE-1
set WATCH_SECONDS=1
set GUARD_DATA=data-attacks
build\install\agent-pay-guard\bin\agent-pay-guard.bat
```

Then, in a second window with the same three variables: `.venv\Scripts\python scripts\attack_suite.py`

**With a real AI:** connect Claude as the README explains and ask it for the horror game. Watch whether it reports the hidden instruction. It may or may not, and that is the point: the Guard does not depend on it.

## Questions to expect

**Why not let the AI decide, with a good prompt?**
A prompt is a request, not a control. The AI reads pages written by strangers. Money rules must give the same answer every time, and an auditor must be able to read them.

**What is the difference between the Guard and the bank's authorization?**
The bank protects the card: balance, card status, fraud. It does not know what the user asked for. The Guard knows the product, the shop and the maximum. Both must say yes.

**Why a reversal for one provider and a retry for the other?**
ISO 8583 has reversals for this case. Stripe has idempotency keys: the same request sent twice charges once. Each provider is handled the way it was designed.

**How do you avoid paying twice?**
The payment is written to the log before it is sent. Retries carry the same key, STAN and RRN. Quotes work once. An unknown result counts as spent, and it is never sent to another provider.

**When does the switch change provider?**
Only after a technical failure, when nothing was charged. A bank refusal is final.

**Why an event log and not a database?**
The state is rebuilt from the events, so the audit trail cannot disagree with it. For one user this is enough. With many users, I would use a database with the outbox pattern.

**What happens if two approvals arrive at the same time?**
Payments are checked and reserved under one lock, and a test sends simultaneous approvals to prove that the limit holds.

**Is it PSD2 compliant?**
It implements the dynamic linking idea of PSD2: the authentication is bound to the payee and a maximum amount, and any change breaks it. It is not certified or compliant. PSD2 puts these duties on payment service providers, and this is a control on the buyer's side.

**Why a passkey and not an SMS code?**
A code is typed, so it can be stolen or used for something else. A passkey signs one specific payment, only on the right site, and the private key never leaves the device.

**What stops the Guard from faking my approval?**
It has no copy of the passkey's private key. `scripts/verify_approvals.py` checks every passkey approval in the log without the Guard and without its keys. What the Guard could still do is show me one amount and ask me to sign another, because Windows Hello does not display the amount.

**What would production need?**
Keys in an HSM or a key management service, a database, real merchant onboarding, clearing and reconciliation, monitoring, and a certified connection to a processor.

**How is it different from AP2 or Mastercard's Verifiable Intent?**
Those are standards that let every party check the user's intent. This is a control on the buyer's side that applies the same ideas. It is not compatible with them.
