package io.horizontalsystems.tronkit

import android.app.Application
import android.content.Context
import com.google.gson.Gson
import io.horizontalsystems.tronkit.account.AccountInfoManager
import io.horizontalsystems.tronkit.contracts.ContractMethodHelper
import io.horizontalsystems.tronkit.contracts.trc20.TransferMethod
import io.horizontalsystems.tronkit.crypto.InternalBouncyCastleProvider
import io.horizontalsystems.tronkit.database.Storage
import io.horizontalsystems.tronkit.database.TronDatabaseManager
import io.horizontalsystems.tronkit.decoration.DecorationManager
import io.horizontalsystems.tronkit.decoration.trc20.Trc20TransactionDecorator
import io.horizontalsystems.tronkit.models.Address
import io.horizontalsystems.tronkit.models.Contract
import io.horizontalsystems.tronkit.models.FullTransaction
import io.horizontalsystems.tronkit.models.RpcSource
import io.horizontalsystems.tronkit.models.TransactionSource
import io.horizontalsystems.tronkit.models.TransferContract
import io.horizontalsystems.tronkit.models.TriggerSmartContract
import io.horizontalsystems.tronkit.network.ConnectionManager
import io.horizontalsystems.tronkit.network.CreatedTransaction
import io.horizontalsystems.tronkit.network.FailoverNodeProvider
import io.horizontalsystems.tronkit.network.IHistoryProvider
import io.horizontalsystems.tronkit.network.INodeApiProvider
import io.horizontalsystems.tronkit.network.Network
import io.horizontalsystems.tronkit.network.TronGridProvider
import io.horizontalsystems.tronkit.network.TronScanProvider
import io.horizontalsystems.tronkit.sync.ChainParameterManager
import io.horizontalsystems.tronkit.sync.SyncTimer
import io.horizontalsystems.tronkit.sync.Syncer
import io.horizontalsystems.tronkit.sync.TransactionSyncer
import io.horizontalsystems.tronkit.transaction.Fee
import io.horizontalsystems.tronkit.transaction.FeeProvider
import io.horizontalsystems.tronkit.transaction.ISigner
import io.horizontalsystems.tronkit.transaction.Signer
import io.horizontalsystems.tronkit.transaction.TransactionManager
import io.horizontalsystems.tronkit.transaction.TransactionSender
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.math.BigInteger
import java.security.Security
import java.util.Objects

class TronKit(
    val address: Address,
    val network: Network,
    private val syncer: Syncer,
    private val transactionSyncer: TransactionSyncer?,
    private val accountInfoManager: AccountInfoManager,
    private val transactionManager: TransactionManager,
    private val transactionSender: TransactionSender,
    private val feeProvider: FeeProvider,
    private val chainParameterManager: ChainParameterManager,
    private val allowanceManager: AllowanceManager
) {
    private var started = false
    private var scope: CoroutineScope? = null

    val lastBlockHeight: Long
        get() = syncer.lastBlockHeight

    val lastBlockHeightFlow: StateFlow<Long>
        get() = syncer.lastBlockHeightFlow

    val accountActive: Boolean
        get() = accountInfoManager.accountActive

    val accountActiveFlow: StateFlow<Boolean>
        get() = accountInfoManager.accountActiveFlow

    val trxBalance: BigInteger
        get() = accountInfoManager.trxBalance

    val trxBalanceFlow: StateFlow<BigInteger>
        get() = accountInfoManager.trxBalanceFlow

    val syncState: SyncState
        get() = syncer.syncState

    val syncStateFlow: StateFlow<SyncState>
        get() = syncer.syncStateFlow

    val transactionsSyncState: SyncState
        get() = transactionSyncer?.syncState ?: SyncState.NotSynced(SyncError.NoTransactionSource())

    val transactionsSyncStateFlow: StateFlow<SyncState>?
        get() = transactionSyncer?.syncStateFlow

    val transactionsFlow: StateFlow<Pair<List<FullTransaction>, Boolean>>
        get() = transactionManager.transactionsFlow

    fun watchTrc20(contractAddress: Address) {
        accountInfoManager.watchTrc20(contractAddress)
    }

    fun start() {
        if (started) return
        started = true

        scope = CoroutineScope(Dispatchers.IO).also { s ->
            syncer.start(s)
            transactionSyncer?.start(s)
            transactionSyncer?.sync()
            transactionSyncer?.let { txSyncer ->
                s.launch {
                    syncer.lastBlockHeightFlow.drop(1).collect { txSyncer.sync() }
                }
            }
        }
    }

    fun stop() {
        started = false
        syncer.stop()
        transactionSyncer?.stop()

        scope?.cancel()
    }

    fun pause() {
        syncer.pause()
    }

    fun resume() {
        syncer.resume()
    }

    fun refresh() {
        syncer.refresh()
        transactionSyncer?.sync()
    }

    fun getTrc20Balance(contractAddress: String): BigInteger {
        return accountInfoManager.getTrc20Balance(contractAddress)
    }

    fun getTrc20BalanceFlow(contractAddress: String): Flow<BigInteger> {
        return accountInfoManager.getTrc20BalanceFlow(contractAddress)
    }

    suspend fun getTrc20Allowance(contract: Address, spender: Address): BigInteger {
        return allowanceManager.allowance(contract, spender)
    }

    fun getFullTransactionsFlow(tags: List<List<String>>): Flow<List<FullTransaction>> {
        return transactionManager.getFullTransactionsFlow(tags)
    }

    suspend fun getFullTransactionsBefore(tags: List<List<String>>, fromHash: ByteArray? = null, limit: Int? = null): List<FullTransaction> {
        return transactionManager.getFullTransactionsBefore(tags, fromHash, limit)
    }

    suspend fun getFullTransactions(hashes: List<ByteArray>): List<FullTransaction> {
        return transactionManager.getFullTransactions(hashes)
    }

    suspend fun getFullTransactionsAfter(tags: List<List<String>>, fromHash: ByteArray? = null, limit: Int? = null): List<FullTransaction> {
        return transactionManager.getFullTransactionsAfter(tags, fromHash, limit)
    }

    suspend fun getPendingTransactions(tags: List<List<String>>): List<FullTransaction> {
        return transactionManager.getPendingTransactions(tags)
    }

    suspend fun estimateFee(contract: Contract): List<Fee> {
        return feeProvider.estimateFee(contract)
    }

    suspend fun estimateFee(createdTransaction: CreatedTransaction): List<Fee> {
        return feeProvider.estimateFee(createdTransaction)
    }

    suspend fun isAccountActive(address: Address): Boolean {
        return feeProvider.isAccountActive(address)
    }

    fun transferContract(amount: BigInteger, toAddress: Address) = TransferContract(
        amount = amount,
        ownerAddress = address,
        toAddress = toAddress
    )

    fun transferTrc20TriggerSmartContract(
        contractAddress: Address,
        toAddress: Address,
        amount: BigInteger
    ): TriggerSmartContract {
        val transferMethod = TransferMethod(toAddress, amount)
        val data = transferMethod.encodedABI().toRawHexString()
        val parameter = ContractMethodHelper
            .encodedABI(methodId = byteArrayOf(), arguments = transferMethod.getArguments())
            .toRawHexString()

        return TriggerSmartContract(
            data = data,
            ownerAddress = address,
            contractAddress = contractAddress,
            callTokenValue = null,
            callValue = null,
            tokenId = null,
            functionSelector = TransferMethod.methodSignature,
            parameter = parameter
        )
    }

    fun approveTrc20TriggerSmartContract(contract: Address, spender: Address, amount: BigInteger): TriggerSmartContract {
        return allowanceManager.approveTrc20TriggerSmartContract(contract, spender, amount)
    }

    /**
     * Only the hash of the transaction goes to [signer]. Nothing is broadcast when it throws
     * (its error is thrown as it is) or returns anything but a signature of that hash by its
     * public key ([SignError]).
     */
    suspend fun send(contract: Contract, signer: ISigner, feeLimit: Long? = null): String {
        val createdTransaction = transactionSender.createTransaction(contract, feeLimit)
        return send(createdTransaction, signer)
    }

    /** Signs and broadcasts as [send] of a contract does. */
    suspend fun send(createdTransaction: CreatedTransaction, signer: ISigner): String {
        val txId = transactionSender.broadcastTransaction(createdTransaction, signer)
        transactionManager.handle(createdTransaction)
        return txId
    }

    /**
     * Looks for a transaction that a send left as [TransactionError.BroadcastUnconfirmed].
     * True when a node holds it in a block: it was sent, and the kit lists it from then on
     * like any transaction it sent.
     *
     * Besides the nodes of the RPC source, the node that serves the transaction history is
     * asked, so a source that has stopped answering does not leave the question open. A
     * transaction takes a few seconds to get into a block, so false right after the send
     * settles nothing: ask again.
     */
    suspend fun confirmSent(txId: String): Boolean {
        val sent = transactionSender.isOnChain(txId)
        if (sent) transactionSender.takeUnconfirmed(txId)?.let { transactionManager.handle(it) }
        return sent
    }

    fun statusInfo(): Map<String, Any> {
        val statusInfo = LinkedHashMap<String, Any>()

        statusInfo["Started"] = started
        statusInfo["Last Block Height"] = lastBlockHeight
        statusInfo["Sync State"] = syncState
        statusInfo["Transactions Sync State"] = transactionsSyncState
        statusInfo["Chain Parameters Sync State"] = chainParameterManager.syncState

        return statusInfo
    }

    sealed class SyncState {
        class Synced : SyncState()
        class NotSynced(val error: Throwable) : SyncState()
        class Syncing(val progress: Double? = null) : SyncState()

        override fun toString(): String = when (this) {
            is Syncing -> "Syncing ${progress?.let { "${it * 100}" } ?: ""}"
            is NotSynced -> "NotSynced ${error.javaClass.simpleName} - message: ${error.message}"
            else -> this.javaClass.simpleName
        }

        override fun equals(other: Any?): Boolean {
            if (other !is SyncState) return false
            if (other.javaClass != this.javaClass) return false
            if (other is Syncing && this is Syncing) return other.progress == this.progress
            return true
        }

        override fun hashCode(): Int {
            if (this is Syncing) return Objects.hashCode(this.progress)
            return Objects.hashCode(this.javaClass.name)
        }
    }

    sealed class SyncError : Throwable() {
        class NotStarted : SyncError()
        class NoNetworkConnection : SyncError()
        class NoTransactionSource : SyncError()
    }

    sealed class TransactionError : Throwable() {
        class NotSupportedContract(val contract: Contract) : TransactionError()
        class InvalidCreatedTransaction(val rawDataHex: String) : TransactionError()
        class NoFunctionSelector(val triggerSmartContract: TriggerSmartContract) : TransactionError()
        class NoParameter(val triggerSmartContract: TriggerSmartContract) : TransactionError()
        class NoFeeLimit(val triggerSmartContract: TriggerSmartContract) : TransactionError()

        /**
         * The transaction was handed to a node that gave no answer, and no node the kit could
         * ask has it. It may be in the network, or still get there: sending again builds a
         * second transaction and can pay twice. [txId] is the transaction's id, to look it up.
         */
        class BroadcastUnconfirmed(val txId: String, override val cause: Throwable?) : TransactionError() {
            override val message: String
                get() = "Broadcast of $txId was not confirmed: ${cause?.message}"
        }
    }

    /** Why the result of an [ISigner] was refused. Nothing was broadcast */
    sealed class SignError : Throwable() {
        /** The signer's public key is not a point on secp256k1 in compressed or uncompressed form */
        class InvalidPublicKey : SignError()

        /** The signature is not 65 bytes */
        class InvalidSignatureLength : SignError()

        /** The signature has an unknown recovery id, or is not a signature of the hash by the signer's public key */
        class InvalidSignature : SignError()
    }

    companion object {

        fun init() {
            Security.removeProvider(BouncyCastleProvider.PROVIDER_NAME)
            Security.addProvider(InternalBouncyCastleProvider.getInstance())
        }

        fun clear(context: Context, network: Network, walletId: String) {
            TronDatabaseManager.clear(context, network, walletId)
        }

        fun getAddress(seed: ByteArray, network: Network): Address {
            val privateKey = Signer.privateKey(seed, network)
            return Signer.address(privateKey, network)
        }

        fun getInstance(
            application: Application,
            seed: ByteArray,
            network: Network,
            rpcSource: RpcSource,
            transactionSource: TransactionSource?,
            walletId: String
        ): TronKit {
            val address = getAddress(seed, network)
            return getInstance(application, address, network, rpcSource, transactionSource, walletId)
        }

        fun getInstance(
            application: Application,
            address: Address,
            network: Network,
            rpcSource: RpcSource,
            transactionSource: TransactionSource?,
            walletId: String,
            // Gasless (e.g. GasFree CREATE2) accounts may hold TRC20 balances
            // before the account exists on-chain — keeps the watched-token
            // balanceOf sync running for inactive accounts.
            gaslessAccount: Boolean = false
        ): TronKit {
            val tronGridProvider = FailoverNodeProvider.forSource(rpcSource)

            val historyProvider: IHistoryProvider? = transactionSource?.let { source ->
                when (source.type) {
                    is TransactionSource.SourceType.TronGrid ->
                        TronGridProvider(source.type.url, source.type.apiKeys)
                    is TransactionSource.SourceType.TronScan ->
                        TronScanProvider(source.type.url, source.type.apiKey)
                }
            }

            val syncTimer = SyncTimer(30, ConnectionManager(application))
            val mainDatabase = TronDatabaseManager.getMainDatabase(application, network, walletId)
            val storage = Storage(mainDatabase)
            val accountInfoManager = AccountInfoManager(storage)
            val decorationManager = DecorationManager(storage).apply {
                addTransactionDecorator(Trc20TransactionDecorator(address))
            }
            val transactionManager = TransactionManager(address, storage, decorationManager, Gson())
            val chainParameterManager = ChainParameterManager(tronGridProvider, storage)

            val transactionSyncer = historyProvider?.let {
                TransactionSyncer(it, transactionManager, storage, address)
            }

            val syncer = Syncer(
                address = address,
                syncTimer = syncTimer,
                rpcApiProvider = tronGridProvider,
                nodeApiProvider = tronGridProvider,
                historyProvider = historyProvider,
                accountInfoManager = accountInfoManager,
                chainParameterManager = chainParameterManager,
                storage = storage,
                gaslessAccount = gaslessAccount
            )

            // The history is served by a node too. It is asked whether it has a transaction
            // whose broadcast went unanswered, unless the RPC source already goes to it.
            val historyUrl = (transactionSource?.type as? TransactionSource.SourceType.TronGrid)?.url?.toString()
            val historyNode = (historyProvider as? INodeApiProvider)
                ?.takeIf { rpcSource.urls.none { url -> url.toString() == historyUrl } }
            val transactionSender = TransactionSender(tronGridProvider, lookupOnlyNodes = listOfNotNull(historyNode))
            val feeProvider = FeeProvider(tronGridProvider, tronGridProvider, chainParameterManager)
            val allowanceManager = AllowanceManager(address, tronGridProvider)

            return TronKit(
                address,
                network,
                syncer,
                transactionSyncer,
                accountInfoManager,
                transactionManager,
                transactionSender,
                feeProvider,
                chainParameterManager,
                allowanceManager
            )
        }

        // Backward-compatible overload — both sources from TronGrid with the same keys
        fun getInstance(
            application: Application,
            seed: ByteArray,
            network: Network,
            tronGridApiKeys: List<String>,
            walletId: String
        ): TronKit = getInstance(
            application,
            seed,
            network,
            RpcSource.tronGrid(network, tronGridApiKeys),
            TransactionSource.tronGrid(network, tronGridApiKeys),
            walletId
        )

        fun getInstance(
            application: Application,
            address: Address,
            network: Network,
            tronGridApiKeys: List<String>,
            walletId: String
        ): TronKit = getInstance(
            application,
            address,
            network,
            RpcSource.tronGrid(network, tronGridApiKeys),
            TransactionSource.tronGrid(network, tronGridApiKeys),
            walletId
        )
    }
}
