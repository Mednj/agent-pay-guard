"""Plays the agent's part without an AI: searches, proposes one purchase, then waits for your decision."""

import asyncio
import json
import sys
import webbrowser
from pathlib import Path

from mcp import ClientSession, StdioServerParameters
from mcp.client.stdio import stdio_client

SERVER = Path(__file__).resolve().parent.parent / "mcp-server" / "server.py"
WAITING = {"PENDING_APPROVAL", "APPROVED", "PAYING"}


async def main() -> None:
    params = StdioServerParameters(command=sys.executable, args=[str(SERVER)])
    async with stdio_client(params) as (read, write), ClientSession(read, write) as session:
        await session.initialize()

        async def call(tool: str, **arguments) -> dict:
            result = await session.call_tool(tool, arguments)
            return json.loads(result.content[0].text)

        found = await call("search_products", query="orbit")
        if "error" in found:
            print(found["error"])
            return
        game = found["products"][0]
        print(f"AGENT  found {game['title']} at {game['price_eur']} EUR")

        purchase = await call(
            "propose_purchase",
            merchant=found["merchant"],
            sku=game["sku"],
            max_price_eur="30.00",
            reason="You asked for this game if it costs less than 30 euros.",
        )
        if "approval_url" not in purchase:
            print("GUARD  refused:", purchase.get("refused", purchase))
            return
        print("AGENT  proposed it with a maximum of 30.00 EUR")
        print("YOU    decide here:", purchase["approval_url"])
        webbrowser.open(purchase["approval_url"])

        while purchase["status"] in WAITING:
            await asyncio.sleep(2)
            purchase = await call("check_purchase", purchase_id=purchase["id"])
            if "status" not in purchase:
                print(purchase.get("error", purchase))
                return
        if purchase["status"] == "PAID":
            print(f"GUARD  paid {purchase['paid_price_eur']} EUR, order {purchase['order']}")
        else:
            print("GUARD  result:", purchase["status"], purchase.get("note", ""))


asyncio.run(main())
