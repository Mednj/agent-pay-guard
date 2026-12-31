"""A passkey made of software, for the tests. Unlike Windows Hello, it signs without asking anybody."""

import base64
import hashlib
import json
import secrets

import httpx
from common import GUARD
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec

ORIGIN = "http://localhost:" + GUARD.rsplit(":", 1)[1]
PRESENT, VERIFIED, HAS_CREDENTIAL = 0x01, 0x04, 0x40


def b64(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode()


class SoftPasskey:
    def __init__(self) -> None:
        self.key = ec.generate_private_key(ec.SECP256R1())
        self.id = secrets.token_bytes(32)

    def _client_data(self, kind: str, challenge: str, origin: str) -> bytes:
        return json.dumps({"type": kind, "challenge": challenge, "origin": origin, "crossOrigin": False}).encode()

    def _authenticator_data(self, flags: int) -> bytes:
        return hashlib.sha256(b"localhost").digest() + bytes([flags]) + bytes(4)

    def register(self, code: str) -> httpx.Response:
        answer = httpx.post(f"{GUARD}/passkey/challenge", data={"code": code})
        if answer.status_code != 200:
            return answer
        challenge = answer.json()["challenge"]
        data = self._authenticator_data(PRESENT | VERIFIED | HAS_CREDENTIAL)
        data += bytes(16) + len(self.id).to_bytes(2, "big") + self.id
        public = self.key.public_key().public_bytes(
            serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo
        )
        return httpx.post(
            f"{GUARD}/passkey",
            data={
                "challenge": challenge,
                "credential": b64(self.id),
                "public_key": b64(public),
                "authenticator_data": b64(data),
                "client_data": b64(self._client_data("webauthn.create", challenge, ORIGIN)),
            },
        )

    def sign(self, base: str, action: str, origin: str = ORIGIN, flags: int = PRESENT | VERIFIED) -> dict:
        """The form that the browser would send. base is a path such as /purchases/pur_1."""
        challenge = httpx.post(f"{GUARD}{base}/challenge", data={"action": action}).json()["challenge"]
        client = self._client_data("webauthn.get", challenge, origin)
        data = self._authenticator_data(flags)
        signature = self.key.sign(data + hashlib.sha256(client).digest(), ec.ECDSA(hashes.SHA256()))
        return {
            "challenge": challenge,
            "authenticator_data": b64(data),
            "client_data": b64(client),
            "signature": b64(signature),
        }

    def use(self, base: str, action: str) -> int:
        return httpx.post(f"{GUARD}{base}/{action}", data=self.sign(base, action), timeout=30).status_code
