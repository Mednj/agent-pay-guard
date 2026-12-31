"""Checks every passkey approval in an audit log, without the Guard and without any of its keys.

python scripts/verify_approvals.py [data/audit.log]
"""

import base64
import hashlib
import json
import sys

from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec, padding


def decode(text: str) -> bytes:
    return base64.urlsafe_b64decode(text + "=" * (-len(text) % 4))


def problem(claims: dict, proof: dict, passkey: dict) -> str:
    """Empty when the passkey signed exactly these claims."""
    client_data, data = decode(proof["client_data"]), decode(proof["authenticator_data"])
    client = json.loads(client_data)
    statement = json.dumps({"action": "approve"} | claims, separators=(",", ":"), ensure_ascii=False)
    if decode(client["challenge"]) != hashlib.sha256(statement.encode()).digest():
        return "the passkey signed something else"
    if client["type"] != "webauthn.get" or client["origin"] != passkey["origin"]:
        return "used on another site"
    if data[:32] != hashlib.sha256(b"localhost").digest() or data[32] & 0x05 != 0x05:
        return "no PIN or biometrics"
    key = serialization.load_der_public_key(decode(passkey["public_key"]))
    signed, signature = data + hashlib.sha256(client_data).digest(), decode(proof["signature"])
    try:
        if isinstance(key, ec.EllipticCurvePublicKey):
            key.verify(signature, signed, ec.ECDSA(hashes.SHA256()))
        else:
            key.verify(signature, signed, padding.PKCS1v15(), hashes.SHA256())
    except InvalidSignature:
        return "bad signature"
    return ""


def main(path: str) -> int:
    passkey, failures = None, 0
    with open(path, encoding="utf-8") as log:
        for line in log:
            event = json.loads(line.split("\t", 1)[1])
            if event["type"] == "PASSKEY_ADDED":
                passkey = event
            if event["type"] != "APPROVED":
                continue
            claims = json.loads(decode(event["mandate"].split(".")[1]))
            what = f"{claims['title']}, at most {claims['max_amount'] / 100:.2f} {claims['currency'].upper()}, {claims['aud']}"
            if "passkey" not in event:
                print(f"no passkey   {what} (approved with the code)")
                continue
            reason = problem(claims, event["passkey"], passkey)
            failures += bool(reason)
            print(f"{'INVALID' if reason else 'verified':<12} {what}{': ' + reason if reason else ''}")
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1] if len(sys.argv) > 1 else "data/audit.log"))
