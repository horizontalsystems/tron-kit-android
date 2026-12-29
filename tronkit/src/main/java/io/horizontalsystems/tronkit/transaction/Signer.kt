package io.horizontalsystems.tronkit.transaction

import io.horizontalsystems.hdwalletkit.ECKey
import io.horizontalsystems.hdwalletkit.HDWallet
import io.horizontalsystems.tronkit.crypto.Utils
import io.horizontalsystems.tronkit.hexStringToByteArray
import io.horizontalsystems.tronkit.models.Address
import io.horizontalsystems.tronkit.network.CreatedTransaction
import io.horizontalsystems.tronkit.network.Network
import java.math.BigInteger

/**
 * Signs with a private key held in memory. Prefer an own [ISigner] that keeps the key out of
 * the process memory between signatures.
 */
class Signer
@Deprecated("Pass your own ISigner to TronKit.send, so that the kit's caller never holds the private key")
constructor(
    private val privateKey: BigInteger
) : ISigner {

    /** Compressed, 33 bytes */
    override val publicKey: ByteArray = Utils.CURVE.g.multiply(privateKey).getEncoded(true)

    override suspend fun sign(digest: ByteArray): ByteArray {
        return Utils.ellipticSign(digest, privateKey)
    }

    fun sign(createdTransaction: CreatedTransaction): ByteArray {
        return Utils.ellipticSign(hashToSign(createdTransaction), privateKey)
    }

    companion object {
        @Deprecated("Pass your own ISigner to TronKit.send, so that the kit's caller never holds the seed")
        fun getInstance(seed: ByteArray, network: Network): Signer {
            @Suppress("DEPRECATION")
            return Signer(privateKey(seed, network))
        }

        fun privateKey(seed: ByteArray, network: Network): BigInteger {
            val hdWallet = HDWallet(seed, network.coinType, HDWallet.Purpose.BIP44)
            return hdWallet.privateKey(0, 0, true).privKey
        }

        fun address(privateKey: BigInteger, network: Network): Address {
            val publicKey = ECKey(privateKey, false).pubKey.drop(1).toByteArray()
            val raw = byteArrayOf(network.addressPrefixByte) + Utils.sha3(publicKey).takeLast(20).toByteArray()
            return Address(raw)
        }

        /** The address of a compressed (33 bytes) or uncompressed (65 bytes) secp256k1 public key */
        fun address(publicKey: ByteArray, network: Network): Address {
            return PublicKey(publicKey).address(network)
        }

        /** What a signature of the transaction is made over: SHA-256 of its raw-data bytes */
        internal fun hashToSign(createdTransaction: CreatedTransaction): ByteArray {
            return io.horizontalsystems.hdwalletkit.Utils.sha256(createdTransaction.raw_data_hex.hexStringToByteArray())
        }
    }
}
