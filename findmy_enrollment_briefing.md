# LibrePods Find My Enrollment Briefing

## Executive conclusion

The captured AirPods enrollment protocol is sufficiently understood to make the main
architecture decision: **completely Apple-free Android enrollment is not a viable
cryptographic target**. A captured 4a/4b exchange is tied to the captured Apple account,
fresh session values, device attestation, and Apple-generated signatures.

The practical path is:

1. Enroll the AirPods once with Apple hardware and the user's Apple ID.
2. Export/import the resulting BeaconStore key material.
3. Perform beacon rotation, report fetching, decryption, and map display on Android.

This document records the evidence so future work does not return to static replay or 4a
format guessing as an ownership solution.

## Evidence

Sources:

- iPhone sysdiagnose from 2026-11-25
- iPad sysdiagnose from 2026-12-04
- Wireshark bluetoothd-hci-latest.pklg captures
- Windows decoding with Mandiant unifiedlog_iterator v0.7.0
- LibrePods Find My source files

Decoded logs are iphone_logs.jsonl and ipad_logs.jsonl in the project root.

## Observed enrollment sequence

The relevant channel is LE GATT service 0xFD44, characteristic
4F860001-943B-49EF-BED4-2F730304427A, handle 0x0013 in the capture.

~~~text
WRITE 3 B       01 0B 01                         initiate pairing
IND   116 B     01 0C 01 03 ...                   device information
WRITE 244 B     phase 4a fragment 1
WRITE 34 B      phase 4a fragment 2              4a = 278 B framed
IND   1762 B    case attestation                  8 incoming fragments
WRITE 6 x 244 B phase 4b fragments 1..6
WRITE 162 B     phase 4b final fragment           4b = 1626 B framed
IND   193 B     pairing acknowledgement
WRITE 7 B       01 04 01 20 B6 08 00              commit tail
~~~

The commit tail correlates with the case changing state and briefly emitting Find My/DULT
advertising. Without it, the case remains in the observed 0xFD44 behavior.

## Correct 4b framing

The 1626-byte 4b buffer contains seven one-byte ATT fragment prefixes at offsets
0, 244, 488, 732, 976, 1220, and 1464:

~~~text
00 00 00 00 00 00 01
~~~

Removing them produces 1619 bytes of actual payload. This was confirmed for both captures:

~~~text
iPhone: 1626 B raw -> 1619 B deframed
iPad:   1626 B raw -> 1619 B deframed
~~~

The deframed payloads differ in 489 of 1619 bytes.

## BAA certificate and signature evidence

The deframed payload contains ASN.1/DER-derived material with the following readable names:

~~~text
Basic Attestation System Root CA
Basic Attestation System Sub CA
BAA Certification
Apple Inc.
California
~~~

The device-specific leaf material differs between iPhone and iPad. The payload also contains
different validity data and signatures for the two devices. The naive standalone X.509 scan
returned a false negative because the certificate objects are embedded in a larger Apple
ASN.1 structure; the chain content is nevertheless visible in the correctly deframed data.

ECDSA signatures found after deframing:

~~~text
iPhone: offset 148, 70 B (30 44); offset 954, 72 B (30 46)
iPad:   offset 148, 71 B (30 45); offset 954, 71 B (30 45)
~~~

The 71-byte iPad signature matches the Unified Log entry:

~~~text
BAA signature (S2) count 71
~~~

The signatures and surrounding session fields are not static replay material.

## Unified Log timing

The decisive iPad window is:

~~~text
07:24:14.565  akd: BEGIN SignAndAttestation
07:24:14.567  akd: END SignAndAttestation
07:24:14.659  searchpartyd: Received response
07:24:14.665  searchpartyd: BAA signature (S2) count 71
07:24:16.609  searchpartyd: writeValue(244 bytes)
07:24:16.669  searchpartyd: writeValue(244 bytes)
07:24:16.728  searchpartyd: writeValue(244 bytes)
07:24:16.789  searchpartyd: writeValue(244 bytes)
~~~

The remaining 4b fragments follow. didUpdateValue is an incoming callback and must not be
mistaken for an outgoing write. No second DeviceIdentity, albert, SEPClientObject, or
certificate-issuance step was found in the 1.94-second interval before the writes.

FMDRequestRegister starts later, around 07:24:17.831Z; it is a downstream Find My
registration step, not the source of the 4b S2 response.

## Cryptographic interpretation

The most consistent model is:

~~~text
Apple device creates SEP/BAA attestation
        -> searchpartyd authenticates and receives Apple response/S2
        -> searchpartyd writes BAA/session material in 4b
        -> AirPods validate it against firmware trust material
        -> commit tail changes case state
~~~

The case-side payload is fresh and account/session-bound. Android cannot generate the Apple
BAA chain or the required signing authority. Replaying a captured 4b fails because the case
attestation and session inputs change.

The exact server-side BAA-header policy is hidden by private log fields, but the case
payload and SEP timing establish the relevant hardware dependency for implementation
planning. Android-only enrollment should therefore be treated as a no-go.

## What remains possible after one-time Apple enrollment

- Derive rotating beacon keys on Android.
- Scan the Find My advertisement on Android.
- Fetch encrypted reports through an authenticated client.
- Decrypt reports and display locations on a map.

The enrollment blocker does not prevent Android-only operation after importing the user's
already-created keys.

## Current LibrePods code assessment

### BeaconRatchet.kt

The code derives P-224 points and uses an X9.63-style KDF, but currently hashes the 56-byte
uncompressed P_i.X || P_i.Y. The live advertisement exposes a 28-byte Find My key
representation. The exact hash input must be verified against a known FindMy.py vector and an
exported BeaconStore key before report lookup is trusted. The KDF also needs fixed test
vectors.

### FindMyLocation.kt

BeaconKeyMaterial currently contains only a 28-byte private key and a 32-byte shared secret.
The import model may also need publicKey, secondarySharedSecret or
secureLocationsSharedSecret, pairingDate, and a record/device identifier. The file does
not yet implement report decryption.

### FindMyFetcher.kt

The current acsnservice/fetch implementation is an unverified HTTP placeholder. It accepts a
manually supplied Basic authorization header but does not implement a complete Anisette/
AuthKit client, platform-consistent X-MMe-Client-Info, or configurable Anisette server
handling. The request schema and report field names still need validation with a real response.

CloudKitBeaconKeySource is currently a stub and always reports unavailable.

## Recommended implementation order

### 1. Define a BeaconStore import format

Use a FindMy.py-compatible plist/JSON format containing, as available:

~~~text
privateKey
sharedSecret
publicKey
secondarySharedSecret or secureLocationsSharedSecret
pairingDate
record/device identifier
~~~

Do not assume the first 28 bytes of privateKey are d0; inspect the actual field lengths.
Export every related AirPods record, including case and bud records when present.

### 2. Verify the ratchet offline

With the same imported material, compare Android and FindMy.py over several 15-minute
windows. Verify the derived P-224 points, the 28-byte advertisement representation, the
SHA-256 report IDs, and a live advertisement.

### 3. Verify report fetching

Only after offline vectors match, add a configurable authenticated fetch client. Keep the
Anisette endpoint configurable instead of hardcoding one service into the app.

### 4. Verify decryption

For a real encrypted report, compare Android with FindMy.py:

~~~text
decode report
extract the 57-byte ephemeral P-224 public key
derive ECDH shared secret with d_i
X9.63-KDF(shared, ephemeral_public_key, 32)
split the resulting material according to the report's AES-GCM format
compare coordinates and timestamp
~~~

Do not hardcode data[5:62] until payload lengths and status headers have been checked.

## Final status

Enrollment reconstruction is sufficient for analysis and replay testing.

Android-only enrollment into a user's own Apple account is not a viable implementation
target. One-time Apple enrollment followed by Android key import, beacon ratcheting,
authenticated report retrieval, and decryption is the next viable direction.
