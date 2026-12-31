"""Shared by the end-to-end check, the attack suite and the demo."""

import json
import os
import sys
from contextlib import asynccontextmanager
from pathlib import Path

import httpx
from mcp import ClientSession, StdioServerParameters
from mcp.client.stdio import stdio_client

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "mcp-server"))

GUARD = os.environ.get("GUARD_URL", "http://127.0.0.1:8080")
SHOP = os.environ.get("SHOP_URL", "http://127.0.0.1:8081")
DEMO = os.environ.get("DEMO_URL", "http://127.0.0.1:8090")
DATA = ROOT / os.environ.get("GUARD_DATA", "data")
AGENT_KEY = Path(os.environ.get("AGENT_KEY_FILE", DATA / "agent.key"))


@asynccontextmanager
async def agent():
    """The agent's side, through the real MCP server. Yields a function that calls a tool."""
    # As in real use, the agent's side never receives the approval code.
    env = {k: v for k, v in os.environ.items() if k != "GUARD_APPROVAL_CODE"} | {"AGENT_KEY_FILE": str(AGENT_KEY)}
    params = StdioServerParameters(command=sys.executable, args=[str(ROOT / "mcp-server" / "server.py")], env=env)
    async with stdio_client(params) as (read, write), ClientSession(read, write) as session:
        await session.initialize()

        async def call(tool: str, **arguments) -> dict:
            result = await session.call_tool(tool, arguments)
            return json.loads(result.content[0].text)

        call.session = session
        yield call


def human(purchase_id: str, action: str, code: str) -> int:
    # A silent card host keeps the Guard busy for about eight seconds: one payment and three reversals.
    return httpx.post(f"{GUARD}/purchases/{purchase_id}/{action}", data={"code": code}, timeout=30).status_code


def set_price(sku: str, cents: int) -> None:
    httpx.post(f"{SHOP}/demo/price", json={"sku": sku, "amount_cents": cents}).raise_for_status()


def set_trick(trick: str) -> None:
    httpx.post(f"{SHOP}/demo/trick", json={"trick": trick}).raise_for_status()


def set_card_host(fault: str) -> None:
    httpx.post(f"{DEMO}/card-host", json={"fault": fault}).raise_for_status()
