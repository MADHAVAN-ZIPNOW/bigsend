package com.bigsend.app.pairing

import com.bigsend.app.data.PairingCodeDao
import com.bigsend.app.data.PairingCodeEntity
import java.security.MessageDigest

/** One-time, short-lived codes with an attempt limit. Only a hash of the code is ever stored. */
class PairingGate(private val dao: PairingCodeDao, private val clock: () -> Long = System::currentTimeMillis) {
    enum class Verdict { OK, UNKNOWN, EXPIRED, LOCKED }

    suspend fun issue(code: String, expiryMinutes: Int, maxAttempts: Int = 5) {
        dao.purge(clock())
        dao.insert(PairingCodeEntity(hash(code), clock(), clock() + expiryMinutes * 60_000L, 0, maxAttempts, false))
    }

    /** Call when a receiver starts a handshake. Every attempt counts, successful or not. */
    suspend fun beginAttempt(code: String): Verdict {
        val h = hash(code)
        val row = dao.get(h) ?: return Verdict.UNKNOWN
        if (row.used) return Verdict.UNKNOWN
        if (clock() > row.expiresAt) return Verdict.EXPIRED
        if (row.attempts >= row.maxAttempts) return Verdict.LOCKED
        dao.bumpAttempts(h)
        return Verdict.OK
    }

    /** The code is burned the moment a receiver is approved. */
    suspend fun succeeded(code: String) = dao.markUsed(hash(code))

    private fun hash(code: String) =
        MessageDigest.getInstance("SHA-256").digest(("bigsend/code/" + code).toByteArray()).joinToString("") { "%02x".format(it) }
}
