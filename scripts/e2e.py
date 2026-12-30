"""End-to-end check: agent (real MCP client) -> MCP server -> Guard -> human approval -> switch -> card host.

Start the Guard with an empty data folder, GUARD_APPROVAL_CODE set, WATCH_SECONDS=1 and no Stripe key, then run:
python scripts/e2e.py
"""

import asyncio
import os
import re
import sys

import httpx
from common import GUARD, agent, human, set_price

CODE = os.environ["GUARD_APPROVAL_CODE"]


def check(label: str, condition: bool) -> None:
    print(("ok    " if condition else "FAIL  ") + label)
    if not condition:
        sys.exit(1)


async def main() -> None:
    async with agent() as call:

        async def status(purchase_id: str) -> dict:
            return await call("check_purchase", purchase_id=purchase_id)

        async def wait_for(purchase_id: str, wanted: str) -> dict:
            for _ in range(40):
                answer = await status(purchase_id)
                if answer["status"] == wanted:
                    return answer
                await asyncio.sleep(0.25)
            return answer

        tools = {t.name for t in (await call.session.list_tools()).tools}
        expected = {"search_products", "propose_purchase", "check_purchase", "withdraw_purchase", "get_limits"}
        check("agent has exactly five tools, and none pays", tools == expected)

        found = (await call("search_products", query="orbit"))["products"]
        check("search finds the game at 27.99", len(found) == 1 and found[0]["price_eur"] == "27.99")
        limits = await call("get_limits")
        check("agent can read its limits", limits["left_today_eur"] == "150.00" and limits["purchases_left_today"] == 3)

        order = {"merchant": found[0]["merchant"], "sku": found[0]["sku"], "reason": "<b>User asked for it</b>"}
        bought = await call("propose_purchase", max_price_eur="30.00", **order)
        check("proposal waits for the human", bought["status"] == "PENDING_APPROVAL")
        page = httpx.get(bought["approval_url"]).text
        check("approval page escapes the agent's text", "<b>User" not in page and "&lt;b&gt;User" in page)
        check("wrong code is refused", human(bought["id"], "approve", "WRONGCODE") == 403)
        check("still not paid", (await status(bought["id"]))["status"] == "PENDING_APPROVAL")

        human(bought["id"], "approve", CODE)
        done = await status(bought["id"])
        check("paid 27.99 after approval", done["status"] == "PAID" and done["paid_eur"] == "27.99")
        check("the shop confirmed the order", re.fullmatch(r"ORD-\w{8}", done["order"]) is not None)
        check("approving twice is refused", human(bought["id"], "approve", CODE) == 409)

        dashboard = httpx.get(GUARD).text
        check("dashboard shows the ISO 8583 exchange", "0200 | 2=411111******1111" in dashboard and "39=00" in dashboard)

        later = await call(
            "propose_purchase", merchant="demo-games", sku="ps5-lantern", max_price_eur="30", reason="price drop"
        )
        human(later["id"], "approve", CODE)
        check("waits while the price is 49.99", (await status(later["id"]))["status"] == "WAITING")
        set_price("ps5-lantern", 2900)
        done = await wait_for(later["id"], "PAID")
        check("buys by itself at 29.00 after the drop", done.get("paid_eur") == "29.00")

        mistake = await call("propose_purchase", merchant="demo-games", sku="ps5-tidal", max_price_eur="25", reason="")
        gone = await call("withdraw_purchase", purchase_id=mistake["id"])
        check("agent can take back its own proposal", gone["status"] == "WITHDRAWN")
        bad = await call("propose_purchase", merchant="demo-games", sku="ps5-tidal", max_price_eur="9.999", reason="")
        check("three decimals are refused", "error" in bad)
        check("all purchases are listed", len((await call("check_purchase"))["purchases"]) == 3)


asyncio.run(main())
