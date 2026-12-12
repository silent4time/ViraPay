"""Sign an offline ViraPay 2.4 license. The phone checks it. No server is contacted.

    python3 issue_offline.py --device <64 hex sha256> --days 30
    python3 issue_offline.py --device <64 hex> --exp 1893456000

The private key is private.pem next to this file (or LICENSE_PRIVATE_KEY).
Never commit that file. The bytes signed are exactly:
    {"dev":"<device>","exp":<unix>,"v":2}
"""
import argparse
import base64
import json
import os
import re
import time

HERE = os.path.dirname(os.path.abspath(__file__))


def canonical(device: str, exp: int) -> bytes:
    if not re.fullmatch(r"[0-9a-f]{64}", device):
        raise ValueError("device must be 64 lowercase hex characters")
    if exp <= 0:
        raise ValueError("exp must be a positive unix time")
    raw = json.dumps({"dev": device, "exp": int(exp), "v": 2}, separators=(",", ":"), sort_keys=True)
    expect = '{"dev":"%s","exp":%d,"v":2}' % (device, int(exp))
    if raw != expect:
        raise RuntimeError("canonical form drifted")
    return raw.encode("ascii")


def b64u(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


def sign_token(private_key, device: str, exp: int) -> str:
    from cryptography.hazmat.primitives import hashes
    from cryptography.hazmat.primitives.asymmetric import ec

    raw = canonical(device, exp)
    sig = private_key.sign(raw, ec.ECDSA(hashes.SHA256()))
    return b64u(raw) + "." + b64u(sig)


def load_private_key(path: str):
    from cryptography.hazmat.primitives import serialization

    with open(path, "rb") as f:
        return serialization.load_pem_private_key(f.read(), password=None)


def main():
    p = argparse.ArgumentParser(description="Issue one offline ViraPay license")
    p.add_argument("--device", required=True, help="SHA-256 device id shown on the phone (64 hex)")
    p.add_argument("--days", type=int, help="validity from now, in days")
    p.add_argument("--exp", type=int, help="expiry as unix seconds (overrides --days)")
    p.add_argument("--key", default=os.environ.get("LICENSE_PRIVATE_KEY", os.path.join(HERE, "private.pem")))
    args = p.parse_args()
    if args.exp:
        exp = args.exp
    elif args.days and args.days > 0:
        exp = int(time.time()) + args.days * 86400
    else:
        p.error("pass --days or --exp")
    token = sign_token(load_private_key(args.key), args.device.strip().lower(), exp)
    print(token)


if __name__ == "__main__":
    main()
