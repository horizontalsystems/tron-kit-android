package io.horizontalsystems.tronkit.transaction

import io.horizontalsystems.tronkit.TronKit.SignError
import io.horizontalsystems.tronkit.crypto.Utils
import io.horizontalsystems.tronkit.models.Address
import io.horizontalsystems.tronkit.network.Network

/** A point on secp256k1, read from a serialized public key. */
internal class PublicKey(data: ByteArray) {
    val compressed: ByteArray
    private val uncompressed: ByteArray

    init {
        // The curve's decoder also takes the point at infinity and the hybrid forms
        val known = when (data.firstOrNull()?.toInt()) {
            0x02, 0x03 -> data.size == 33
            0x04 -> data.size == 65
            else -> false
        }
        if (!known) throw SignError.InvalidPublicKey()

        val point = try {
            Utils.CURVE.curve.decodePoint(data)
        } catch (error: IllegalArgumentException) {
            throw SignError.InvalidPublicKey()
        }
        if (point.isInfinity || !point.isValid) throw SignError.InvalidPublicKey()

        compressed = point.getEncoded(true)
        uncompressed = point.getEncoded(false)
    }

    fun address(network: Network): Address {
        val hash = Utils.sha3(uncompressed.copyOfRange(1, uncompressed.size))
        return Address(byteArrayOf(network.addressPrefixByte) + hash.copyOfRange(hash.size - 20, hash.size))
    }
}
