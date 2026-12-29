package io.horizontalsystems.tronkit.crypto

import org.bouncycastle.asn1.sec.SECNamedCurves
import org.bouncycastle.asn1.x9.X9IntegerConverter
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.params.ECDomainParameters
import org.bouncycastle.crypto.params.ECPrivateKeyParameters
import org.bouncycastle.crypto.signers.ECDSASigner
import org.bouncycastle.crypto.signers.HMacDSAKCalculator
import org.bouncycastle.jce.spec.ECParameterSpec
import org.bouncycastle.math.ec.ECAlgorithms
import org.bouncycastle.math.ec.ECCurve
import org.bouncycastle.math.ec.ECPoint
import org.bouncycastle.util.BigIntegers
import java.math.BigInteger
import java.security.MessageDigest
import java.util.Arrays

object Utils {
    val CURVE: ECDomainParameters
    val HALF_CURVE_ORDER: BigInteger
    private val CURVE_SPEC: ECParameterSpec

    private val HASH_256_ALGORITHM_NAME: String = "ETH-KECCAK-256"

    init {
        val params = SECNamedCurves.getByName("secp256k1")
        CURVE = ECDomainParameters(params.curve, params.g, params.n, params.h)
        CURVE_SPEC = ECParameterSpec(params.curve, params.g, params.n, params.h)
        HALF_CURVE_ORDER = params.n.shiftRight(1)
    }

    fun sha3(data: ByteArray): ByteArray {
        val digest = MessageDigest.getInstance(HASH_256_ALGORITHM_NAME)
        digest.update(data)
        return digest.digest()
    }

    fun ellipticSign(messageToSign: ByteArray, privateKey: BigInteger): ByteArray {
        val signer = ECDSASigner(HMacDSAKCalculator(SHA256Digest()))
        val privKeyParams = ECPrivateKeyParameters(privateKey, CURVE)
        signer.init(true, privKeyParams)
        val components = signer.generateSignature(messageToSign)

        val r = components[0]
        var s = components[1]

        //canonicalize s
        s = if (s <= HALF_CURVE_ORDER) s else CURVE.n.subtract(s)

        var recId = -1
        val thisKey = CURVE.g.multiply(privateKey).getEncoded(false)
        for (i in 0..3) {
            val k = recoverPubBytesFromSignature(i, r, s, messageToSign)
            if (k != null && Arrays.equals(k, thisKey)) {
                recId = i
                break
            }
        }
        val rsigPad = ByteArray(32)
        val rsig = BigIntegers.asUnsignedByteArray(r)
        System.arraycopy(rsig, 0, rsigPad, rsigPad.size - rsig.size, rsig.size)

        val ssigPad = ByteArray(32)
        val ssig = BigIntegers.asUnsignedByteArray(s)
        System.arraycopy(ssig, 0, ssigPad, ssigPad.size - ssig.size, ssig.size)

        return rsigPad + ssigPad + byteArrayOf(recId.toByte())
    }

    /**
     * The public key that made [signature] (`r`, `s`, recovery id: 65 bytes) over [hash], or
     * null when it is no signature: `r` or `s` outside the curve's order, or no such key.
     */
    fun ellipticPublicKey(signature: ByteArray, hash: ByteArray, compressed: Boolean): ByteArray? {
        if (signature.size != 65) return null

        val recId = signature[64].toInt()
        if (recId !in 0..3) return null

        val r = BigInteger(1, signature.copyOfRange(0, 32))
        val s = BigInteger(1, signature.copyOfRange(32, 64))
        if (r.signum() == 0 || s.signum() == 0 || r >= CURVE.n || s >= CURVE.n) return null

        val uncompressed = try {
            recoverPubBytesFromSignature(recId, r, s, hash)
        } catch (error: IllegalArgumentException) {
            // No point of the curve has r as its x
            null
        } ?: return null

        return if (compressed) CURVE.curve.decodePoint(uncompressed).getEncoded(true) else uncompressed
    }

    private fun recoverPubBytesFromSignature(recId: Int, r: BigInteger, s: BigInteger, messageHash: ByteArray?): ByteArray? {
        val n = CURVE.n
        val i = BigInteger.valueOf(recId.toLong() / 2)
        val x = r.add(i.multiply(n))
        val curve = CURVE.curve as ECCurve.Fp
        val prime = curve.q
        if (x >= prime) {
            return null
        }
        val R = decompressKey(x, recId and 1 == 1)

        if (!R.multiply(n).isInfinity)
            return null
        val e = BigInteger(1, messageHash)

        val eInv = BigInteger.ZERO.subtract(e).mod(n)
        val rInv = r.modInverse(n)
        val srInv = rInv.multiply(s).mod(n)
        val eInvrInv = rInv.multiply(eInv).mod(n)
        val q = ECAlgorithms.sumOfTwoMultiplies(CURVE.g, eInvrInv, R, srInv) as ECPoint.Fp

        return if (q.isInfinity) null else q.getEncoded(false)
    }

    private fun decompressKey(xBN: BigInteger, yBit: Boolean): ECPoint {
        val x9 = X9IntegerConverter()
        val compEnc = x9.integerToBytes(xBN, 1 + x9.getByteLength(CURVE.curve))
        compEnc[0] = (if (yBit) 0x03 else 0x02).toByte()
        return CURVE.curve.decodePoint(compEnc)
    }

}