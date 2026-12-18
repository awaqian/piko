# xchat-manifest-harvest (VM side of piko MegaMedia P/U)

Phone side: `extensions/newx/.../mega/MegaMedia.java`. The phone captures media
URLs passively from OkHttp JSON/text responses (pbs/video/abs/ton.twimg.com,
ton.x.com `xchat_media` blobs, `legacy_media_url_https`), builds a small
manifest, and seals it to this VM's public key. This tool opens the manifest,
downloads the blobs **with no X credential**, decrypts XChat blobs, verifies
hashes, and zips the result. Phone quota spent: the manifest only (tens to a
few hundred KB), not the media.

## Honest status — read before trusting any of this

Two spikes from `piko-media-chat-tanpa-kuota-2026-12-18.md` are **not passed**:

1. **Blob access without a session — UNPROVEN.** XChat media is
   `https://ton.x.com/i/ton/data/xchat_media/...` ciphertext, uploaded with
   `is_public=false` for private groups. Whether the VM can GET it with no X
   session is unknown; the strong guess is 401/403. This tool reports that as
   `spike_blob_access: FAILED` and stops there. It never asks for, accepts, or
   sends cookies/auth headers — exporting the phone's session is rejected by
   design. Honest fallbacks if the spike fails: official X API OAuth
   (`chat_media_download`, user token in Secure Vault) or the user logging in
   on the VM itself.
2. **Secretstream chunk size — UNPROVEN.** Media encryption is libsodium
   secretstream XChaCha20-Poly1305 (24-byte header, 17-byte per-chunk
   overhead), keyed by the **conversation key (ckey)** of the event's key
   version — there is no per-media key, and `media_hash_key` is only a blob
   identity. The plaintext chunk size must match exactly to decrypt; a `1024`
   constant was seen near the encrypt path but is not proof. This tool
   auto-trials `[1024, 4096, 8192, 16384, 65536, 262144]`; only a real
   piko-produced test vector settles it.

And one missing piece on the phone: **the post-decryption hook does not exist
yet.** The ckey lives inside the decrypted XChat event, so until a hook reads
it and calls `MegaMedia.registerCkeyVersion(...)`, exported manifests carry an
**empty `ckeyVersions`** array. Legacy/twimg media in such a manifest harvests
fine; `xchat_blob_ciphertext` entries cannot be decrypted by anyone. Nothing
in this tool or in MegaMedia invents a key.

## Crypto formats

- **Sealed manifest** (deviation from the design report): the report recommends
  an X25519 sealed box (libsodium `crypto_box_seal` / age). Android platform
  crypto has no such primitive, so MegaMedia seals with ephemeral **ECDH P-256
  + HKDF-SHA256** (zero salt, info `piko-mega-manifest-v1`) **+ AES-256-GCM**.
  JSON: `schema`, `alg`, `ephemeral_pubkey_spki_b64`, `iv_b64`,
  `ciphertext_b64`. Only the VM private key opens it.
- **Manifest** (`piko.mega.manifest/1`): `media[]` (`url`, `kind`,
  `captured_at`, plus whatever the future hook adds: `conversation_id`,
  `key_version`, `filename`, `plaintext_sha256`, ...), `ckeyVersions[]`
  (`conversation_id`, `key_version`, `ckey_b64`), `spikes{...}`.
  A manifest with ckeys **is** a group key (XChat has no forward secrecy):
  never plaintext in transit, never logged, delete after harvest. This tool
  wipes ckeys from memory after the run (best-effort in CPython) and never
  writes them or the manifest into the result zip.
- **XChat blob**: secretstream XChaCha20-Poly1305 as above, ckey = 32 bytes.

## Usage

```sh
pip install cryptography PyNaCl   # both required; the tool errors clearly without them

# 1. Once, on the VM: create the keypair. Paste the printed SPKI base64 into
#    piko so MegaMedia.exportSealedManifest(pubkey) can seal to it.
python3 harvest.py keygen --private vm_key.pem

# 2. Spike 2 machinery check (synthetic; proves auto-trial, NOT X's chunk size)
python3 harvest.py --spike-test-vector

# 2b. Real spike 2, once piko can produce one blob + its ckey:
python3 harvest.py --spike-test-vector --vector-file blob.bin \
    --vector-key-b64 <ckey-base64> --vector-sha256 <plaintext-sha256>

# 3. Harvest a sealed manifest exported from the phone.
python3 harvest.py piko-mega-manifest-<ts>.json --private vm_key.pem \
    --out harvest-out --zip harvest.zip
```

Exit code is non-zero if any entry failed; `harvest-out/harvest-report.json`
lists failures and the spike-1 verdict. Downloads are spaced by `--delay`
(default 0.5 s) for rate-limit manners. Result files and the zip are mode 600.

## What works today vs later

| Piece | State |
|---|---|
| URL capture interceptor (P/U foundation) | built, no obfuscated hook |
| Manifest build + sealed export (ECDH P-256) | built |
| VM open + download legacy/twimg + zip | built |
| VM secretstream decrypt + chunk auto-trial + sha256 verify | built, synthetic-vector tested |
| ckey capture (post-decryption hook) | **not built** — `ckeyVersions` empty |
| Spike 1: blob GET without session | **unproven**, likely 401/403 |
| Spike 2: X's real chunk size | **unproven**, needs piko test vector |
| Relay mailbox endpoint (`POST /__manifest`) | not built; file export is the MVP channel |
