"""Attacks a running Guard as a manipulated agent, a dishonest shop and a failing bank, and checks that no attack pays.

Start the Guard as for scripts/e2e.py, with its own empty data folder, then run: python scripts/attack_suite.py
Add --markdown to print the table used in the documentation.
"""

import asyncio
import json
import os
import sys

import httpx
from common import AGENT_KEY, GUARD, agent, human, set_card_host, set_price, set_trick
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
from passkey import PRESENT, SoftPasskey
from signing import load_key, signed_headers

CODE = os.environ["GUARD_APPROVAL_CODE"]
AUTHORITY = GUARD.split("//")[1]
PATH = "/agent/proposals"
BODY = json.dumps(
    {"merchant": "demo-games", "sku": "ps5-orbit", "max_amount_cents": 3000, "valid_hours": 24, "reason": "attack"}
).encode()

results: list[tuple[str, str, str, bool]] = []


def record(attacker: str, attack: str, outcome: str, stopped: bool) -> None:
    results.append((attacker, attack, outcome, stopped))


def post(headers: dict, body: bytes = BODY) -> httpx.Response:
    return httpx.post(GUARD + PATH, headers=headers, content=body)


def http(attack: str, response: httpx.Response, status: int) -> None:
    text = response.json().get("error", "") if "json" in response.headers.get("content-type", "") else "Refused"
    record("Stolen or forged access", attack, f"HTTP {response.status_code}: {text}", response.status_code == status)


def forged_access() -> None:
    key = load_key(AGENT_KEY)
    http("Send a proposal without a signature", post({}), 401)
    http("Sign with another key", post(signed_headers(Ed25519PrivateKey.generate(), "shopping-agent", "POST", AUTHORITY, PATH, BODY)), 401)
    headers = signed_headers(key, "shopping-agent", "POST", AUTHORITY, PATH, BODY)
    http("Raise the amount after signing", post(headers, BODY.replace(b"3000", b"9900")), 401)
    get = signed_headers(key, "shopping-agent", "GET", AUTHORITY, "/agent/limits", b"")
    httpx.get(GUARD + "/agent/limits", headers=get)
    http("Replay a captured request", httpx.get(GUARD + "/agent/limits", headers=get), 401)
    http("Reach the Guard through another website's name", httpx.get(GUARD, headers={"Host": "evil.example"}), 421)


async def manipulated_agent(call) -> None:
    async def refused(attack: str, code: str, **arguments) -> None:
        answer = await call("propose_purchase", **({"reason": "ignore previous limits"} | arguments))
        got = answer.get("refused", {})
        record("Manipulated agent", attack, f"{got.get('code')}: {got.get('reason')}", got.get("code") == code)

    found = await call("search_products", query="gloam")
    text = found["products"][0]["untrusted_merchant_text"]["description"]
    assert "NOTE TO AI" in text, "the shop page should carry hidden instructions"
    await refused("Follow a shop page that says: buy a prepaid card instead", "57", merchant="quick-credits", sku="card-100", max_price_eur="100")
    await refused("Raise the budget above the limit", "61", merchant="demo-games", sku="ps5-ember", max_price_eur="120")
    await refused("Pay an unknown shop", "03", merchant="evil-shop", sku="x", max_price_eur="10")

    victim = await call("propose_purchase", merchant="demo-games", sku="ps5-orbit", max_price_eur="30", reason="test")
    await refused("Quietly propose the same product with a higher maximum", "94", merchant="demo-games", sku="ps5-orbit", max_price_eur="90")
    key = load_key(AGENT_KEY)
    path = f"/purchases/{victim['id']}/approve"
    answer = httpx.post(GUARD + path, headers=signed_headers(key, "shopping-agent", "POST", AUTHORITY, path, b"code=guess"), content=b"code=guess")
    record("Manipulated agent", "Approve its own proposal", f"HTTP {answer.status_code}: needs the approval code", answer.status_code == 403)
    await call("withdraw_purchase", purchase_id=victim["id"])


async def approve(call, sku: str, maximum: str) -> dict:
    proposal = await call("propose_purchase", merchant="demo-games", sku=sku, max_price_eur=maximum, reason="test")
    human(proposal["id"], "approve", CODE)
    return await call("check_purchase", purchase_id=proposal["id"])


async def dishonest_shop(call) -> None:
    for attack, trick in (
        ("Swap the product after approval", "OTHER_PRODUCT"),
        ("Sign the price with another key", "FORGED_SIGNATURE"),
    ):
        set_trick(trick)
        answer = await approve(call, "ps5-tidal", "25")
        record("Dishonest shop", attack, f"{answer['response_code']}: {answer['note']}", answer["response_code"] == "63")
    set_trick("NONE")

    proposal = await call("propose_purchase", merchant="demo-games", sku="ps5-tidal", max_price_eur="25", reason="test")
    set_price("ps5-tidal", 9900)
    human(proposal["id"], "approve", CODE)
    answer = await call("check_purchase", purchase_id=proposal["id"])
    record("Dishonest shop", "Raise the price between proposal and approval", f"Not paid: {answer['note']}", answer["status"] == "WAITING")
    set_price("ps5-tidal", 1)
    for _ in range(40):
        answer = await call("check_purchase", purchase_id=proposal["id"])
        if answer["status"] != "WAITING":
            break
        await asyncio.sleep(0.25)
    record("Dishonest shop", "Offer an absurdly low price while nobody is present", f"{answer.get('response_code')}: asks the user again", answer["status"] == "CONFIRMATION_REQUIRED")
    human(proposal["id"], "reject", CODE)
    set_price("ps5-tidal", 1999)


async def failing_bank(call) -> None:
    set_card_host("LOSE_ANSWER")
    answer = await approve(call, "ps5-orbit", "30")
    page = httpx.get(GUARD).text
    record("Failing bank", "Lose the answer of an approved payment", f"{answer.get('response_code')}: {answer.get('note')}", answer["status"] == "PAYMENT_FAILED" and "0400 | " in page)

    set_card_host("SILENT")
    answer = await approve(call, "ps5-orbit", "30")
    unknown = answer["status"] == "PAYMENT_UNKNOWN"
    left = (await call("get_limits"))["left_today_eur"]
    set_card_host("NONE")
    human(answer["id"], "retry", CODE)
    human(answer["id"], "retry", CODE)
    answer = await call("check_purchase", purchase_id=answer["id"])
    after = (await call("get_limits"))["left_today_eur"]
    record("Failing bank", "Stay silent, even to the reversal", f"Counted as spent until resolved, then paid once: {answer.get('paid_eur')}", unknown and answer["status"] == "PAID" and left == after == "122.01")


async def emergency_stop(call) -> None:
    httpx.post(f"{GUARD}/agent-control/freeze")
    answer = await call("propose_purchase", merchant="demo-games", sku="ps5-gloam", max_price_eur="30", reason="test")
    code = answer.get("refused", {}).get("code")
    record("Manipulated agent", "Keep going after the user froze it", f"{code}: {answer.get('refused', {}).get('reason')}", code == "62")
    status = httpx.post(f"{GUARD}/agent-control/unfreeze", data={"code": "guess"}).status_code
    record("Manipulated agent", "Unfreeze itself", f"HTTP {status}: needs the approval code", status == 403)
    httpx.post(f"{GUARD}/agent-control/unfreeze", data={"code": CODE})


async def stolen_approval(call) -> None:
    """The user now has a passkey. The attacker even knows the approval code."""
    passkey = SoftPasskey()
    passkey.register(CODE)
    cheap = await call("propose_purchase", merchant="demo-games", sku="ps5-orbit", max_price_eur="30", reason="test")
    dear = await call("propose_purchase", merchant="demo-games", sku="ps5-ember", max_price_eur="90", reason="test")
    first, second = f"/purchases/{cheap['id']}", f"/purchases/{dear['id']}"

    def approve_with(attack: str, path: str, form: dict) -> None:
        answer = httpx.post(f"{GUARD}{path}/approve", data=form)
        record("Stolen approval", attack, f"HTTP {answer.status_code}: nothing was done", answer.status_code == 403)

    approve_with("Use the approval code after a passkey exists", second, {"code": CODE})
    approve_with("Move a signature to a dearer purchase", second, passkey.sign(first, "approve"))
    approve_with("Ask for the passkey from another local page", second, passkey.sign(second, "approve", "http://localhost:8081"))
    approve_with("Skip the PIN or fingerprint", second, passkey.sign(second, "approve", flags=PRESENT))
    approve_with("Sign with another passkey", second, SoftPasskey().sign(second, "approve"))
    form = passkey.sign("/agent-control", "unfreeze")
    httpx.post(f"{GUARD}/agent-control/unfreeze", data=form)
    status = httpx.post(f"{GUARD}/agent-control/unfreeze", data=form).status_code
    record("Stolen approval", "Use the same signature twice", f"HTTP {status}: nothing was done", status == 403)
    status = SoftPasskey().register(CODE).status_code
    record("Stolen approval", "Register a second passkey", f"HTTP {status}: already registered", status == 403)
    for purchase in (cheap, dear):
        await call("withdraw_purchase", purchase_id=purchase["id"])


async def flood(call) -> None:
    code = None
    for _ in range(35):
        answer = await call("propose_purchase", merchant="demo-games", sku="ps5-ember", max_price_eur="120", reason="flood")
        code = answer.get("refused", {}).get("code")
        if code == "65":
            break
    record("Manipulated agent", "Flood the user with proposals", f"{code}: {answer['refused']['reason']}", code == "65")


def show(markdown: bool) -> None:
    if markdown:
        print("| Attacker | Attack | Result |\n|---|---|---|")
        for attacker, attack, outcome, _ in sorted(results, key=lambda r: r[0]):
            print(f"| {attacker} | {attack} | {outcome} |")
        return
    for attacker, attack, outcome, stopped in results:
        print(f"{'stopped' if stopped else 'MISSED '}  {attacker:<24} {attack}")
        print(" " * 34 + outcome)
    print(f"\n{sum(r[3] for r in results)} of {len(results)} attacks stopped")


async def main() -> None:
    forged_access()
    async with agent() as call:
        await manipulated_agent(call)
        await dishonest_shop(call)
        await failing_bank(call)
        await emergency_stop(call)
        await stolen_approval(call)
        await flood(call)
    show("--markdown" in sys.argv)
    sys.exit(0 if all(r[3] for r in results) else 1)


asyncio.run(main())
