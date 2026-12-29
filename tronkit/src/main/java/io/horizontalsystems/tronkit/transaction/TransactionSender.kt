package io.horizontalsystems.tronkit.transaction

import com.google.protobuf.ByteString
import io.horizontalsystems.tronkit.TronKit.SignError
import io.horizontalsystems.tronkit.TronKit.TransactionError
import io.horizontalsystems.tronkit.crypto.Utils
import io.horizontalsystems.tronkit.models.Contract
import io.horizontalsystems.tronkit.models.TransferContract
import io.horizontalsystems.tronkit.models.TriggerSmartContract
import io.horizontalsystems.tronkit.network.CreatedTransaction
import io.horizontalsystems.tronkit.network.INodeApiProvider
import io.horizontalsystems.tronkit.network.BroadcastUnansweredException
import io.horizontalsystems.tronkit.network.NodeResponseError
import io.horizontalsystems.tronkit.network.anyNodeHasTransaction
import io.horizontalsystems.tronkit.network.saysTheNodeDidNotTakeIt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import org.tron.protos.Protocol.Transaction
import java.util.concurrent.ConcurrentHashMap

class TransactionSender(
    private val nodeApiProvider: INodeApiProvider,
    private val deliveryCheckTimeoutMs: Long = DELIVERY_CHECK_TIMEOUT_MS,
    // Nodes a transaction is never sent through and that are still asked whether they have it
    private val lookupOnlyNodes: List<INodeApiProvider> = emptyList(),
) {
    // What a broadcast left open, by id, until a node is seen to have it
    private val unconfirmed = ConcurrentHashMap<String, CreatedTransaction>()

    private fun isValidCreatedTransaction(createdTransaction: CreatedTransaction, contract: Contract): Boolean {
        val rawData = Transaction.raw.parseFrom(ByteString.fromHex(createdTransaction.raw_data_hex))
        val createdContractProto = if (rawData.contractCount == 1) rawData.getContract(0) else null
        val originalContractProto = contract.proto

        return createdContractProto != null &&
                createdContractProto.type == originalContractProto.type &&
                createdContractProto.hasParameter() &&
                createdContractProto.parameter == originalContractProto.parameter
    }

    suspend fun createTransaction(contract: Contract, feeLimit: Long?): CreatedTransaction {
        val createdTransaction = when (contract) {
            is TransferContract -> {
                nodeApiProvider.createTransaction(
                    ownerAddress = contract.ownerAddress.hex,
                    toAddress = contract.toAddress.hex,
                    amount = contract.amount
                )
            }

            is TriggerSmartContract -> {
                nodeApiProvider.triggerSmartContract(
                    ownerAddress = contract.ownerAddress.hex,
                    contractAddress = contract.contractAddress.hex,
                    functionSelector = contract.functionSelector ?: throw TransactionError.NoFunctionSelector(contract),
                    parameter = contract.parameter ?: throw TransactionError.NoParameter(contract),
                    callValue = contract.callValue?.toLong() ?: 0,
                    feeLimit = feeLimit ?: throw TransactionError.NoFeeLimit(contract)
                )
            }

            else -> {
                throw TransactionError.NotSupportedContract(contract)
            }
        }

        if (isValidCreatedTransaction(createdTransaction, contract)) {
            return createdTransaction
        } else {
            throw TransactionError.InvalidCreatedTransaction(createdTransaction.raw_data_hex)
        }
    }

    // Broadcasts and returns the txID on success; throws on failure. A failure that leaves it
    // open whether a node took the transaction is a TransactionError.BroadcastUnconfirmed.
    // Only the hash of the transaction goes to the signer, and nothing is broadcast when it
    // throws or returns anything but a signature of that hash by its public key.
    suspend fun broadcastTransaction(createdTransaction: CreatedTransaction, signer: ISigner): String {
        val signature = signature(Signer.hashToSign(createdTransaction), signer)
        broadcast(createdTransaction, signature)
        return createdTransaction.txID
    }

    internal suspend fun broadcast(createdTransaction: CreatedTransaction, signature: ByteArray) {
        try {
            nodeApiProvider.broadcastTransaction(createdTransaction, signature)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            // A failure here does not mean the transaction was not sent: an earlier attempt may
            // have reached a node whose answer was lost. The endpoint failover then delivers
            // it again, and the next node rejects it as a duplicate, or as expired once its
            // minute has passed. Reporting that as a failure invites sending again, which
            // would be a second transaction. The id is the hash of the transaction's data, so
            // a node that knows it has this transaction.
            val answer = (error as? BroadcastUnansweredException)?.cause ?: error
            val duplicate = answer is NodeResponseError && answer.isDuplicateTransaction
            if (duplicate || isOnChain(createdTransaction.txID)) return

            // No node the kit could ask has it. That is a failed send only when every node it
            // was handed to answered that it did not take it. A node that gave no answer may
            // have taken it, and may still pass it on: the caller is told so, with the id,
            // and must not build the transfer again.
            val unanswered = error is BroadcastUnansweredException || !saysTheNodeDidNotTakeIt(error)
            if (!unanswered) throw error
            unconfirmed[createdTransaction.txID] = createdTransaction
            throw TransactionError.BroadcastUnconfirmed(createdTransaction.txID, answer)
        }
    }

    /**
     * Whether a node holds the transaction in a block. The nodes it is sent through are asked
     * and the lookup-only ones too; one that has it is enough. A transaction that is still
     * waiting for a block is not found, so right after a broadcast this is worth asking again.
     */
    suspend fun isOnChain(txID: String): Boolean =
        withTimeoutOrNull(deliveryCheckTimeoutMs) {
            anyNodeHasTransaction(listOf(nodeApiProvider) + lookupOnlyNodes, txID)
        } ?: false

    /**
     * The transaction a broadcast left as [TransactionError.BroadcastUnconfirmed], given once:
     * for the caller that has found it on chain and now lists it as sent.
     */
    fun takeUnconfirmed(txID: String): CreatedTransaction? = unconfirmed.remove(txID)

    companion object {
        private const val SIGNATURE_SIZE = 65

        /**
         * The signer is not trusted to return what was asked for: a signature of another key
         * or another hash is a [SignError]. A signer's own error, a cancellation included, is
         * thrown as it is.
         */
        internal suspend fun signature(hash: ByteArray, signer: ISigner): ByteArray {
            val publicKey = PublicKey(signer.publicKey).compressed
            // Copies, so that what is checked is what was asked for and what is sent
            val signature = signer.sign(hash.copyOf()).copyOf()

            // The signer may have returned after a cancellation without noticing it
            currentCoroutineContext().ensureActive()

            if (signature.size != SIGNATURE_SIZE) throw SignError.InvalidSignatureLength()

            val recoveryId = signature[SIGNATURE_SIZE - 1].toInt()
            if (recoveryId != 0 && recoveryId != 1) throw SignError.InvalidSignature()
            if (!Utils.ellipticPublicKey(signature, hash, compressed = true).contentEquals(publicKey)) {
                throw SignError.InvalidSignature()
            }

            return signature
        }

        // Long enough for a live node to answer, short enough not to hold up a real failure
        private const val DELIVERY_CHECK_TIMEOUT_MS = 5_000L
    }
}
