#!/usr/bin/env python3
"""VM-side harvester for piko MegaMedia manifests (features P/U).

Reads a sealed manifest exported by MegaMedia.exportSealedManifest() on the
phone, downloads the media blobs it lists WITHOUT any X credential, decrypts
XChat blobs (libsodium secretstream XChaCha20-Poly1305, keyed by the
conversation key / ckey from the manifest), verifies plaintext_sha256 when the
manifest carries it, zips the results, and wipes ckeys from memory.

Honest status (see piko-media-chat-tanpa-kuota-2026-12-18.md):
  * Spike 1 UNPROVEN: whether ton.x.com serves a private xchat_media blob with
    no X session. A 401/403 here is reported as exactly that spike failing.
    This tool never asks for, accepts, or sends cookies/auth headers; the
    honest fallbacks are official X API OAuth or a user login on the VM.
  * Spike 2 UNPROVEN: the exact secretstream plaintext chunk size. Decryption
    auto-trials [1024, 4096, 8192, 16384, 65536, 262144]; a piko-produced test
    vector (--spike-test-vector) must confirm which one X actually uses.
  * The phone-side post-decryption hook does not exist yet, so real manifests
    currently carry an EMPTY ckeyVersions array: legacy/twimg media harvests
    fine, xchat blobs cannot be decrypted until that hook lands. Nothing here
    invents a key.

Sealed-manifest format (deviation from the report's X25519 sealed box, because
Android platform crypto has no such primitive): ephemeral ECDH P-256 +
HKDF-SHA256(info="piko-mega-manifest-v1", zero salt) + AES-256-GCM, JSON with
ephemeral_pubkey_spki_b64 / iv_b64 / ciphertext_b64. Mirrors MegaMedia.java.

No secret is hardcoded. The VM private key is read from a PEM file you own.
"""

from __future__ import annotations

import argparse
import base64
import gc
import hashlib
import json
import os
import sys
import time
import urllib.error
import urllib.request
import zipfile
from pathlib import Path

CHUNK_CANDIDATES = [1024, 4096, 8192, 16384, 65536, 262144]
HEADER_BYTES = 24   # crypto_secretstream_xchacha20poly1305_HEADERBYTES
ABYTES = 17         # crypto_secretstream_xchacha20poly1305_ABYTES
HKDF_INFO = b"piko-mega-manifest-v1"
USER_AGENT = "piko-xchat-manifest-harvest/1"


def die(message: str) -> "SystemExit":
    print(f"error: {message}", file=sys.stderr)
    return SystemExit(2)


# --------------------------------------------------------------------- crypto

def load_cryptography():
    try:
        from cryptography.hazmat.primitives import hashes, serialization
        from cryptography.hazmat.primitives.asymmetric import ec
        from cryptography.hazmat.primitives.ciphers.aead import AESGCM
        from cryptography.hazmat.primitives.kdf.hkdf import HKDF
    except ImportError:
        raise die(
            "python package 'cryptography' is required for sealed manifests "
            "(pip install cryptography); refusing to guess at the crypto"
        )
    return hashes, serialization, ec, AESGCM, HKDF


def load_nacl_bindings():
    try:
        import nacl.bindings as bindings
    except ImportError:
        return None
    return bindings


def cmd_keygen(args: argparse.Namespace) -> int:
    hashes, serialization, ec, _aesgcm, _hkdf = load_cryptography()
    private_key = ec.generate_private_key(ec.SECP256R1())
    pem = private_key.private_bytes(
        serialization.Encoding.PEM,
        serialization.PrivateFormat.PKCS8,
        serialization.NoEncryption(),
    )
    path = Path(args.private)
    if path.exists() and not args.force:
        raise die(f"{path} already exists (use --force to overwrite the VM key)")
    path.write_bytes(pem)
    os.chmod(path, 0o600)
    spki = private_key.public_key().public_bytes(
        serialization.Encoding.DER,
        serialization.PublicFormat.SubjectPublicKeyInfo,
    )
    print(f"VM private key written to {path} (mode 600). Keep it on the VM only.")
    print("VM public key (SPKI base64) - paste this into piko for exportSealedManifest:")
    print(base64.b64encode(spki).decode())
    return 0


def open_sealed_manifest(sealed: dict, private_pem_path: str) -> dict:
    hashes, serialization, ec, AESGCM, HKDF = load_cryptography()
    private_key = serialization.load_pem_private_key(
        Path(private_pem_path).read_bytes(), password=None
    )
    ephemeral = serialization.load_der_public_key(
        base64.b64decode(sealed["ephemeral_pubkey_spki_b64"])
    )
    shared = private_key.exchange(ec.ECDH(), ephemeral)
    aes_key = HKDF(
        algorithm=hashes.SHA256(), length=32, salt=None, info=HKDF_INFO
    ).derive(shared)
    plaintext = AESGCM(aes_key).decrypt(
        base64.b64decode(sealed["iv_b64"]),
        base64.b64decode(sealed["ciphertext_b64"]),
        None,
    )
    del shared, aes_key
    gc.collect()
    return json.loads(plaintext.decode("utf-8"))


def load_manifest(path: str, private_pem_path: str | None) -> dict:
    data = json.loads(Path(path).read_text(encoding="utf-8"))
    if data.get("schema") == "piko.mega.sealed-manifest/1":
        if not private_pem_path:
            raise die("sealed manifest needs --private <vm_key.pem> (see keygen)")
        return open_sealed_manifest(data, private_pem_path)
    if data.get("schema") == "piko.mega.manifest/1":
        print(
            "warning: plaintext manifest. If it ever carries ckeys this is a "
            "group key in the clear - prefer the sealed export.",
            file=sys.stderr,
        )
        return data
    raise die(f"unrecognised manifest schema: {data.get('schema')!r}")


# --------------------------------------------------------------- secretstream

def secretstream_decrypt(blob: bytes, ckey: bytes, chunk_size: int, bindings) -> bytes:
    """Decrypt one secretstream blob at an assumed plaintext chunk size.

    Raises on any authentication failure, truncation, or a missing final tag,
    so a wrong chunk size fails loudly instead of yielding garbage.
    """
    if len(blob) <= HEADER_BYTES:
        raise ValueError("blob too short for a secretstream header")
    header, rest = blob[:HEADER_BYTES], blob[HEADER_BYTES:]
    state = bindings.crypto_secretstream_xchacha20poly1305_state()
    bindings.crypto_secretstream_xchacha20poly1305_init_pull(state, header, ckey)
    out = bytearray()
    pos = 0
    while pos < len(rest):
        take = min(chunk_size + ABYTES, len(rest) - pos)
        chunk = rest[pos:pos + take]
        plaintext, tag = bindings.crypto_secretstream_xchacha20poly1305_pull(state, chunk)
        out += plaintext
        pos += take
        if tag == bindings.crypto_secretstream_xchacha20poly1305_TAG_FINAL:
            if pos != len(rest):
                raise ValueError("trailing bytes after secretstream final tag")
            return bytes(out)
    raise ValueError("secretstream ended without a final tag (wrong chunk size?)")


def secretstream_decrypt_auto(blob: bytes, ckey: bytes, bindings) -> tuple[bytes, int]:
    """Trial every candidate chunk size; return (plaintext, chunk_size)."""
    errors = []
    for chunk_size in CHUNK_CANDIDATES:
        try:
            return secretstream_decrypt(blob, ckey, chunk_size, bindings), chunk_size
        except Exception as exc:  # auth failure is the expected wrong-size signal
            errors.append(f"{chunk_size}: {exc}")
    raise ValueError("no chunk size decrypted the blob (" + "; ".join(errors) + ")")


def secretstream_encrypt(plaintext: bytes, ckey: bytes, chunk_size: int, bindings) -> bytes:
    state = bindings.crypto_secretstream_xchacha20poly1305_state()
    header = bindings.crypto_secretstream_xchacha20poly1305_init_push(state, ckey)
    out = bytearray(header)
    pos = 0
    while True:
        chunk = plaintext[pos:pos + chunk_size]
        pos += len(chunk)
        final = pos >= len(plaintext)
        tag = (
            bindings.crypto_secretstream_xchacha20poly1305_TAG_FINAL
            if final
            else bindings.crypto_secretstream_xchacha20poly1305_TAG_MESSAGE
        )
        out += bindings.crypto_secretstream_xchacha20poly1305_push(state, chunk, tag=tag)
        if final:
            return bytes(out)


def cmd_spike_test_vector(args: argparse.Namespace) -> int:
    bindings = load_nacl_bindings()
    if bindings is None:
        raise die(
            "PyNaCl is required for secretstream work (pip install PyNaCl); "
            "chunk-size spike cannot run without libsodium bindings"
        )
    if args.vector_file:
        # Real spike: a blob produced by piko/X plus its ckey. Which candidate
        # chunk size (if any) opens it is the answer spike 2 needs.
        if not args.vector_key_b64:
            raise die("--vector-file needs --vector-key-b64 <ckey base64>")
        blob = Path(args.vector_file).read_bytes()
        ckey = base64.b64decode(args.vector_key_b64)
        try:
            plaintext, chunk_size = secretstream_decrypt_auto(blob, ckey, bindings)
        except ValueError as exc:
            print(f"SPIKE FAIL: {exc}")
            return 1
        finally:
            del ckey
            gc.collect()
        digest = hashlib.sha256(plaintext).hexdigest()
        print(f"SPIKE PASS: chunk_size={chunk_size} plaintext={len(plaintext)}B sha256={digest}")
        if args.vector_sha256:
            ok = digest == args.vector_sha256.lower()
            print("plaintext_sha256 match:", ok)
            return 0 if ok else 1
        return 0

    # Synthetic self-test: proves the auto-trial machinery identifies the chunk
    # size for every candidate. This does NOT prove which size X uses.
    plaintext = os.urandom(300_000)
    expected = hashlib.sha256(plaintext).hexdigest()
    failures = 0
    for chunk_size in CHUNK_CANDIDATES:
        ckey = bindings.crypto_secretstream_xchacha20poly1305_keygen()
        blob = secretstream_encrypt(plaintext, ckey, chunk_size, bindings)
        try:
            recovered, found = secretstream_decrypt_auto(blob, ckey, bindings)
            ok = found == chunk_size and hashlib.sha256(recovered).hexdigest() == expected
        except ValueError:
            ok = False
        finally:
            del ckey
            gc.collect()
        print(f"chunk_size={chunk_size}: {'ok' if ok else 'FAIL'}")
        failures += 0 if ok else 1
    print(
        "synthetic vector only - X's real chunk size stays UNPROVEN until a "
        "piko-produced blob is trialled with --vector-file."
    )
    return 1 if failures else 0


# ------------------------------------------------------------------ harvesting

def download(url: str, timeout: float = 60.0) -> tuple[int, bytes]:
    """GET with no credential of any kind. Returns (status, body)."""
    request = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:
            return response.status, response.read()
    except urllib.error.HTTPError as exc:
        return exc.code, b""


def safe_name(entry: dict, index: int) -> str:
    name = entry.get("filename") or ""
    name = "".join(c if c.isalnum() or c in "._-" else "_" for c in name)
    if not name or name in (".", ".."):
        url_path = entry.get("url", "").split("?", 1)[0]
        tail = url_path.rsplit("/", 1)[-1]
        tail = "".join(c if c.isalnum() or c in "._-" else "_" for c in tail)
        name = tail or f"media-{index}"
    return name


def cmd_harvest(args: argparse.Namespace) -> int:
    manifest = load_manifest(args.manifest, args.private)
    media = manifest.get("media", [])
    ckey_versions = manifest.get("ckeyVersions", []) or []

    # ckeys keyed for lookup; wiped in the finally below, never written to disk.
    ckeys: dict[tuple[str, int], bytes] = {}
    for entry in ckey_versions:
        try:
            ckeys[(str(entry.get("conversation_id", "")), int(entry.get("key_version", -1)))] = \
                base64.b64decode(entry["ckey_b64"])
        except Exception as exc:
            print(f"warning: skipping malformed ckeyVersions entry: {exc}", file=sys.stderr)

    out_dir = Path(args.out)
    out_dir.mkdir(parents=True, exist_ok=True)
    bindings = load_nacl_bindings()

    report = {"downloaded": 0, "decrypted": 0, "failed": [], "spike_blob_access": "not tested"}
    seen_names: set[str] = set()
    try:
        if not ckeys:
            print(
                "note: manifest carries no ckey (post-decryption hook not built yet). "
                "Legacy/twimg media will harvest; xchat blobs cannot be decrypted."
            )
        for index, entry in enumerate(media):
            url = entry.get("url", "")
            kind = entry.get("kind", "")
            if not url:
                report["failed"].append({"index": index, "reason": "no url"})
                continue
            if index and args.delay > 0:
                time.sleep(args.delay)
            status, body = download(url)
            if status in (401, 403):
                # Spike 1 answer for this blob. No cookie is requested or sent;
                # the honest routes are official OAuth or a VM-side user login.
                if not report["spike_blob_access"].startswith("PASSED"):
                    report["spike_blob_access"] = f"FAILED: HTTP {status} without session"
                else:
                    report["spike_blob_access"] = (
                        "MIXED: some blobs served without session, some refused"
                    )
                report["failed"].append(
                    {"url": url, "reason": f"HTTP {status} without session (spike 1 failed)"}
                )
                print(f"[{index}] HTTP {status} {url}  <- spike 1: blob needs a session")
                continue
            if status != 200 or not body:
                report["failed"].append({"url": url, "reason": f"HTTP {status}"})
                print(f"[{index}] HTTP {status} {url}")
                continue
            if kind == "xchat_blob_ciphertext":
                report["spike_blob_access"] = "PASSED: blob served without session"

            payload = body
            if kind == "xchat_blob_ciphertext":
                key = ckeys.get(
                    (str(entry.get("conversation_id", "")), int(entry.get("key_version", -1)))
                )
                if key is None and len(ckeys) == 1:
                    key = next(iter(ckeys.values()))
                if key is None:
                    report["failed"].append(
                        {"url": url, "reason": "xchat ciphertext but no matching ckey in manifest"}
                    )
                    print(f"[{index}] ciphertext saved nowhere: no ckey for {url}")
                    continue
                if bindings is None:
                    raise die(
                        "PyNaCl is required to decrypt xchat blobs (pip install PyNaCl)"
                    )
                try:
                    payload, chunk_size = secretstream_decrypt_auto(body, key, bindings)
                except ValueError as exc:
                    report["failed"].append({"url": url, "reason": f"decrypt failed: {exc}"})
                    print(f"[{index}] decrypt failed {url}: {exc}")
                    continue
                report["decrypted"] += 1
                print(f"[{index}] decrypted (chunk_size={chunk_size}) {url}")

            expected_sha = (entry.get("plaintext_sha256") or "").lower()
            if expected_sha:
                actual = hashlib.sha256(payload).hexdigest()
                if actual != expected_sha:
                    report["failed"].append(
                        {"url": url, "reason": f"plaintext_sha256 mismatch {actual} != {expected_sha}"}
                    )
                    print(f"[{index}] sha256 MISMATCH {url}")
                    continue

            name = safe_name(entry, index)
            if name in seen_names:
                name = f"{index}-{name}"
            seen_names.add(name)
            target = out_dir / name
            target.write_bytes(payload)
            os.chmod(target, 0o600)
            report["downloaded"] += 1
            print(f"[{index}] saved {target} ({len(payload)}B)")
    finally:
        # Wipe conversation keys: drop every reference and collect. (CPython
        # cannot scrub the underlying buffers, so this is best-effort; the
        # manifest file itself should be deleted after a successful run.)
        for key in list(ckeys):
            del ckeys[key]
        ckeys.clear()
        gc.collect()

    (out_dir / "harvest-report.json").write_text(
        json.dumps(report, indent=2), encoding="utf-8"
    )
    print(
        f"done: downloaded={report['downloaded']} decrypted={report['decrypted']} "
        f"failed={len(report['failed'])} spike_blob_access={report['spike_blob_access']}"
    )

    if args.zip:
        zip_path = Path(args.zip)
        with zipfile.ZipFile(zip_path, "w", zipfile.ZIP_DEFLATED) as archive:
            for file in sorted(out_dir.iterdir()):
                if file.is_file():
                    archive.write(file, arcname=file.name)
        os.chmod(zip_path, 0o600)
        print(f"zip: {zip_path} (manifest and keys are NOT included)")
    return 0 if not report["failed"] else 1


def main(argv: list[str] | None = None) -> int:
    argv = list(sys.argv[1:] if argv is None else argv)
    if argv[:1] == ["keygen"]:
        keygen = argparse.ArgumentParser(prog="harvest.py keygen")
        keygen.add_argument("--private", default="vm_key.pem")
        keygen.add_argument("--force", action="store_true")
        return cmd_keygen(keygen.parse_args(argv[1:]))

    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("manifest", nargs="?", help="sealed (or plain) manifest JSON")
    parser.add_argument("--private", help="VM private key PEM for a sealed manifest")
    parser.add_argument("--out", default="harvest-out", help="output directory")
    parser.add_argument("--zip", help="also zip the output directory to this path")
    parser.add_argument("--delay", type=float, default=0.5,
                        help="seconds between downloads (rate-limit manners)")
    parser.add_argument("--spike-test-vector", action="store_true",
                        help="run the secretstream chunk-size spike and exit")
    parser.add_argument("--vector-file", help="real blob file to trial-decrypt")
    parser.add_argument("--vector-key-b64", help="ckey (base64) for --vector-file")
    parser.add_argument("--vector-sha256", help="expected plaintext sha256")

    args = parser.parse_args(argv)
    if args.spike_test_vector:
        return cmd_spike_test_vector(args)
    if not args.manifest:
        parser.error("manifest path required (or keygen / --spike-test-vector)")
    return cmd_harvest(args)


if __name__ == "__main__":
    raise SystemExit(main())
