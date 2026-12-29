package io.horizontalsystems.tronkit.transaction

import com.google.gson.Gson
import com.google.protobuf.ByteString
import io.horizontalsystems.tronkit.TronKit.SignError
import io.horizontalsystems.tronkit.contracts.ContractMethodHelper
import io.horizontalsystems.tronkit.contracts.trc20.TransferMethod
import io.horizontalsystems.tronkit.crypto.InternalBouncyCastleProvider
import io.horizontalsystems.tronkit.crypto.Utils
import io.horizontalsystems.tronkit.hexStringToByteArray
import io.horizontalsystems.tronkit.models.Address
import io.horizontalsystems.tronkit.models.Contract
import io.horizontalsystems.tronkit.models.TransferContract
import io.horizontalsystems.tronkit.models.TriggerSmartContract
import io.horizontalsystems.tronkit.network.ChainParameterResponse
import io.horizontalsystems.tronkit.network.CreatedTransaction
import io.horizontalsystems.tronkit.network.INodeApiProvider
import io.horizontalsystems.tronkit.network.Network
import io.horizontalsystems.tronkit.network.NodeAccountResponse
import io.horizontalsystems.tronkit.network.RawData
import io.horizontalsystems.tronkit.network.SignedTransaction
import io.horizontalsystems.tronkit.toRawHexString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.BeforeClass
import org.junit.Test
import org.tron.protos.Protocol.Transaction
import java.math.BigInteger
import java.security.MessageDigest
import java.security.Security

// The kit signs through an ISigner it does not trust: only the hash of the transaction goes to
// it, and what it returns is broadcast only when it is a signature of that hash by its key.
class ExternalSignerTest {

    private val privateKeys = listOf(
        ByteArray(32) { 1 },
        ByteArray(31) + byteArrayOf(0x07),
        ByteArray(32) { ((it + 1) * 7 % 251).toByte() },
    ).map { BigInteger(1, it) }

    private val memo = "=:r:thor1recipient:0/1/0".toByteArray()
    private val feeLimit = 30_000_000L

    // Parity with the private-key signer

    @Test
    fun sendIsByteIdenticalToPrivateKeySigner() = runBlocking {
        for (privateKey in privateKeys) {
            for ((contract, nodeFeeLimit) in listOf(transfer() to 0L, trc20Transfer() to feeLimit)) {
                val response = response(nodeRaw(contract, nodeFeeLimit))

                val external = broadcasts(contract, response, KeySigner(privateKey))
                val current = broadcasts(contract, response, privateKeySigner(privateKey))

                assertEquals(1, external.size)
                assertEquals(external, current)
                assertEquals(expectedBroadcast(response, privateKey), external.single())
            }
        }
    }

    // A transaction built elsewhere, with and without a memo
    @Test
    fun createdTransactionIsSignedAsByPrivateKeySigner() = runBlocking {
        for (privateKey in privateKeys) {
            for ((contract, nodeFeeLimit) in listOf(transfer() to 0L, trc20Transfer() to feeLimit)) {
                for (memo in listOf(null, memo)) {
                    val response = response(nodeRaw(contract, nodeFeeLimit, memo))

                    val external = NodeProvider(response)
                    val current = NodeProvider(response)

                    val txId = TransactionSender(external).broadcastTransaction(response, KeySigner(privateKey))
                    TransactionSender(current).broadcastTransaction(response, privateKeySigner(privateKey))

                    assertEquals(response.txID, txId)
                    assertEquals(1, external.broadcasts.size)
                    assertEquals(external.broadcasts, current.broadcasts)
                    assertEquals(expectedBroadcast(response, privateKey), external.broadcasts.single())

                    val signed = gson.fromJson(external.broadcasts.single(), SignedTransaction::class.java)
                    assertEquals(memo?.toRawHexString(), signed.raw_data.data)
                    assertEquals(memo?.let { ByteString.copyFrom(it) } ?: ByteString.EMPTY, Transaction.raw.parseFrom(signed.raw_data_hex.hexStringToByteArray()).data)
                }
            }
        }
    }

    @Test
    fun signerGetsOnlyTheHash() = runBlocking {
        val signer = KeySigner(privateKeys[0])
        val response = response(nodeRaw(transfer()))

        broadcasts(transfer(), response, signer)

        assertEquals(listOf(response.txID), signer.digests.map { it.toRawHexString() })
    }

    @Test
    fun privateKeySignerKeepsItsValues() = runBlocking {
        for (privateKey in privateKeys) {
            val signer = privateKeySigner(privateKey)
            val digest = sha256(privateKey.toByteArray())
            val created = response(nodeRaw(transfer(), memo = memo))

            assertArrayEquals(publicKey(privateKey, compressed = true), signer.publicKey)
            assertArrayEquals(Utils.ellipticSign(digest, privateKey), signer.sign(digest))
            assertArrayEquals(Utils.ellipticSign(created.txID.hexStringToByteArray(), privateKey), signer.sign(created))
        }
    }

    // A signer that changes the digest it was handed is still held to the hash that was asked for
    @Test
    fun signerThatOverwritesItsDigestIsRefused() {
        val privateKey = privateKeys[0]
        val signer = object : ISigner {
            override val publicKey = publicKey(privateKey, compressed = true)

            override suspend fun sign(digest: ByteArray): ByteArray {
                digest.fill(9)
                return Utils.ellipticSign(digest, privateKey)
            }
        }

        assertNothingSent(signer) { it is SignError.InvalidSignature }
    }

    // Address

    @Test
    fun addressOfPublicKeyIsAddressOfPrivateKey() {
        // Shasta's prefix is refused by Address itself, for a private key as well
        for (network in listOf(Network.Mainnet, Network.NileTestnet)) {
            for (privateKey in privateKeys) {
                val expected = Signer.address(privateKey, network)

                assertEquals(expected, Signer.address(publicKey(privateKey, compressed = true), network))
                assertEquals(expected, Signer.address(publicKey(privateKey, compressed = false), network))
            }
        }
    }

    // The key 1 has a known public key, so its address does not rest on the kit's own derivation
    @Test
    fun addressOfTheGeneratorPoint() {
        val generator = "0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798".hexStringToByteArray()

        assertEquals("TMVQGm1qAQYVdetCeGRRkTWYYrLXuHK2HC", Signer.address(generator, Network.Mainnet).base58)
    }

    @Test
    fun invalidPublicKeyIsRefused() {
        val valid = publicKey(privateKeys[0], compressed = false)

        val offCurve = valid.copyOf().also { it[64] = (it[64].toInt() xor 1).toByte() }

        // No point on the curve has x = 5
        val noPoint = byteArrayOf(0x02) + ByteArray(31) + byteArrayOf(0x05)

        val wrongPrefix = valid.copyOf().also { it[0] = 0x05 }

        // The same point in the hybrid form, which the curve's decoder would take
        val hybrid = valid.copyOf().also { it[0] = if (it[64].toInt() and 1 == 1) 0x07 else 0x06 }

        val invalid = listOf(
            ByteArray(0), valid.copyOfRange(1, 65), valid.copyOfRange(0, 64), wrongPrefix, offCurve, noPoint,
            ByteArray(33) { 0xFF.toByte() }, hybrid, byteArrayOf(0x00),
        )

        for (publicKey in invalid) {
            try {
                Signer.address(publicKey, Network.Mainnet)
                fail("no error for ${publicKey.toRawHexString()}")
            } catch (error: Throwable) {
                assertTrue("unexpected error $error", error is SignError.InvalidPublicKey)
            }
        }
    }

    // A failing signer

    @Test
    fun signerErrorIsThrownAndNothingIsSent() {
        val refused = IllegalStateException("refused")
        val signer = KeySigner(privateKeys[0]) { throw refused }

        assertNothingSent(signer) { it === refused }
    }

    @Test
    fun cancellationIsThrownAndNothingIsSent() {
        val cancellation = CancellationException("cancelled")
        val signer = KeySigner(privateKeys[0]) { throw cancellation }

        assertNothingSent(signer) { it === cancellation }
    }

    // The signer returns a good signature without noticing that the send was cancelled meanwhile
    @Test
    fun cancelledSendDoesNotBroadcastAfterSigning() = runBlocking {
        val response = response(nodeRaw(transfer()))
        val provider = NodeProvider(response)
        val privateKey = privateKeys[0]
        val signed = CompletableDeferred<Unit>()

        val signer = object : ISigner {
            override val publicKey = publicKey(privateKey, compressed = true)

            override suspend fun sign(digest: ByteArray): ByteArray {
                currentCoroutineContext().cancel(CancellationException("cancelled while signing"))
                signed.complete(Unit)
                return Utils.ellipticSign(digest, privateKey)
            }
        }

        val send = async(start = CoroutineStart.UNDISPATCHED) {
            TransactionSender(provider).broadcastTransaction(response, signer)
        }

        try {
            send.await()
            fail("no error")
        } catch (error: CancellationException) {
            assertEquals("cancelled while signing", error.message)
        }

        assertTrue(signed.isCompleted)
        assertTrue(provider.broadcasts.isEmpty())
    }

    @Test
    fun wrongLengthSignatureIsRefused() {
        val transforms = listOf<(ByteArray) -> ByteArray>(
            { ByteArray(0) },
            { it.copyOfRange(0, 64) },
            { it + byteArrayOf(0) },
        )

        for (transform in transforms) {
            assertNothingSent(KeySigner(privateKeys[0], transform = transform)) { it is SignError.InvalidSignatureLength }
        }
    }

    @Test
    fun foreignSignatureIsRefused() {
        val digest = ByteArray(32) { 9 }
        val otherKey = privateKeys[1]
        val order = Utils.CURVE.n.toByteArray().let { it.copyOfRange(it.size - 32, it.size) }

        val transforms = listOf<(ByteArray) -> ByteArray>(
            // Another key
            { Utils.ellipticSign(digest, otherKey) },
            // Another recovery id
            { it.copyOfRange(0, 64) + byteArrayOf((it[64].toInt() xor 1).toByte()) },
            { it.copyOfRange(0, 64) + byteArrayOf((it[64] + 2).toByte()) },
            { it.copyOfRange(0, 64) + byteArrayOf(4) },
            { it.copyOfRange(0, 64) + byteArrayOf(27) },
            { it.copyOfRange(0, 64) + byteArrayOf(-1) },
            // Not a signature
            { ByteArray(65) },
            { ByteArray(64) { 0xFF.toByte() } + byteArrayOf(0) },
            // r or s is the curve's order
            { order + it.copyOfRange(32, 65) },
            { it.copyOfRange(0, 32) + order + it.copyOfRange(64, 65) },
            // s is zero
            { it.copyOfRange(0, 32) + ByteArray(32) + it.copyOfRange(64, 65) },
        )

        for ((index, transform) in transforms.withIndex()) {
            assertNothingSent(KeySigner(privateKeys[0], transform = transform), "transform $index") { it is SignError.InvalidSignature }
        }

        // Its own key, another digest
        val privateKey = privateKeys[0]
        assertNothingSent(KeySigner(privateKey) { Utils.ellipticSign(digest, privateKey) }) { it is SignError.InvalidSignature }
    }

    @Test
    fun invalidSignerPublicKeyIsRefusedBeforeSigning() {
        val signer = KeySigner(privateKeys[0], publicKey = ByteArray(32) { 2 })

        assertNothingSent(signer) { it is SignError.InvalidPublicKey }
        assertTrue(signer.digests.isEmpty())
    }

    // A signer of another key that signs correctly for it is not the key it says it signs for
    @Test
    fun signerOfAnotherPublicKeyIsRefused() {
        val signer = KeySigner(privateKeys[0], publicKey = publicKey(privateKeys[1], compressed = false))

        assertNothingSent(signer) { it is SignError.InvalidSignature }
    }

    @Test
    fun uncompressedSignerPublicKeyIsAccepted() = runBlocking {
        val privateKey = privateKeys[2]
        val contract = transfer()
        val response = response(nodeRaw(contract))

        val sent = broadcasts(contract, response, KeySigner(privateKey, publicKey = publicKey(privateKey, compressed = false)))

        assertEquals(listOf(expectedBroadcast(response, privateKey)), sent)
    }

    private fun assertNothingSent(signer: ISigner, case: String = "", isExpected: (Throwable) -> Boolean) = runBlocking {
        val contract = transfer()

        for (memo in listOf(null, memo)) {
            val response = response(nodeRaw(contract, memo = memo))
            val provider = NodeProvider(response)

            try {
                TransactionSender(provider).broadcastTransaction(response, signer)
                fail("no error $case")
            } catch (error: Throwable) {
                if (error is AssertionError) throw error
                assertTrue("unexpected error $error $case", isExpected(error))
            }

            assertTrue(case, provider.broadcasts.isEmpty())
        }

        val response = response(nodeRaw(contract))
        val provider = NodeProvider(response)

        try {
            broadcasts(contract, response, signer, provider)
            fail("no error $case")
        } catch (error: Throwable) {
            if (error is AssertionError) throw error
            assertTrue("unexpected error $error $case", isExpected(error))
        }

        assertTrue(case, provider.broadcasts.isEmpty())
    }

    // helpers

    private val gson = Gson()

    @Suppress("DEPRECATION")
    private fun privateKeySigner(privateKey: BigInteger) = Signer(privateKey)

    // What TronKit.send does with a contract, short of listing the transaction
    private suspend fun broadcasts(
        contract: Contract,
        response: CreatedTransaction,
        signer: ISigner,
        provider: NodeProvider = NodeProvider(response),
    ): List<String> {
        val sender = TransactionSender(provider)
        val createdTransaction = sender.createTransaction(contract, feeLimit)
        assertSame(response, createdTransaction)

        sender.broadcastTransaction(createdTransaction, signer)

        return provider.broadcasts
    }

    private fun expectedBroadcast(response: CreatedTransaction, privateKey: BigInteger): String {
        val hash = sha256(response.raw_data_hex.hexStringToByteArray())
        return NodeProvider.body(response, Utils.ellipticSign(hash, privateKey))
    }

    private fun address(byte: Byte) = Address(byteArrayOf(0x41) + ByteArray(20) { byte })

    private fun transfer() = TransferContract(amount = BigInteger.valueOf(1_500_000), ownerAddress = address(1), toAddress = address(2))

    private fun trc20Transfer(): TriggerSmartContract {
        val method = TransferMethod(address(2), BigInteger.valueOf(1_500_000))

        return TriggerSmartContract(
            data = method.encodedABI().toRawHexString(),
            ownerAddress = address(1),
            contractAddress = address(3),
            callValue = null,
            callTokenValue = null,
            tokenId = null,
            functionSelector = TransferMethod.methodSignature,
            parameter = ContractMethodHelper.encodedABI(methodId = byteArrayOf(), arguments = method.getArguments()).toRawHexString()
        )
    }

    private fun nodeRaw(contract: Contract, feeLimit: Long = 0, memo: ByteArray? = null): Transaction.raw {
        val raw = Transaction.raw.newBuilder()
            .addContract(contract.proto)
            .setRefBlockBytes(ByteString.fromHex("0add"))
            .setRefBlockHash(ByteString.fromHex("6c2763abadf9ed29"))
            .setExpiration(1_700_000_060_000)
            .setTimestamp(1_700_000_000_000)
            .setFeeLimit(feeLimit)

        memo?.let { raw.setData(ByteString.copyFrom(it)) }

        return raw.build()
    }

    private fun response(nodeRaw: Transaction.raw): CreatedTransaction {
        val bytes = nodeRaw.toByteArray()

        return CreatedTransaction(
            visible = false,
            txID = sha256(bytes).toRawHexString(),
            raw_data = RawData(
                contract = emptyList(),
                ref_block_bytes = nodeRaw.refBlockBytes.toByteArray().toRawHexString(),
                ref_block_hash = nodeRaw.refBlockHash.toByteArray().toRawHexString(),
                expiration = nodeRaw.expiration,
                timestamp = nodeRaw.timestamp,
                fee_limit = nodeRaw.feeLimit.takeIf { it != 0L },
                data = nodeRaw.data.takeIf { !it.isEmpty }?.toByteArray()?.toRawHexString(),
            ),
            raw_data_hex = bytes.toRawHexString(),
            Error = null,
        )
    }

    companion object {
        // Addresses are Keccak-256 hashes, which the kit takes from its own provider
        @BeforeClass
        @JvmStatic
        fun registerKeccak() {
            Security.addProvider(InternalBouncyCastleProvider.getInstance())
        }

        private fun sha256(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data)

        private fun publicKey(privateKey: BigInteger, compressed: Boolean) = Utils.CURVE.g.multiply(privateKey).getEncoded(compressed)
    }

    /** An [ISigner] that is not the kit's [Signer]: signs with its key, then hands the signature to [transform] */
    private class KeySigner(
        private val privateKey: BigInteger,
        publicKey: ByteArray? = null,
        private val transform: (ByteArray) -> ByteArray = { it },
    ) : ISigner {
        override val publicKey: ByteArray = publicKey ?: publicKey(privateKey, compressed = true)

        val digests = mutableListOf<ByteArray>()

        override suspend fun sign(digest: ByteArray): ByteArray {
            digests.add(digest)

            return transform(Utils.ellipticSign(digest, privateKey))
        }
    }

    /** Answers a create call with [response] and records what is broadcast, as the request body that goes to a node */
    private class NodeProvider(private val response: CreatedTransaction) : INodeApiProvider {
        val broadcasts = mutableListOf<String>()

        override suspend fun fetchAccount(address: String): NodeAccountResponse? = throw IllegalStateException("unexpected call")

        override suspend fun fetchChainParameters(): List<ChainParameterResponse> = throw IllegalStateException("unexpected call")

        override suspend fun createTransaction(ownerAddress: String, toAddress: String, amount: BigInteger) = response

        override suspend fun triggerSmartContract(
            ownerAddress: String,
            contractAddress: String,
            functionSelector: String,
            parameter: String,
            callValue: Long,
            feeLimit: Long
        ) = response

        override suspend fun broadcastTransaction(createdTransaction: CreatedTransaction, signature: ByteArray) {
            broadcasts.add(body(createdTransaction, signature))
        }

        override suspend fun isTransactionOnChain(txID: String): Boolean = throw IllegalStateException("unexpected call")

        companion object {
            // As TronGridProvider builds it
            fun body(createdTransaction: CreatedTransaction, signature: ByteArray): String = Gson().toJson(
                SignedTransaction(
                    visible = createdTransaction.visible,
                    txID = createdTransaction.txID,
                    raw_data = createdTransaction.raw_data,
                    raw_data_hex = createdTransaction.raw_data_hex,
                    signature = listOf(signature.toRawHexString())
                )
            )
        }
    }
}
