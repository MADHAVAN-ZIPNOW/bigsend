package com.bigsend.app.pairing

import org.bouncycastle.crypto.agreement.ecjpake.*
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.math.ec.ECPoint
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.math.BigInteger

/** 32-byte session key (for phase 4 encryption) and a 6-digit code both screens show to catch a man-in-the-middle. */
class SessionKeys(val key: ByteArray, val checkCode: String)

/**
 * Thin wrapper over BouncyCastle's EC J-PAKE (NIST P-256, SHA-256). No PAKE maths is written here:
 * this class only moves the library's payloads over the wire and derives keys with HKDF.
 *
 * Order for both sides: round1Out/In, round2Out/In, round3Out, round3In, keys().
 * A wrong code is detected in round 3 (key confirmation) and throws.
 */
class JpakeSession(role: Role, code: String) {
    enum class Role(val id: String) { SENDER("bigsend-sender"), RECEIVER("bigsend-receiver") }

    private val me = ECJPAKEParticipant(role.id, code.toCharArray(), ECJPAKECurves.NIST_P256)
    private var keyingMaterial: BigInteger? = null
    private var round3Payload: ByteArray? = null

    fun round1Out(): ByteArray = JpakeCodec.enc(me.createRound1PayloadToSend())
    fun round1In(b: ByteArray) = me.validateRound1PayloadReceived(JpakeCodec.dec1(b))
    fun round2Out(): ByteArray = JpakeCodec.enc(me.createRound2PayloadToSend())
    fun round2In(b: ByteArray) = me.validateRound2PayloadReceived(JpakeCodec.dec2(b))

    fun round3Out(): ByteArray {
        val km = me.calculateKeyingMaterial().also { keyingMaterial = it }
        return JpakeCodec.enc(me.createRound3PayloadToSend(km)).also { round3Payload = it }
    }

    /** @throws org.bouncycastle.crypto.CryptoException if the peer used a different code. */
    fun round3In(b: ByteArray) =
        me.validateRound3PayloadReceived(JpakeCodec.dec3(b), checkNotNull(keyingMaterial) { "call round3Out first" })

    fun keys(): SessionKeys {
        val ikm = checkNotNull(keyingMaterial).toByteArray()
        fun hkdf(info: String, n: Int) = ByteArray(n).also {
            HKDFBytesGenerator(SHA256Digest()).apply { init(HKDFParameters(ikm, null, info.toByteArray())) }.generateBytes(it, 0, n)
        }
        val check = hkdf("bigsend/v1/check", 4).fold(0L) { a, b -> (a shl 8) or (b.toLong() and 0xFF) }
        return SessionKeys(hkdf("bigsend/v1/session", 32), "%06d".format(check % 1_000_000))
    }
}

/** Wire encoding of the library's payload objects. Input is untrusted: sizes are capped, points are validated by BC. */
internal object JpakeCodec {
    private val curve = ECJPAKECurves.NIST_P256.getCurve()
    private const val MAX = 200

    private fun DataOutputStream.point(p: ECPoint) = bytes(p.getEncoded(false))
    private fun DataOutputStream.bytes(b: ByteArray) { writeShort(b.size); write(b) }
    // Signed two's-complement: BC's MAC tag is a signed BigInteger, so dropping the sign breaks verification.
    private fun DataOutputStream.big(v: BigInteger) = bytes(v.toByteArray())
    private fun DataOutputStream.zkp(z: ECSchnorrZKP) { point(z.getV()); big(z.getr()) }

    private fun DataInputStream.bytes(): ByteArray {
        val n = readUnsignedShort(); require(n in 1..MAX) { "bad field size" }
        return ByteArray(n).also { readFully(it) }
    }
    private fun DataInputStream.point(): ECPoint = curve.decodePoint(bytes())
    private fun DataInputStream.big() = BigInteger(bytes())
    private fun DataInputStream.zkp() = makeZkp(point(), big())

    /**
     * ECSchnorrZKP's constructor is package-private in BouncyCastle, so a receiver can't rebuild a proof
     * it got over the wire without reflection. This only creates the data object; the proof itself is still
     * verified by ECJPAKEParticipant.validate*PayloadReceived. (Release builds keep the class: proguard-rules.pro.)
     */
    private val zkpCtor = ECSchnorrZKP::class.java.getDeclaredConstructor(ECPoint::class.java, BigInteger::class.java)
        .apply { isAccessible = true }
    private fun makeZkp(v: ECPoint, r: BigInteger): ECSchnorrZKP = zkpCtor.newInstance(v, r)
    private fun DataInputStream.id(): String = readUTF().also { require(it.length <= 64) }

    private inline fun out(f: DataOutputStream.() -> Unit) =
        ByteArrayOutputStream().also { DataOutputStream(it).f() }.toByteArray()

    private inline fun <T> inp(b: ByteArray, f: DataInputStream.() -> T): T {
        val s = DataInputStream(ByteArrayInputStream(b))
        return s.f().also { require(s.available() == 0) { "trailing bytes" } }
    }

    fun enc(p: ECJPAKERound1Payload) = out {
        writeUTF(p.getParticipantId()); point(p.getGx1()); point(p.getGx2())
        zkp(p.getKnowledgeProofForX1()); zkp(p.getKnowledgeProofForX2())
    }
    fun dec1(b: ByteArray) = inp(b) { ECJPAKERound1Payload(id(), point(), point(), zkp(), zkp()) }

    fun enc(p: ECJPAKERound2Payload) = out { writeUTF(p.getParticipantId()); point(p.getA()); zkp(p.getKnowledgeProofForX2s()) }
    fun dec2(b: ByteArray) = inp(b) { ECJPAKERound2Payload(id(), point(), zkp()) }

    fun enc(p: ECJPAKERound3Payload) = out { writeUTF(p.getParticipantId()); big(p.getMacTag()) }
    fun dec3(b: ByteArray) = inp(b) { ECJPAKERound3Payload(id(), big()) }
}
