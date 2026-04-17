# MeshLink Protocol Sequence Diagrams

## 1. Noise XX Handshake (Hop-by-Hop)

Establishes an authenticated encrypted channel between BLE neighbors.
Pattern: `Noise_XX_25519_ChaChaPoly_SHA256`

```mermaid
sequenceDiagram
    participant I as Initiator
    participant R as Responder

    Note over I: Generate static key pair<br/>s_I = X25519.keygen()

    Note over R: Generate static key pair<br/>s_R = X25519.keygen()

    rect rgb(232, 245, 233)
    Note over I,R: Phase 1 — Ephemeral Key Exchange

    Note over I: e_I = X25519.keygen()
    I->>R: msg1: e_I.pub [+ payload]
    Note over I: mixHash(e_I.pub)
    end

    rect rgb(227, 242, 253)
    Note over I,R: Phase 2 — Responder Authentication

    Note over R: e_R = X25519.keygen()
    Note over R: mixHash(e_R.pub)<br/>mixKey(DH(e_R, e_I.pub)) → ee<br/>encStatic = Enc(s_R.pub)<br/>mixKey(DH(s_R, e_I.pub)) → es

    R->>I: msg2: e_R.pub | Enc(s_R.pub) | Enc(payload)

    Note over I: mixHash(e_R.pub)<br/>mixKey(DH(e_I, e_R.pub)) → ee<br/>s_R.pub = Dec(encStatic)<br/>mixKey(DH(e_I, s_R.pub)) → es
    end

    rect rgb(255, 243, 224)
    Note over I,R: Phase 3 — Initiator Authentication

    Note over I: encStatic = Enc(s_I.pub)<br/>mixKey(DH(s_I, e_R.pub)) → se
    I->>R: msg3: Enc(s_I.pub) | Enc(payload)

    Note over R: s_I.pub = Dec(encStatic)<br/>mixKey(DH(e_R, s_I.pub)) → se
    end

    rect rgb(237, 231, 246)
    Note over I,R: Phase 4 — Key Derivation

    Note over I: k1, k2 = HKDF(chainingKey, empty)<br/>sessionSecret = HKDF(chainingKey, "NoiseK-session")<br/>sendKey = k1, receiveKey = k2

    Note over R: k1, k2 = HKDF(chainingKey, empty)<br/>sessionSecret = HKDF(chainingKey, "NoiseK-session")<br/>sendKey = k2, receiveKey = k1

    Note over I,R: Transport cipher installed<br/>All subsequent frames encrypted with<br/>ChaCha20-Poly1305 + monotonic nonce
    end
```

## 2. Noise K E2E Encryption (End-to-End)

Seals each message payload so only the final recipient can read it.
Pattern: `Noise_K_25519_ChaChaPoly_SHA256` with DH(s,rs) sender auth.

```mermaid
sequenceDiagram
    participant S as Sender
    participant R as Recipient

    rect rgb(232, 245, 233)
    Note over S,R: Prerequisite — Keys Known

    Note over S: Knows R.pub (via Babel route propagation)<br/>Knows sessionSecret (from Noise XX, optional)
    Note over R: Knows S.pub (via Babel route propagation)<br/>Knows sessionSecret (from Noise XX, optional)
    end

    rect rgb(227, 242, 253)
    Note over S,R: Seal (Sender Side)

    Note over S: e = X25519.keygen()<br/>es = DH(e.priv, R.pub)<br/>ss = DH(S.priv, R.pub)<br/>zeroize(e.priv)<br/>ikm = es ‖ ss [‖ sessionSecret]<br/>key = HKDF-SHA256(ikm, "NoiseK-seal")<br/>ct = ChaCha20-Poly1305(key, nonce=0, plaintext, aad=e.pub)<br/>zeroize(es, ss, ikm, key)

    S->>R: sealed: [e.pub (32B) | ct + tag (16B)]
    end

    rect rgb(255, 243, 224)
    Note over S,R: Unseal (Recipient Side)

    Note over R: e.pub = sealed[0:32]<br/>ct = sealed[32:]<br/>es = DH(R.priv, e.pub)<br/>ss = DH(R.priv, S.pub)<br/>ikm = es ‖ ss [‖ sessionSecret]<br/>key = HKDF-SHA256(ikm, "NoiseK-seal")<br/>plaintext = ChaCha20-Poly1305.open(key, nonce=0, ct, aad=e.pub)<br/>zeroize(es, ss, ikm, key)

    alt Authentication failure
        Note over R: aeadDecrypt throws → UnsealResult.Failed<br/>Message dropped (H1 defense)
    end

    alt Wrong sender key
        Note over R: DH(R.priv, wrong_S.pub) ≠ DH(R.priv, S.pub)<br/>Derived key differs → AEAD auth fails
    end
    end
```

## 3. Multi-Hop Routed Message (Full Lifecycle)

Shows both encryption layers working together across a 3-hop mesh.

```mermaid
sequenceDiagram
    participant A as Alice (Origin)
    participant B as Bob (Relay)
    participant C as Carol (Relay)
    participant D as Dave (Destination)

    Note over A,D: Prerequisite: Noise XX complete between<br/>each adjacent pair (A↔B, B↔C, C↔D)

    rect rgb(232, 245, 233)
    Note over A,D: Phase 1 — Originator Seals Message

    Note over A: E2E seal: NoiseK.seal(D.pub, A.priv, plaintext, session?)<br/>→ sealedPayload

    Note over A: Wrap: envelope(compress(sealedPayload))<br/>Build routed frame:<br/>  type=0x0A | msgId | origin=A | dest=D<br/>  hopLimit=10 | replayCounter++ | visited=[A]<br/>  payload=sealedPayload

    Note over A: Hop-by-hop: TransportCipher.encrypt(frame)<br/>using A↔B session keys
    end

    rect rgb(227, 242, 253)
    Note over A,D: Phase 2 — Relay Forwarding

    A->>B: BLE GATT write: [peerId_A (12B) | encrypted frame]

    Note over B: TransportCipher.decrypt(frame) → cleartext frame<br/>type=0x0A → handleRoutedMessage()<br/>dest=D ≠ B → forward<br/>checkReplay ✓ checkLoop ✓ checkHopLimit ✓ checkRelayRate ✓

    Note over B: Re-wrap for next hop:<br/>hopLimit-- | visited += [B]<br/>TransportCipher.encrypt(relayFrame)<br/>using B↔C session keys<br/>⚠ E2E payload stays sealed — B never sees plaintext

    B->>C: BLE GATT write: [peerId_B (12B) | encrypted frame]

    Note over C: Same relay logic as Bob<br/>TransportCipher.decrypt → forward<br/>TransportCipher.encrypt for C↔D
    end

    rect rgb(255, 243, 224)
    Note over A,D: Phase 3 — Destination Receives

    C->>D: BLE GATT write: [peerId_C (12B) | encrypted frame]

    Note over D: TransportCipher.decrypt(frame) → cleartext<br/>type=0x0A → handleRoutedMessage()<br/>dest=D == localPeerId → deliver

    Note over D: E2E unseal: NoiseK.unseal(D.priv, A.pub, sealed, session?)<br/>→ plaintext

    alt Decryption success
        Note over D: Emit on messages flow<br/>Send DeliveryAck (signed) back toward A
    end
    alt Decryption failure (H1)
        Note over D: unsealOrDrop → null<br/>Message dropped, DECRYPTION_FAILED diagnostic
    end
    end

    rect rgb(237, 231, 246)
    Note over A,D: Phase 4 — Delivery Acknowledgment

    D-->>C: DeliveryAck (0x0B): msgId | recipientId | signature
    C-->>B: Relay DeliveryAck (reverse path)
    B-->>A: Relay DeliveryAck

    Note over A: Verify signature on DeliveryAck<br/>Emit on deliveryConfirmations flow<br/>Cancel delivery deadline timer
    end
```

## Protocol Summary

- **Parties:** Any number of mesh peers; each adjacent pair establishes a Noise XX session
- **Round complexity:** Noise XX = 3 messages (1.5 round trips); Noise K = 0 round trips (one-shot seal)
- **Key primitives:** X25519 (DH), Ed25519 (signatures), ChaCha20-Poly1305 (AEAD), SHA-256 (hash), HKDF-SHA256 (KDF)
- **Authentication:** Noise XX provides mutual authentication of static keys; Noise K provides sender authentication via DH(s,rs)
- **Forward secrecy:** Ephemeral keys in both layers; Noise XX session secret mixed into Noise K HKDF
- **Two-layer encryption:** Hop-by-hop TransportCipher (Noise XX derived) + End-to-end NoiseK sealer; relay peers see only opaque ciphertext
- **Notable:** Relay peers decrypt hop-by-hop but NEVER see E2E plaintext. Pre-auth messages (routed/broadcast) are rate-limited from unauthenticated peers. Routing metadata (origin, destination, hop limit) is NOT end-to-end encrypted — only the payload is sealed.
