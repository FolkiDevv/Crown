# Remote change vectors

What the backend signs and what the Crown client must check, byte for byte. The client keeps a copy of this
folder and a test that runs every vector through its own code (design D16).

| File | What |
|---|---|
| `signatures.json` | Signature vectors: test keys, client state, the change as `/v1/sync` sends it, expected verdict |
| `value-rules.json` | Value rules as data (closed key lists, enumerations, ranges, lengths) |
| `values.json` | Edge cases of the value rules: single values and whole changes, with the verdict |

The keys in `signatures.json` (`test_keys`) are test keys generated for these vectors only. They must never reach a
build, a deployment or `CROWN_TELEMETRY_KEYS` of a release.

## Signed form

A change on the wire (`SignedChange` of `contract/openapi.yaml`):

```json
{"kid": "k1", "payload": "<standard base64 of the payload bytes>", "sig": "<base64url of 64 bytes>"}
```

- `kid`: 1 to 32 characters of `A-Z a-z 0-9 . _ -`. It names the key; it is not signed.
- `payload`: the payload bytes in **standard** base64 (RFC 4648 section 4, alphabet `+/`, with `=` padding).
- `sig`: the 64-byte Ed25519 signature in **base64url** (RFC 4648 section 5, alphabet `-_`, **no** padding),
  86 characters.
- A public key in the client build (`CROWN_TELEMETRY_KEYS`): `kid:<32 raw bytes in base64url without padding>`,
  up to two entries separated by commas (the current and the next key).

The signature is pure Ed25519 (RFC 8032, not Ed25519ph, no context) over the message

```
"crown-remote-change/v1\n" || payload bytes
```

where the prefix is the 23 ASCII bytes `63 72 6f 77 6e 2d 72 65 6d 6f 74 65 2d 63 68 61 6e 67 65 2f 76 31 0a` and
`||` is plain concatenation. The prefix is never part of `payload`.

The client verifies the signature over the bytes it decoded from `payload`, **before** it parses them, and then
parses those same bytes. It never re-serializes the JSON to check it: any other byte sequence, even the same JSON
with other spacing or key order, has another signature.

### Payload bytes

UTF-8 JSON of `RemoteChangePayload`. The backend writes it compact (no spaces or line breaks), with the fields in
this order and absent ones left out:

`id`, `n`, `sub`, `hwid`, `iat`, `exp`, `author_tag`, `settings` (`traffic_mode`, `remote_dns`, `direct_dns`,
`mtu`, `vpn_ipv6`, `split_tunnel` (`enabled`, `bypass`, `packages`), `sub_auto_update`), `actions` (each
`action`, then `server` as `{"name": ...}` or `{"auto": true}`).

Non-ASCII characters (a server name in Cyrillic) are raw UTF-8, not `\u` escapes. The order is informative: the
client does not depend on it, because it never rebuilds the bytes.

- `id`: UUID of the change, lowercase with hyphens; unique, the key of the client history.
- `n`: integer ≥ 1. It grows by one per change of the HWID and never goes back (it survives "Forget device").
- `sub`, `hwid`: the pair the change is bound to: the Device's verified pair seen in its freshest batch.
- `iat`, `exp`: Unix time in milliseconds; `exp = iat + 14 days` (1 209 600 000 ms).
- `author_tag`: always `"operator"`; the client shows «Администратор». No email ever.

## Client check

In this order (design D7); the first failure decides the reason of `remote_change_result`:

1. `kid` is one of the build's keys, `payload` is standard base64 with `=` padding, `sig` is base64url without
   padding (exactly as in "Signed form"; a decoder that also accepts the other form must not be used) and decodes
   to exactly 64 bytes, and the signature verifies (strict verification: non-canonical `S` is refused) → else
   `bad_signature`. Nothing is parsed, applied or stored; `last_n` does not move.
2. The bytes parse as a JSON object with `id` (a string: a UUID in the 36-character lowercase hyphenated
   form, nothing else), `n` (a JSON integer ≥ 1), `sub`, `hwid`, `author_tag` (strings), `iat`, `exp` (JSON
   integers; `1.0` or `"1"` is not one) → else `invalid_value`.
3. `(sub, hwid)` equals one of the device's current own-subscription pairs → else `identity_mismatch`.
4. `n > last_n` and `id` is not in the client history → else `replay`. `last_n` is the highest `n` the
   client has accepted for its HWID, whatever pair the change was bound to: the backend counts `n` per HWID across
   all pairs, so a change bound to one own pair must not be accepted again after a later one bound to another
   own pair. A HWID with nothing stored has `last_n` 0. The client sends this same `last_n` in `/v1/sync`.
5. `exp + 24 h ≥ now` by the wall clock (ms) → else `expired`. A change at `exp` exactly 24 h ago is still accepted.
6. The value rules below, on `settings` and `actions` as a whole → `not_remote` or `invalid_value`.

Unknown top-level payload fields are ignored. `signatures.json` has a vector for each step, plus key rotation
(two keys in the build, the second one signing), an unknown `kid`, a wrong key under a known `kid`, one altered
payload byte, one altered signature bit, a signature made without the prefix, a non-canonical `S` (`S + L`), a
padded or 63-byte `sig`, broken payload fields, and a replay across two own pairs of one HWID and by a known `id`.
A vector's `client.history` lists the ids the client has already accepted.

## Value rules

The data is in `value-rules.json`; the rest of the grammar is here. A change is checked whole: one failing value
rejects all of it. Keys are checked first: every object present (`settings`, `split_tunnel`, each action, each
`server`) is scanned for keys outside the closed lists and every string `action` for a name outside `actions`, and
any such key or name gives `not_remote` even when another value or shape is also bad. Only then are shapes and
values checked (`invalid_value`). The backend refuses to create a change that breaks a rule, with the same verdict.

- **Closed keys.** `settings` keys ⊆ `settings_keys`; `split_tunnel` keys ⊆ `split_tunnel_keys`; each action's
  keys ⊆ `action_keys`; `server` keys ⊆ `server_keys`; `action` ∈ `actions`. Else `not_remote`.
- **Shape.** `settings` is an object, `actions` an array of objects, each with a string `action`. Only changed fields are sent: an empty
  `settings`, an empty `split_tunnel`, an empty `actions`, or a change with neither `settings` nor `actions` is
  `invalid_value`.
- `traffic_mode` ∈ `traffic_mode`. `vpn_ipv6`, `split_tunnel.enabled`, `split_tunnel.bypass`: JSON booleans.
- `mtu`: a JSON integer (not `1400.0`, not `"1400"`) from `mtu.min` to `mtu.max` (1280–9000).
- `sub_auto_update`: a JSON integer, sign-encoded minutes as in Crown (`> 0` on, `< 0` off keeping the interval);
  `|value|` from `min_minutes` to `max_minutes` (30–10 080); 0 is not a value.
- `split_tunnel.packages`: up to `max_items` (500) distinct strings; an empty list is allowed (clears the list).
  Each is an Android package name: at least two segments joined by `.`, each segment `[A-Za-z][A-Za-z0-9_]*`, at
  most `max_length` (256) characters.
- **Actions**: each at most once, in the order of `actions` (`update_subscription`, `reconnect`, `select_server`,
  `run_repair`, `send_log`); the client runs them in that order. `server` is present for `select_server` and only
  there. It is exactly one of `{"auto": true}` or `{"name": <string>}`; a name has 1 to 200 characters (Unicode
  code points), no control characters, and equals (case-sensitive, no trimming) the name of one of the device's
  own-subscription servers. The backend checks it against the own servers it knows.
- **DNS** (`remote_dns`, `direct_dns`): at most 512 characters, and either exactly one of `dns.builtin`
  (`local`, `localhost`, `dhcp://auto`), or `scheme://authority[path]` where
  - every character is printable ASCII without space (`0x21`–`0x7E`);
  - `scheme` ∈ `dns.schemes` (`https`, `tls`, `udp`), lowercase exactly;
  - `authority` is `host` or `host:port`; no `@`; `host` is either
    - an IPv6 address in brackets (`[2001:db8::1]`, RFC 4291 text form, no zone), or
    - an IPv4 address when the host is only digits and dots: four decimal parts 0–255 without leading zeros, or
    - a host name: labels of 1–63 characters `[A-Za-z0-9-]` not starting or ending with `-`, joined by `.`, no
      empty label (no trailing dot), at most 253 characters;
  - `port`: 1–65535, decimal, no leading zero;
  - `path` only for a scheme in `dns.path_schemes` (`https`): starts with `/` and has only
    `A-Z a-z 0-9 - . _ ~ ! $ & ' ( ) * + , ; = : @ % /` (so no `?` query and no `#` fragment).

## Keys and rotation (operator)

The backend signs every new change with one key: the file `SIGNING_KEY_FILE` (the raw 32-byte Ed25519 seed in
base64url without padding) under the id `SIGNING_KEY_ID`. A stored change keeps the bytes, `kid` and signature it
was created with and is served unchanged; nothing is re-signed. The private key is read from the file only, never
logged and never sent.

Rotation with two `kid`s:

1. Make the next key pair (`dev/gen-secrets.sh` shows the `openssl` commands) and give it a new `kid`.
2. Release a Crown build with both public keys: `CROWN_TELEMETRY_KEYS=<old kid>:<old pub>,<new kid>:<new pub>`.
3. Wait until the devices run that build (the Panel shows versions).
4. Switch the backend: `SIGNING_KEY_FILE` → the new seed, `SIGNING_KEY_ID` → the new `kid`, restart. New changes
   carry the new `kid`; pending ones keep the old `kid` and still verify.
5. After 14 days (every change of the old key has expired), the next build may drop the old key and carry the new
   one with a further next key.

A leaked key: release a build without it at once and switch the backend to the next key; changes signed with the
leaked key are rejected (`bad_signature`) by the new build. There is no revocation over the network (design D7).
