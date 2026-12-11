#!/usr/bin/env python3
"""Build an OTVPN1 bundle locally from a UTF-8 subscription or links file."""

import argparse
import getpass
import gzip
import hashlib
import secrets
import sys
import warnings
from pathlib import Path

from cryptography.hazmat.primitives.ciphers.aead import AESGCM


MAX_BYTES = 1024 * 1024
MAX_PASSWORD_LENGTH = 256
APP_KEY = "OneTapVPN OTVPN1 public bundle key"
ITERATIONS = 600_000


def build_bundle(content: bytes, password: str = "") -> bytes:
    if not content or len(content) > MAX_BYTES or not content.decode("utf-8-sig").strip():
        raise ValueError("Input must be nonempty UTF-8 and at most 1 MiB.")
    if len(password.encode("utf-16-le")) // 2 > MAX_PASSWORD_LENGTH:
        raise ValueError("Password exceeds 256 UTF-16 code units.")
    salt = secrets.token_bytes(16)
    nonce = secrets.token_bytes(12)
    header = b"OTVPN1" + bytes([bool(password)]) + salt + nonce
    key = hashlib.pbkdf2_hmac("sha256", (password or APP_KEY).encode("utf-8"), salt, ITERATIONS, dklen=32)
    encrypted = header + AESGCM(key).encrypt(nonce, gzip.compress(content, mtime=0), header)
    if len(encrypted) > MAX_BYTES:
        raise ValueError("The resulting bundle exceeds 1 MiB.")
    return encrypted


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("input", help="UTF-8 input file or - for stdin")
    parser.add_argument("-o", "--output", type=Path, default=Path("config.otvpn"))
    parser.add_argument("--password", action="store_true", help="prompt for a password without echoing it")
    args = parser.parse_args()
    try:
        if args.password:
            if not sys.stdin.isatty() and not sys.stderr.isatty():
                raise ValueError("Use a terminal for the password prompt.")
            with warnings.catch_warnings():
                warnings.simplefilter("error", getpass.GetPassWarning)
                password = getpass.getpass("Bundle password: ")
                repeated = getpass.getpass("Repeat password: ")
            if not password or password != repeated:
                raise ValueError("Passwords must match and cannot be empty.")
        else:
            password = ""
        if args.input == "-":
            content = sys.stdin.buffer.read(MAX_BYTES + 1)
        else:
            with Path(args.input).open("rb") as source:
                content = source.read(MAX_BYTES + 1)
        bundle = build_bundle(content, password)
        with args.output.open("xb") as target:
            target.write(bundle)
    except UnicodeError:
        parser.exit(1, "Input and password must be valid Unicode text.\n")
    except ValueError as error:
        parser.exit(1, f"{error}\n")
    except FileExistsError:
        parser.exit(1, "Destination already exists. Choose a different output file.\n")
    except getpass.GetPassWarning:
        parser.exit(1, "Could not read the password without echoing it. Use a terminal.\n")
    except OSError:
        parser.exit(1, "Could not read the input or write the bundle.\n")
    return 0


if __name__ == "__main__":
    sys.exit(main())
