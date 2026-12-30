"""Signs the agent's requests with HTTP Message Signatures (RFC 9421), in the style of Visa's Trusted Agent Protocol."""

import base64
import hashlib
import secrets
import time
from pathlib import Path

from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
from cryptography.hazmat.primitives.serialization import load_der_private_key

LIFETIME_SECONDS = 60


def load_key(path: Path) -> Ed25519PrivateKey:
    """The Guard writes the key pair at first start, private key on the first line."""
    key = load_der_private_key(base64.b64decode(path.read_text().split()[0]), password=None)
    if not isinstance(key, Ed25519PrivateKey):
        raise ValueError("Not an Ed25519 key")
    return key


def signed_headers(key: Ed25519PrivateKey, agent: str, method: str, authority: str, path: str, body: bytes) -> dict:
    """Headers that prove who sent this exact request. Each one works once, for a minute."""
    created = int(time.time())
    lines = [f'"@method": {method}', f'"@authority": {authority}', f'"@path": {path}']
    covered = '"@method" "@authority" "@path"'
    headers = {}
    if body:
        digest = "sha-256=:" + base64.b64encode(hashlib.sha256(body).digest()).decode() + ":"
        headers = {"Content-Digest": digest, "Content-Type": "application/json"}
        lines.append(f'"content-digest": {digest}')
        covered += ' "content-digest"'
    tag = "agent-browser-auth" if method == "GET" else "agent-payer-auth"
    params = (
        f"({covered});created={created};expires={created + LIFETIME_SECONDS}"
        f';keyid="{agent}";alg="ed25519";nonce="{secrets.token_urlsafe(24)}";tag="{tag}"'
    )
    lines.append(f'"@signature-params": {params}')
    signature = base64.b64encode(key.sign("\n".join(lines).encode())).decode()
    return headers | {"Signature-Input": f"sig1={params}", "Signature": f"sig1=:{signature}:"}
