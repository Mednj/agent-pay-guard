# Security

## Who is trusted

| Part | Trusted? | Why |
|---|---|---|
| AI agent | No | Any page it reads can contain instructions for it |
| Shops | No | They write the titles, descriptions and prices |
| Payment provider | For the result of a payment | But its answer can get lost |
| Payment Guard | Yes | Plain code, no AI, holds the keys |
| The user with the approval code | Yes | |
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

## Approval page

The page needs the approval code, which is compared in constant time and locked for a minute after five wrong attempts. Everything written by the agent or a shop is escaped and labelled as unchecked. Freezing the agent needs no code, so it is one click. Unfreezing needs the code.
