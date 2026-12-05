package com.bigsend.app.pairing

import java.security.SecureRandom

/**
 * Code format: 4 public characters + 6 secret characters, shown as "ABCD-EFGHJK".
 *  - The first 4 are a rendezvous id (safe to broadcast on the local network so the receiver can find the sender).
 *  - All 10 feed the PAKE as the shared password. The Wi-Fi password is a separate random value.
 * 32-symbol alphabet without look-alikes (no I, O, 0, 1); 6 secret symbols = 30 bits, backed by
 * a 5-attempt limit, expiry, sender approval and the on-screen check code.
 */
object PairingCode {
    const val ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    const val ID_LEN = 4
    const val SECRET_LEN = 6
    const val LEN = ID_LEN + SECRET_LEN

    fun generate(rng: SecureRandom = SecureRandom()): String {
        val bytes = ByteArray(LEN).also(rng::nextBytes)
        return String(CharArray(LEN) { ALPHABET[bytes[it].toInt() and 31] }) // 256 % 32 == 0: no bias
    }

    /** Accepts lower case, spaces and dashes. Returns null if it isn't a well-formed code. */
    fun normalize(input: String): String? {
        val s = input.uppercase().filter { it != '-' && !it.isWhitespace() }
        return s.takeIf { it.length == LEN && it.all { c -> c in ALPHABET } }
    }

    fun rendezvousId(code: String) = code.take(ID_LEN)
    fun display(code: String) = code.take(ID_LEN) + "-" + code.drop(ID_LEN)
}
