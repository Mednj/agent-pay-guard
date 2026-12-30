"""End-to-end check: agent (real MCP client) -> MCP server -> Guard -> human approval -> payment.

Start the Guard with an empty data folder and GUARD_APPROVAL_CODE set, then run: python scripts/e2e.py
"""

import asyncio
import json
import os
import re
import sys
from pathlib import Path

import httpx
from mcp import ClientSession, StdioServerParameters
from mcp.client.stdio import stdio_client

ROOT = Path(__file__).resolve().parent.parent
GUARD = os.environ.get("GUARD_URL", "http://127.0.0.1:8080")
SHOP = os.environ.get("SHOP_URL", "http://127.0.0.1:8081")
CODE = os.environ["GUARD_APPROVAL_CODE"]


def human(purchase_id: str, action: str, code: str = CODE) -> int:
    return httpx.post(f"{GUARD}/purchases/{purchase_id}/{action}", data={"code": code}).status_code


def set_price(sku: str, cents: int) -> None:
    httpx.post(f"{SHOP}/demo/price", json={"sku": sku, "amount_cents": cents}).raise_for_status()


def check(label: str, condition: bool) -> None:
    print(("ok    " if condition else "FAIL  ") + label)
    if not condition:
        sys.exit(1)


async def main() -> None:
    # As in real use, the agent's side never receives the approval code.
    env = {k: v for k, v in os.environ.items() if k != "GUARD_APPROVAL_CODE"}
    params = StdioServerParameters(command=sys.executable, args=[str(ROOT / "mcp-server" / "server.py")], env=env)
    async with stdio_client(params) as (read, write), ClientSession(read, write) as session:
        await session.initialize()

        async def call(tool: str, **arguments) -> dict:
            result = await session.call_tool(tool, arguments)
            return json.loads(result.content[0].text)

        tools = {t.name for t in (await session.list_tools()).tools}
        check("agent has exactly three tools", tools == {"search_products", "propose_purchase", "check_purchase"})

        found = await call("search_products", query="orbit")
        product = found["products"][0]
        check("search finds the game at 27.99", product["price_eur"] == "27.99")

        order = {"merchant": found["merchant"], "sku": product["sku"], "reason": "<b>User asked for it</b>"}
        bought = await call("propose_purchase", max_price_eur="30.00", **order)
        check("proposal waits for the human", bought["status"] == "PENDING_APPROVAL")

        page = httpx.get(bought["approval_url"]).text
        check("approval page escapes the agent's text", "<b>User" not in page and "&lt;b&gt;User" in page)
        check("wrong code is refused", human(bought["id"], "approve", "WRONGCODE") == 403)
        check("still not paid", (await call("check_purchase", purchase_id=bought["id"]))["status"] == "PENDING_APPROVAL")

        human(bought["id"], "approve")
        done = await call("check_purchase", purchase_id=bought["id"])
        check("paid 27.99 after approval", done["status"] == "PAID" and done["paid_price_eur"] == "27.99")
        check("the shop confirmed the order", re.fullmatch(r"ORD-\w{8}", done["order"]) is not None)
        check("approving twice is refused", human(bought["id"], "approve") == 409)

        later = await call(
            "propose_purchase", merchant=found["merchant"], sku="ps5-lantern", max_price_eur="30", reason="price drop"
        )
        human(later["id"], "approve")
        check("waits while the price is 49.99", (await call("check_purchase", purchase_id=later["id"]))["status"] == "WAITING")
        set_price("ps5-lantern", 2900)
        human(later["id"], "retry")
        check("buys at 29.00 after the drop", (await call("check_purchase", purchase_id=later["id"]))["paid_price_eur"] == "29.00")

        refused = await call(
            "propose_purchase", merchant=found["merchant"], sku="ps5-ember", max_price_eur="120", reason="too much"
        )
        check("above 100.00 is refused with code 61", refused["refused"]["code"] == "61")
        bad = await call("propose_purchase", merchant=found["merchant"], sku="ps5-tidal", max_price_eur="9.999", reason="")
        check("three decimals are refused", "error" in bad)

        check("no token, no access", httpx.get(f"{GUARD}/agent/purchases").status_code == 401)
        token = (ROOT / os.environ.get("GUARD_DATA", "data") / "agent.token").read_text().strip()
        headers = {"Authorization": f"Bearer {token}"}
        tidal = await call(
            "propose_purchase", merchant=found["merchant"], sku="ps5-tidal", max_price_eur="25", reason="token test"
        )
        stolen = httpx.post(f"{GUARD}/purchases/{tidal['id']}/approve", headers=headers, data={"code": ""})
        check("the agent's token cannot approve", stolen.status_code == 403)
        check("all purchases are listed", len((await call("check_purchase"))["purchases"]) == 4)


asyncio.run(main())
