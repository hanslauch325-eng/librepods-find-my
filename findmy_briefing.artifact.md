# Briefing: Find My integration in LibrePods — state, protocol, blockers

For an incoming AI/developer. Everything here is verified against real captures unless
explicitly marked as unverified. Numbers are byte-exact.

---

## 1. Context

LibrePods is an Android app that makes AirPods usable without an iPhone (AACP over classic
Bluetooth, battery, ANC, ear detection, head tracking). The goal of the current work:
**Find My** — making the AirPods locatable.

Two separate goals, and conflating them cost a lot of time:

```text
A)  The AirPods show up in "Find My"          → requires enrollment
B)  LibrePods shows the position on a map     → additionally requires the private keys
```

### The trap in A

> **Replay enrolls into the capture owner's account, not your own.**
> The block being sent comes from a third-party iPad. Even if it is accepted, the AirPods
> are afterwards tied to that iPad's Apple ID. For your own account, a successful replay
> gets you **nothing**.

---

## 2. How Find My works cryptographically

NIST **P-224**. The owner generates `(d₀, P₀)` and a 32-byte secret `SK₀`.

```text
SKᵢ = X9.63-KDF(SKᵢ₋₁, "update")             32 bytes
u,v = X9.63-KDF(SKᵢ, "diversify")             72 bytes, 36 each
dᵢ  = (uᵢ·d₀ + vᵢ) mod n                      P-224
Pᵢ  = dᵢ · G
id  = SHA256(Pᵢ.X ‖ Pᵢ.Y)                     56 bytes, WITHOUT the 04 prefix
```

Roles:

```text
Owner (iPhone)       : d₀ + SK₀ + P₀
AirPods (case chip)  :      SK₀ + P₀        ← d₀ deliberately absent
Third-party iPhone   : sees only Pᵢ, 28 bytes compressed
Apple                : sees only SHA256(Pᵢ) + encrypted blob
```

The case can compute `Pᵢ = uᵢ·P₀ + vᵢ·G` (that only needs `SK₀` + `P₀`), but not `dᵢ`
(that would need `d₀`). Hence: emitting a beacon = public, decrypting a report = private.

Report flow:

```text
Bystander sees Pᵢ, knows its own location
  eph    = fresh key pair
  shared = ECDH(eph_priv, Pᵢ)
  key    = X9.63-KDF(shared, eph_pub, 32)
  blob   = AES-GCM(coordinates, key)
Upload to Apple: { SHA256(Pᵢ.X‖Pᵢ.Y), eph_pub, blob }

Owner queries acsnservice/fetch with the hashes, decrypts with dᵢ
```

**Without `d₀` there is no way in.** That is by construction, not a gap.

---

## 3. The enrollment sequence (verified)

Transport: **classic AACP, PSM 0x1001**. On Android only reachable via the hidden API
(`BluetoothDevice.createInsecureL2capChannel`) — `createL2capChannel` builds an LE CoC and
never reaches the AirPods.

Second channel: **LE GATT, service `0xFD44`** with four characteristics:

```text
4f860001  case (instanceId 19)
4f860002  left bud (22)
4f860004  right bud (25)
4f860006  audio/coordinator (28)
All props = 0x28 (WRITE, INDICATE)
```

Sequence, measured on the iPad capture of 2026-12-04:

```text
WRITE 0x0013  (3 B)    01 0B 01                    Initiate Pairing
IND   0x0013  (116 B)  01 0C 01 03 48 33 56 48 …    device / certificate info
WRITE 0x0013  (244 B)  00 00 01 27 25 2D C8 8E …    phase 4a, part 0
WRITE 0x0013  (34 B)   01 00 … 01                   phase 4a, part 1   → 4a = 278 B framed
IND   0x0013  (1762 B) 00 01 01 <8> … 8 fragments   attestation (1755 B payload)
WRITE 0x0013  (244×6)  00 02 01 04 C8 78 47 E5 …    phase 4b = 1626 B in one go
WRITE 0x0013  (162 B)  … last part
IND   0x0013  (193 B)  01 03 01 <…>                 acknowledgement
```

### Fragment framing

Each ATT write carries **one prefix byte** in front of the payload:

```text
0x00 = more fragments follow
0x01 = last fragment
```

That is why the wire starts with `00 00` (prefix + first payload byte) and ends with `01`.

### Commit tail — the critical step

After the acknowledgement:

```text
WRITE 0x0013  (7 B)   01 04 01 20 B6 08 00
```

Structure unclear: `01` class, `04` command, `01` ?, `20 B6 08 00` = 4-byte LE value
(0x0008B620 = 571,424).

> **Empirically established:** this tail is what triggers the state change.
> Without it the case stays silent and only emits `0xFD44`. With it, the DULT beacon
> appears. Three runs, two states, clean correlation.

---

## 4. What the AirPods emit afterwards

| Service/type | Meaning |
|---|---|
| `0xFD44` | Proximity pairing (battery, model, in-case) — always present |
| `0xFCB2` 4 bytes `01 01 AA 00` | DULT, **near-owner**, owner is nearby |
| `0xFCB2` 27 bytes `01 00 <20 B> <3 B>` | DULT, **separated** — only this state generates reports |
| Manufacturer `0x004C` type `0x12` | Find My, contains state + public key prefix |

DULT format:

```text
[0]  network  01 = Apple, 02 = Google
[1]  bit0 = nearOwner
[2..] status
```

### Address as an indicator

```text
C0:00:00:00:00:00   placeholder — no identity taken on
real random address identity established
```

In the verified case after the tail: `C0:00:00:00:00:00` with `0xFCB2: 01 01 A0 00` and
−6 dBm. So: beacon yes, identity no.

> [!WARNING]
> **The beacon was observed with nRF Connect, not by the app.** Whether the app sees it in
> the same run is open — in the 15:58 run its scan delivered zero callbacks, not even
> foreign devices.
>
> The current APK now reports this case explicitly: `callbackCount == 0` and
> `scanErrorCode != null` are checked **before** `!findMyFound`. So "I didn't look" can no
> longer be printed as "no beacon found".
>
> A claim like "the old APK discarded it because of the rotating address" is therefore
> refuted: an app that sees the beacon and discards it would have logged `▸` lines
> beforehand. There were none.

### The beacon is transient

> [!IMPORTANT]
> The DULT beacon **disappears again after a few minutes**. It is not a state that settles,
> it is a short-lived signal. Observed repeatedly: it shows up after an enrollment attempt,
> stays for a few minutes, then the case falls back to emitting only `0xFD44`.
>
> That is exactly why it proves nothing on its own. Any scan window that is short, late, or
> starts at the wrong moment will miss it — and then report "no enrollment" although the
> case had in fact emitted briefly. Conversely, catching it proves only that the block was
> processed, never that it persisted.
>
> Practical consequence: a single "no beacon in the scan" is worthless as a verdict. Only
> an observation across several minutes, with the case lid opened and closed in between,
> says anything — and even then only about the transient window.

---

## 5. Existing code

```text
app/.../debug/FindMyEnrollmentManager.kt   (~3700 lines, the whole flow)
  ├── EnrollmentMode.UNSIGNED_TEST    own keys, 4a incomplete → does not work
  ├── EnrollmentMode.REPLAY_PAYLOAD   captured 1904 B, works
  ├── GAPA (0x0026/0x002c)            classic authentication, runs
  ├── Scan/Bond/GATT/MTU/CCCD         complete
  └── scanForFindMyAdvertisement()    verification scan — reliable since the callback
                                      counter was added (previously it reported
                                      "no beacon" even when it had seen nothing)

core/.../findmy/FindMyLocation.kt     SeekPoint, BeaconKeyMaterial, BeaconKeySource
core/.../findmy/FindMyReplayPayload.kt  splits 4a / 4b / optional tail, profiles
core/.../findmy/FindMyEnrollmentTrace.kt  expected fragment structure OUT/IN
core/.../findmy/FindMyFetcher.kt      POST acsnservice/fetch, JSON — unverified
core/.../findmy/BeaconRatchet.kt      SK rotation, Pᵢ, hash — unverified

assets/replay_payload.bin             1904 B = 4a (278) + 4b (1626), valid until 2026-12-06
```

---

## 6. The three blockers

### Blocker 1 — your own account (the actual core)

Replay uses someone else's keys. For your own account you need either:

- **(a)** write your own `(d₀, SK₀)` onto the case. That requires rebuilding the **4a block**.
- **(b)** fetch `d₀`/`SK₀` from your own iCloud keychain (`BeaconStore`).

### Blocker 2 — the 4a block is unknown

```text
276 bytes = 00 01 27 (3 B) + 240 B dense + 33 B zeros
```

240 bytes high-entropy, no DER, no ASCII, no repetitions. **Meaning and constancy
unknown.** Our reconstruction (57 B key + 32 B SK + 184 zeros) is not a valid 4a.

Minimum measurement required: **enroll the same AirPods twice**, diff both captures.

```text
240 B identical  → no secret inside, format is static
240 B fresh      → key material, format is learnable
```

### Blocker 3 — the signature in 4b

The X.509 chain is signed over the content Apple created at enrollment time. Substituting
your own keys requires a **new signature** — and only Apple can produce that.

> Even with a perfect 4a format this lid remains. Path (a) ends here, not at the format.
> Path (b) is unaffected, because it needs no signature.

### Additional blocker — Anisette

`acsnservice/fetch` needs a `searchPartyToken`, i.e. an Apple ID login. Since roughly
2026-10-12 Apple no longer accepts Android client strings; `X-MMe-Client-Info` must match
the platform of the Anisette machine ID. Without a Mac-based Anisette server (e.g.
Dadoum/anisette-v3-server) there is no token.

---

## 7. Mistakes not to repeat

| Mistake | Cause |
|---|---|
| Cutting 7 bytes off 4b and sending them as a "tail" | Misread a trailing line. Fixed: 4b = 1626 B in one go. |
| Removing the commit tail `01 04 01 20 B6 08 00` | `GATT_WRITE_NOT_PERMITTED` afterwards was attributed to the tail — it came from the re-check. The tail is the trigger. |
| Treating `00 01 F6` as a fixed 4a marker | The 4th byte varies (`F6` iPhone, `27` iPad). Only `00 00 01` is fixed. |
| Concluding "beacon missing" from our own scan | The verification scan delivered **zero** callbacks, even for foreign devices. The instrument was broken. |
| Contention as the cause | Refuted. After disabling `com.heytap.accessory` writes dropped from 3952 ms to 24 ms and the result stayed the same. |
| `canRetrieveWindowContent=false` | `rootInActiveWindow` was always null, clicks impossible. |
| Broadcast receiver on the main thread | 22–36 s of blocking, ANR. Now runs on `Dispatchers.IO`. |

---

## 8. Open questions — in this order

1. **Persistence.** Does the beacon state survive a lid cycle? Latest: after the tail,
   `C0:00:00:00:00:00` appeared with `01 01 A0 00`. Unclear whether it holds.
   → Test: close the lid, wait 10 min, open, nRF Connect.
2. **Address.** Does the case ever switch to a real random address (= identity established)?
3. **4a diff.** Requires two captures of the same AirPods.
4. **Decrypt verification.** Needs a real payload → needs a token → needs Anisette.

---

## 9. What already works reliably

```text
Classic GATT via hidden API            ✅ 20 ms writes
Framing, fragmentation, MTU 247, CCCD  ✅ byte-exact
GAPA handshake                         ✅
4a → attestation → 4b → ack            ✅ against the iPad reference
Commit tail → beacon state change      ✅ correlated three times
Model numbers (0x2720 = AirPods Pro 3) ✅ corrected
```

The protocol is done. What is missing is **ownership** — not sequence, not format, not timing.

---

## 10. Recommended order

```text
1. Persistence test with the commit tail   (lid cycle, watch the address)
2. Two captures of the same AirPods, diff the 4a
   ├── static → the signature is the only lid → path (a) is dead
   └── fresh  → format learnable, signature still remains
3. Check Anisette infrastructure           (only route to own keys without a signature)
4. Only then: verify decrypt, build the map
```

Step 4 is the display of a solved problem. Before step 1 it has no value.

---

## Appendix A — The 240 bytes: hypotheses and how to test them

> [!WARNING]
> Everything in this appendix is **hypothesis**. None of it is proven. It is here because
> each item has a cheap test — not because it is likely.

### Starting point

```text
276 bytes = 00 01 27 (3 B) + 240 B dense + 33 B zeros
```

Established: no DER (`30 82` absent), no ASCII, no recognisable repetitions. That largely
rules out self-describing formats and points to either a **fixed structure without length
fields** or **encrypted data**.

### H1 — Unencrypted key material (P₀ + SK₀)

The most obvious guess: the 240 bytes hold the owner public key and the secret the case
needs in order to emit.

```text
uncompressed P-224 point   57 B
SK₀                        32 B
sum                        89 B   → 151 B unexplained
```

**Test:** scan the hex dump for `04` followed by 56 bytes. One candidate sits at offset
`0x23` (`C1 04 5D 24 32 AC …`). If a valid P-224 point is there, `P₀` is found — a point is
verifiable via the curve equation without knowing anything else.

### H2 — Encrypted blob

Counter-hypothesis to H1: the data is encrypted with a key the case knows from the preceding
**classic GAPA authentication** (0x0026/0x002c).

**For:** high entropy, no structure, fixed length.
**Against:** 4a arrives **before** the LE attestation — there is no negotiated LE session
key yet. A classic key would be conceivable though.

**Test:** try the GAPA nonce from the `0x002c` exchange against the 240 bytes (AES-CBC/GCM,
nonce as IV, key from the certificate exchange). Cheap, because both values sit in the
capture.

### H3 — The 33 zeros are a field, not padding

```text
… 9F 40 FA 56 | 01 | 00 00 … 00   (33 zeros)
```

The `01` before the zero run looks like a **flag inside a fixed-size slot**. If the case
later writes something there (owner ID, timestamp), the block would be a template.

**Test:** after a successful commit, send 4a again and compare. If the zeros change, it is a
field.

### H4 — "240 = 8 × 30" was arithmetic, not observation

240 is also 6×40, 4×60, or simply 276−3−33. The earlier phrasing "smells like a grid" was a
statement about the number, not about the content.

**Test:** only the diff shows whether fields exist. Until then every grid interpretation is
worthless.

---

### How to actually open up the 240 bytes

By increasing information gain:

**1. Differential analysis (two captures, same device)**

```text
per offset: identical / different
contiguous runs of the same class = fields
compare field lengths against known sizes:
  28 B → P-224 coordinate
  29 B → compressed point
  32 B → symmetric key / hash
  56/57 B → uncompressed point
  64 B → signature (P-256)
```

This replaces every structural guess with measurement. **Highest priority.**

**2. Entropy map across several samples**

Shannon entropy per 8-byte window, averaged over all captures. Random regions stand out from
structured ones — even without knowing what is inside. Shows field boundaries when the diff
is too coarse.

**3. The case as an oracle**

The case answers 4a with the 1762-byte attestation. So it validates 4a. Mutate byte by byte
and observe:

```text
answer unchanged   → byte ignored
answer changed     → byte feeds into processing
answer absent      → byte is structurally required
```

That decomposes the region into functional classes, purely black-box.
Limit: the oracle says "used / not used", not "what it means".

**4. Cross-check against the attestation**

Do fresh bytes from 4a appear verbatim, or as a hash, inside the 1762-byte attestation?

```text
yes  → the case visibly processes our data
no   → it returns a fixed answer and ignores the content
```

Not decidable from a single run — needs the diff from step 1.

**5. Curve check as a filter**

Any candidate for a P-224 point is verifiable in a few lines:
`y² ≡ x³ − 3x + b (mod p)`. That eliminates false hits immediately and keeps real candidates,
without knowing the format.

---

### What this does not deliver either

```text
the seed in plaintext     → encrypted with a key only the iPad holds
the private key           → never on the wire
signature validity        → depends on Apple's private signing key
```

Even a fully decoded 4a does not answer the ownership question. It says **where** the secret
lives — not how to replace it.
