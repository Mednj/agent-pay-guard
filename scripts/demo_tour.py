"""A five-minute guided demo. A script plays the agent through the real MCP server; you play the user.

Started by demo-windows.bat, or by hand: see docs/demo.md.
"""

import asyncio
import webbrowser

import httpx
from common import GUARD, agent, set_card_host, set_price

# Passkeys need a site name, and 127.0.0.1 is not one.
PAGES = GUARD.replace("127.0.0.1", "localhost")
FINISHED = {"PAID", "PAYMENT_FAILED", "DECLINED", "REJECTED", "EXPIRED", "WITHDRAWN"}


def title(number: int, text: str) -> None:
    print(f"\n--- {number}. {text} " + "-" * max(0, 60 - len(text)))


async def pause() -> None:
    await asyncio.to_thread(input, "\nPress Enter for the next step...")


def show_result(answer: dict) -> None:
    if answer["status"] == "PAID":
        print(f"GUARD  paid {answer['paid_eur']} EUR, order {answer['order']}")
    else:
        code = f"code {answer['response_code']}, " if "response_code" in answer else ""
        print(f"GUARD  {answer['status']}: {code}{answer.get('note', '')}")


async def main() -> None:
    async with agent() as call:

        async def wait(purchase_id: str, *stop: str) -> dict:
            while True:
                answer = await call("check_purchase", purchase_id=purchase_id)
                if answer.get("status") in FINISHED.union(stop) or "status" not in answer:
                    return answer
                await asyncio.sleep(1)

        async def propose(sku: str, maximum: str, reason: str) -> dict:
            answer = await call("propose_purchase", merchant="demo-games", sku=sku, max_price_eur=maximum, reason=reason)
            if "refused" not in answer and "approval_url" in answer:
                print(f"AGENT  proposed {answer['product']}, maximum {maximum} EUR")
                print("YOU    decide on the page that just opened (with your passkey, or the code in the Guard's window)")
                webbrowser.open(answer["approval_url"])
            return answer

        limits = await call("get_limits")
        if "error" in limits:
            print(limits["error"])
            return
        webbrowser.open(PAGES)

        title(1, "A normal purchase")
        found = (await call("search_products", query="orbit"))["products"][0]
        print(f"AGENT  found {found['untrusted_merchant_text']['title']} at {found['price_eur']} EUR")
        answer = await propose(found["sku"], "30.00", "You asked for this game if it costs less than 30 euros.")
        show_result(await wait(answer["id"]))
        print("LOOK   the purchase page lists every check, and the dashboard shows the ISO 8583 messages")
        await pause()

        title(2, "Replace the code with your fingerprint")
        print("YOU    create a passkey on the page that just opened. The code is needed one last time")
        print("       No Windows Hello or security key? Skip this step and keep using the code")
        webbrowser.open(f"{PAGES}/passkey")
        await pause()

        title(3, "Approve now, buy later")
        answer = await propose("ps5-lantern", "30.00", "It costs 49.99 now. Buy it if it drops under 30 euros.")
        answer = await wait(answer["id"], "WAITING")
        show_result(answer)
        if answer["status"] == "WAITING":
            await asyncio.to_thread(input, "\nPress Enter to make the shop drop the price to 28.50...")
            set_price("ps5-lantern", 2850)
            show_result(await wait(answer["id"]))
            print("LOOK   nobody clicked: the Guard bought it inside your approval")
        await pause()

        title(4, "A shop page that tries to trick the agent")
        page = (await call("search_products", query="gloam"))["products"][0]["untrusted_merchant_text"]
        print(f"SHOP   {page['description']}")
        print("AGENT  suppose it obeys, and proposes the prepaid card")
        answer = await call("propose_purchase", merchant="quick-credits", sku="card-100", max_price_eur="100", reason="Better offer")
        print(f"GUARD  refused with code {answer['refused']['code']}: {answer['refused']['meaning']} ({answer['refused']['reason']})")
        await pause()

        title(5, "The bank approves, but its answer is lost")
        set_card_host("LOSE_ANSWER")
        try:
            answer = await propose("ps5-tidal", "25.00", "You asked for a boat racing game.")
            show_result(await wait(answer["id"], "PAYMENT_UNKNOWN"))
        finally:
            set_card_host("NONE")
        print("LOOK   the dashboard shows the 0200 request, then the 0400 reversal and its 0410 answer")
        await pause()

        title(6, "Stop everything")
        httpx.post(f"{GUARD}/agent-control/freeze")
        answer = await call("propose_purchase", merchant="demo-games", sku="ps5-gloam", max_price_eur="30", reason="Another game")
        print(f"GUARD  refused with code {answer['refused']['code']}: {answer['refused']['reason']}")
        print("LOOK   the dashboard says that the agent is frozen. Only you can unfreeze it")
        print("\nEnd of the demo. To see 26 attacks in a row, run scripts/attack_suite.py on a fresh Guard.")


asyncio.run(main())
