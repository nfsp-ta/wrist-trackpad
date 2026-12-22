# Protocol, version 1

Integers are big-endian. The same packets travel as UDP datagrams (Wi-Fi) or over TCP with a
two-byte length prefix (via phone), both on port 47800.

    "WT" | version (1) | type (1) | device id (8) | body | tag (16)

The tag is the first 16 bytes of HMAC-SHA256 over everything before it. Packets are
authenticated but **not encrypted**: someone on the network could observe movement, not inject it.

| Type | From | Body | Key |
|---|---|---|---|
| 1 HELLO | watch | nonce_c (16) | device key |
| 2 WELCOME | daemon | nonce_c, nonce_s (16) | device key |
| 3 INPUT | watch | session id (4), seq u32, time u32, x i32, y i32, wheel i32, left clicks u16, right clicks u16, held buttons u8 | session key |
| 4 ACK | daemon | session id (4), echoed time u32 | session key |

- Session key = HMAC(device key, "session" | nonce_c | nonce_s); session id = nonce_s[0:4].
- INPUT fields are **running totals** since the session began, so any packet makes up for lost
  ones. x and y are 1/256 px, wheel is 1/120 notch. Packets with an old seq are not applied.
- A new session replaces the old one only at its first valid INPUT, so replaying a HELLO is harmless.
- Held buttons (bits: left, right, middle) are released after one second of silence. The
  app only ever holds the left one.

## Pairing (TCP 47801, JSON lines)

1. watch: `commit` = SHA-256(lp(pub_w) | lp(nonce_w)), where lp adds a two-byte length
2. daemon: `pub`, `nonce`, `name` (P-256 keys, DER SubjectPublicKeyInfo)
3. watch: `pub`, `nonce`, `name`
4. Both derive the device key from ECDH and the transcript, and show a six-digit code. The
   commitment means a machine in the middle gets a single one-in-a-million guess.
5. After the user accepts on each side: `confirm` = HMAC(key, "confirm watch" / "confirm daemon")

The device id is SHA-256(pub_w)[0:8].
