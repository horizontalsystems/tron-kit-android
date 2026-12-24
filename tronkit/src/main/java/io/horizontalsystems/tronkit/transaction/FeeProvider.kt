package io.horizontalsystems.tronkit.transaction

import com.google.protobuf.ByteString
import io.horizontalsystems.tronkit.TronKit
import io.horizontalsystems.tronkit.hexStringToByteArray
import io.horizontalsystems.tronkit.models.Address
import io.horizontalsystems.tronkit.models.Contract
import io.horizontalsystems.tronkit.models.TransferAssetContract
import io.horizontalsystems.tronkit.models.TransferContract
import io.horizontalsystems.tronkit.models.TriggerSmartContract
import io.horizontalsystems.tronkit.network.CreatedTransaction
import io.horizontalsystems.tronkit.network.INodeApiProvider
import io.horizontalsystems.tronkit.network.IRpcApiProvider
import io.horizontalsystems.tronkit.rpc.EstimateGasJsonRpc
import io.horizontalsystems.tronkit.sync.ChainParameterManager
import java.math.BigInteger
import org.tron.protos.Protocol.Transaction


sealed class Fee {

    val feeInSuns: Long
        get() = when (this) {
            is AccountActivation -> amount
            is Bandwidth -> points * price
            is Energy -> required * price
            is Memo -> amount
        }

    data class Bandwidth(
        val points: Long,
        val price: Long //sun
    ) : Fee()

    data class Energy(
        val required: Long,
        val price: Long //sun
    ) : Fee()

    data class AccountActivation(
        val amount: Long //sun current 1TRX
    ) : Fee()

    // Charged by the network for a transaction whose data field is not empty, on top of its
    // bandwidth and outside its fee limit.
    data class Memo(
        val amount: Long //sun current 1TRX
    ) : Fee()

}

class FeeProvider(
    private val nodeApiProvider: INodeApiProvider,
    private val rpcApiProvider: IRpcApiProvider,
    private val chainParameterManager: ChainParameterManager
) {

    suspend fun isAccountActive(address: Address) =
        nodeApiProvider.fetchAccount(address.hex) != null

    private fun feesAccountActivation(): List<Fee> {
        return listOf(
            Fee.Bandwidth(points = chainParameterManager.createAccountFee, price = chainParameterManager.transactionFee),
            Fee.AccountActivation(amount = chainParameterManager.createNewAccountFeeInSystemContract)
        )
    }

    private fun estimateBandwidth(contract: Contract, feeLimit: Long): Long {
        val transactionBuilder = Transaction.newBuilder()

        transactionBuilder.setRawData(
            Transaction.raw.newBuilder()
                .addContract(contract.proto)
                .setTimestamp(System.currentTimeMillis())
                .setExpiration(System.currentTimeMillis())
                .setRefBlockBytes(ByteString.copyFrom(ByteArray(2)))
                .setRefBlockHash(ByteString.copyFrom(ByteArray(8)))
                .setFeeLimit(feeLimit)
        )
            .addSignature(ByteString.copyFrom(ByteArray(65)))
            .clearRet()

        val transaction = transactionBuilder.build()

        return transaction.serializedSize + MAX_RESULT_SIZE_IN_TX
    }

    suspend fun estimateFee(contract: Contract): List<Fee> {
        val fees = mutableListOf<Fee>()
        var feeLimit: Long = 0

        when (contract) {
            is TransferContract -> {
                if (!isAccountActive(contract.toAddress)) {
                    return feesAccountActivation()
                }
            }

            is TransferAssetContract -> {
                if (!isAccountActive(contract.toAddress)) {
                    return feesAccountActivation()
                }
            }

            is TriggerSmartContract -> {
                val energyRequired = rpcApiProvider.fetch(
                    EstimateGasJsonRpc(
                        from = "0x${contract.ownerAddress.hex}",
                        to = "0x${contract.contractAddress.hex}",
                        amount = contract.callValue ?: BigInteger.ZERO,
                        gasLimit = 0L,
                        gasPrice = 0L,
                        data = "0x${contract.data}"
                    )
                )
                val feeEnergy = Fee.Energy(required = energyRequired, price = chainParameterManager.energyFee)
                fees.add(feeEnergy)

                feeLimit = feeEnergy.feeInSuns
            }

            else -> {
                throw TronKit.TransactionError.NotSupportedContract(contract)
            }
        }

        val bandwidth = estimateBandwidth(contract, feeLimit)
        fees.add(Fee.Bandwidth(points = bandwidth, chainParameterManager.transactionFee))

        return fees
    }

    /**
     * The fees of a transaction built elsewhere. Its contract is estimated like one built here,
     * but the bandwidth is that of the bytes that will be signed, which a memo makes longer,
     * and a memo adds the network's memo fee.
     */
    suspend fun estimateFee(createdTransaction: CreatedTransaction): List<Fee> {
        val contract = Contract.from(createdTransaction.raw_data.contract.firstOrNull())
            ?: throw IllegalStateException("No contract!")
        val rawData = Transaction.raw.parseFrom(createdTransaction.raw_data_hex.hexStringToByteArray())

        return feesOfCreatedTransaction(estimateFee(contract), rawData, chainParameterManager.memoFee)
    }

    companion object {
        private const val MAX_RESULT_SIZE_IN_TX: Long = 64
        private const val SIGNATURE_SIZE = 65

        internal fun feesOfCreatedTransaction(contractFees: List<Fee>, rawData: Transaction.raw, memoFee: Long): List<Fee> {
            // An account activation is priced as a whole, whatever the transaction's size.
            val activation = contractFees.any { it is Fee.AccountActivation }
            val fees = contractFees.map { fee ->
                if (fee is Fee.Bandwidth && !activation) fee.copy(points = bandwidthPoints(rawData)) else fee
            }

            return if (hasMemo(rawData) && memoFee > 0) fees + Fee.Memo(memoFee) else fees
        }

        internal fun hasMemo(rawData: Transaction.raw): Boolean = !rawData.data.isEmpty

        // What the network counts: the signed transaction's size plus room for its result.
        internal fun bandwidthPoints(rawData: Transaction.raw): Long {
            val transaction = Transaction.newBuilder()
                .setRawData(rawData)
                .addSignature(ByteString.copyFrom(ByteArray(SIGNATURE_SIZE)))
                .build()

            return transaction.serializedSize + MAX_RESULT_SIZE_IN_TX
        }
    }

}
