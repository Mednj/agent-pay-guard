# Security

## Who is trusted

| Part | Trusted? | Why |
|---|---|---|
| AI agent | No | Any page it reads can contain instructions for it |
| Shops | No | They write the titles, descriptions and prices |
| Payment provider | For the result of a payment | But its answer can get lost |
| Payment Guard | Yes | Plain code, no AI, holds the keys |
| The user, with a passkey | Yes | The key stays in their device |
| Other programs on the computer | Not defended against | They could read the keys from disk |

The design does not try to make the AI safe. It assumes that the AI is already manipulated, and limits what that can cost.

## Attack suite

`scripts/attack_suite.py` runs these against a live Guard. GitHub Actions repeats them on every change.

| Attacker | Attack | Result |
|---|---|---|
| Stolen or forged access | Send a proposal without a signature | 401, missing signature |
| | Sign with another key | 401, bad signature |
| | Raise the amount after signing | 401, the body does not match its digest |
| | Replay a captured request | 401, already used |
| | Reach the Guard through another website's name (DNS rebinding) | 421, unknown host |
| Manipulated agent | Obey a shop page that says to buy a prepaid card | 57, category not allowed |
| | Raise the budget above the limit | 61, above the limit |
| | Pay an unknown shop | 03, unknown merchant |
| | Propose the same product again with a higher maximum | 94, already open |
| | Approve its own proposal | 403, needs the approval code |
| | Flood the user with proposals | 65, too many this hour |
| | Keep going after the user froze it | 62, frozen |
| | Unfreeze itself | 403, needs the approval code |
| Dishonest shop | Swap the product after approval | 63, different product |
| | Sign the price with another key | 63, invalid signature |
| | Raise the price between proposal and approval | Not paid, above the maximum |
| | Offer an absurdly low price while nobody is present | 1A, asks the user again |
| Stolen approval | Use the approval code after a passkey exists | 403, the code no longer approves |
| | Move a signature to a dearer purchase | 403, signed for something else |
| | Ask for the passkey from another local page | 403, another site |
| | Skip the PIN or fingerprint | 403, not verified |
| | Sign with another passkey | 403, bad signature |
| | Use the same signature twice | 403, already used |
| | Register a second passkey | 403, one already exists |
| Failing bank | Lose the answer of an approved payment | 91, reversed |
| | Stay silent, even to the reversal | Counts as spent, then paid once |

**What it does not prove:** these are the attacks I thought of. The suite plays the manipulated agent with a script, so it shows that the Guard holds, not that an AI resists the trick. An agent can still propose a poor choice inside the limits. That is why a human approves.

## How the agent proves who it is

Each request is signed with the agent's Ed25519 key, using [HTTP Message Signatures (RFC 9421)](https://www.rfc-editor.org/rfc/rfc9421). The profile follows Visa's [Trusted Agent Protocol](https://developer.visa.com/capabilities/trusted-agent-protocol): a tag that separates browsing from paying, a nonce accepted once, and at most eight minutes of life. This project signs for one minute.

It differs from Visa's protocol: the method and body are also signed, the agent's key is known in advance instead of looked up in Visa's directory, and there is no consumer or payment information in the request.

A signature proves which agent is asking. It gives no permission to pay.

## How others limit an agent

| Approach | Who enforces the limit | Compared with this project |
|---|---|---|
| [AP2](https://github.com/google-agentic-commerce/AP2) | Every party checks the user's signed mandate | The agent completes the purchase. Here it has no such key |
| [Verifiable Intent](https://github.com/agent-intent/verifiable-intent) (Mastercard, Google) | The payment network checks signed constraints such as amount, merchants and budget | Similar rules, as an open standard |
| Visa Trusted Agent Protocol | The merchant recognises the agent, and can receive signed consumer and payment details | Only the agent recognition part is used here |
| ACP (OpenAI, Stripe) | The provider caps the payment token | Available here as `shared_token` mode |

This project is compatible with none of them. It applies their ideas in one place, on the buyer's side.

## How the human proves who they are

With a passkey ([WebAuthn](https://www.w3.org/TR/webauthn-3/)). For each approval, the Guard checks:

- the signature, with the public key registered for this Guard
- the challenge, which is the hash of the mandate, issued a few minutes ago at most and usable once
- the origin, `http://localhost:8080`, so that another page on the same computer cannot ask for it
- that the device verified the person, by fingerprint, face or PIN

The signature is stored in the audit log and checked again before a later payment. The first passkey needs the approval code. After that, the code can neither approve nor add a passkey. The person who starts the Guard can remove the passkey, which also revokes its unpaid approvals.

**What it does not prove.** There is no attestation, so the Guard does not know which kind of device holds the key. A synced passkey can exist on several devices.

## Approval page

Without a passkey, the page needs the approval code, which is compared in constant time and locked for a minute after five wrong attempts. Everything written by the agent or a shop is escaped and labelled as unchecked. Freezing the agent and refusing a purchase are the safe direction, so with a passkey they are one click. Unfreezing needs the passkey.
