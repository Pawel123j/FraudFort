"""Local-only demo identity provider: a throwaway RSA key, its JWKS, and one short-lived token.

For the local demo in docs/demo.md only. The orchestrator accepts these tokens only when it is
started with FRAUDFORT_JWT_ISSUER_URI / FRAUDFORT_JWT_JWK_SET_URI pointing at this local JWKS.
Keys live in a temp directory outside the repository and are never committed.

    uv run --no-project --with 'pyjwt[crypto]' python scripts/demo/demo_token.py \
        --sub demo-client-a --scope "transactions:write transactions:read"
"""

from __future__ import annotations

import argparse
import json
import pathlib
import tempfile
import time

import jwt
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import rsa
from jwt.algorithms import RSAAlgorithm

ISSUER = "https://issuer.demo.local/"
AUDIENCE = "fraudfort-api"


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--dir", default=str(pathlib.Path(tempfile.gettempdir()) / "fraudfort-demo"),
                        help="where the throwaway key and jwks/jwks.json are kept")
    parser.add_argument("--sub", default="demo-client-a", help="synthetic client id (JWT subject)")
    parser.add_argument("--scope", default="transactions:write transactions:read",
                        help="space-separated scopes; the demo needs no others")
    parser.add_argument("--ttl", type=int, default=900, help="token lifetime in seconds")
    args = parser.parse_args()

    home = pathlib.Path(args.dir)
    (home / "jwks").mkdir(parents=True, exist_ok=True)
    key_file = home / "key.pem"
    if key_file.exists():
        key = serialization.load_pem_private_key(key_file.read_bytes(), password=None)
    else:
        key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
        key_file.write_bytes(key.private_bytes(serialization.Encoding.PEM,
                                               serialization.PrivateFormat.PKCS8,
                                               serialization.NoEncryption()))
        key_file.chmod(0o600)

    jwk = json.loads(RSAAlgorithm.to_jwk(key.public_key()))
    jwk.update(kid="demo", use="sig", alg="RS256")
    (home / "jwks" / "jwks.json").write_text(json.dumps({"keys": [jwk]}))

    now = int(time.time())
    claims = {"iss": ISSUER, "aud": AUDIENCE, "sub": args.sub, "scope": args.scope,
              "iat": now, "exp": now + args.ttl}
    print(jwt.encode(claims, key, algorithm="RS256", headers={"kid": "demo"}))


if __name__ == "__main__":
    main()
