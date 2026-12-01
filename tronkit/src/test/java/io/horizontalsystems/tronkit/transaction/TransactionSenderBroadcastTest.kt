package io.horizontalsystems.tronkit.transaction

import io.horizontalsystems.tronkit.TronKit.TransactionError
import io.horizontalsystems.tronkit.network.BroadcastUnansweredException
import io.horizontalsystems.tronkit.network.FakeNode
import io.horizontalsystems.tronkit.network.NodeResponseError
import io.horizontalsystems.tronkit.network.createdTransaction
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.fail
import org.junit.Test
import okhttp3.ResponseBody.Companion.toResponseBody
import retrofit2.HttpException
import retrofit2.Response
import java.io.IOException

// A broadcast that fails is only a failure if no node has the transaction. Reporting a
// delivered transaction as failed makes the user send again, and that is a second payment.
class TransactionSenderBroadcastTest {

    private val node = FakeNode("node")
    private val sender = TransactionSender(node, deliveryCheckTimeoutMs = 200)
    private val transaction = createdTransaction()
    private val signature = ByteArray(65)

    private fun broadcastFailsWith(error: Throwable) {
        node.onCall = { method -> if (method == "broadcastTransaction") throw error }
    }

    private fun nodeError(code: String) = NodeResponseError("broadcastTransaction error: $code - ", code)

    private fun broadcastFailure(): Throwable = runBlocking {
        try {
            sender.broadcast(transaction, signature)
        } catch (error: Throwable) {
            return@runBlocking error
        }
        fail("expected the broadcast to fail")
        throw IllegalStateException()
    }

    @Test
    fun acceptedTransactionIsNotLookedUp() = runBlocking {
        sender.broadcast(transaction, signature)

        assertEquals(listOf("broadcastTransaction"), node.calls)
    }

    @Test
    fun duplicateIsSuccessWithoutLookup() = runBlocking {
        broadcastFailsWith(nodeError("DUP_TRANSACTION_ERROR"))

        sender.broadcast(transaction, signature)

        assertEquals(listOf("broadcastTransaction"), node.calls)
    }

    // The first node took the transaction but its answer was lost; the retry reaches the next
    // node after the transaction's minute has passed, so that node calls it expired.
    @Test
    fun expiredForADeliveredTransactionIsSuccess() = runBlocking {
        broadcastFailsWith(nodeError("TRANSACTION_EXPIRATION_ERROR"))
        node.onChain = { true }

        sender.broadcast(transaction, signature)

        assertEquals(listOf("broadcastTransaction", "isTransactionOnChain"), node.calls)
    }

    @Test
    fun expiredForATransactionNobodyHasKeepsTheError() {
        val error = nodeError("TRANSACTION_EXPIRATION_ERROR")
        broadcastFailsWith(error)

        assertSame(error, broadcastFailure())
    }

    @Test
    fun rejectedTransactionKeepsTheError() {
        val error = nodeError("CONTRACT_VALIDATE_ERROR")
        broadcastFailsWith(error)

        assertSame(error, broadcastFailure())
    }

    @Test
    fun lostAnswerForADeliveredTransactionIsSuccess() = runBlocking {
        broadcastFailsWith(IOException("timeout"))
        node.onChain = { true }

        sender.broadcast(transaction, signature)
    }

    // The node gave no answer and cannot be asked either: it may have taken the transaction
    @Test
    fun broadcastNoNodeAnsweredIsUnconfirmed() {
        val error = IOException("broadcast timeout")
        node.onCall = { method ->
            throw if (method == "broadcastTransaction") error else IOException("lookup timeout")
        }

        val failure = broadcastFailure() as TransactionError.BroadcastUnconfirmed
        assertEquals(transaction.txID, failure.txId)
        assertSame(error, failure.cause)
    }

    @Test
    fun unansweredBroadcastNoNodeHasYetIsUnconfirmed() {
        broadcastFailsWith(IOException("broadcast timeout"))

        assertEquals(transaction.txID, (broadcastFailure() as TransactionError.BroadcastUnconfirmed).txId)
    }

    @Test
    fun lookupThatTakesTooLongLeavesAnUnansweredBroadcastUnconfirmed() {
        broadcastFailsWith(IOException("broadcast timeout"))
        node.onChain = {
            delay(5_000)
            true
        }

        assertEquals(transaction.txID, (broadcastFailure() as TransactionError.BroadcastUnconfirmed).txId)
    }

    // An earlier node gave no answer; what the next one refused it with does not settle it
    @Test
    fun refusalAfterAnUnansweredNodeIsUnconfirmed() {
        val refusal = nodeError("TRANSACTION_EXPIRATION_ERROR")
        broadcastFailsWith(BroadcastUnansweredException(refusal))

        val failure = broadcastFailure() as TransactionError.BroadcastUnconfirmed
        assertSame(refusal, failure.cause)
    }

    @Test
    fun duplicateAfterAnUnansweredNodeIsSuccess() = runBlocking {
        broadcastFailsWith(BroadcastUnansweredException(nodeError("DUP_TRANSACTION_ERROR")))

        sender.broadcast(transaction, signature)

        assertEquals(listOf("broadcastTransaction"), node.calls)
    }

    // The request never reached the node's pool: nothing was sent
    @Test
    fun httpRefusalKeepsTheError() {
        val error = HttpException(Response.error<Any>(429, "".toResponseBody(null)))
        broadcastFailsWith(error)

        assertSame(error, broadcastFailure())
    }

    // The node the transaction went through is gone. A node that only serves lookups has it
    @Test
    fun lookupOnlyNodeThatHasTheTransactionMakesItSuccess() = runBlocking {
        val historyNode = FakeNode("history").apply { onChain = { true } }
        val sender = TransactionSender(node, deliveryCheckTimeoutMs = 200, lookupOnlyNodes = listOf(historyNode))
        node.onCall = { throw IOException("down") }

        sender.broadcast(transaction, signature)

        assertEquals(listOf("isTransactionOnChain"), historyNode.calls)
    }

    // Nothing is ever sent through a node that is there for lookups
    @Test
    fun lookupOnlyNodeIsNotBroadcastThrough() {
        val historyNode = FakeNode("history")
        val sender = TransactionSender(node, deliveryCheckTimeoutMs = 200, lookupOnlyNodes = listOf(historyNode))
        node.onCall = { throw IOException("down") }

        try {
            runBlocking { sender.broadcast(transaction, signature) }
            fail("expected the broadcast to fail")
        } catch (expected: TransactionError.BroadcastUnconfirmed) {
            assertEquals(listOf("isTransactionOnChain"), historyNode.calls)
        }
    }

    // The block comes a few seconds after the broadcast: asked again, a node has it
    @Test
    fun unconfirmedTransactionIsFoundWhenAskedAgainLater() = runBlocking {
        broadcastFailsWith(IOException("broadcast timeout"))
        broadcastFailure()

        assertEquals(false, sender.isOnChain(transaction.txID))
        node.onChain = { true }
        assertEquals(true, sender.isOnChain(transaction.txID))
    }

    // Kept for the caller that finds it on chain later and lists it as sent, and given once
    @Test
    fun unconfirmedTransactionIsKeptAndGivenOnce() {
        broadcastFailsWith(IOException("broadcast timeout"))
        broadcastFailure()

        assertSame(transaction, sender.takeUnconfirmed(transaction.txID))
        assertEquals(null, sender.takeUnconfirmed(transaction.txID))
    }

    @Test
    fun refusedTransactionIsNotKept() {
        broadcastFailsWith(nodeError("CONTRACT_VALIDATE_ERROR"))
        broadcastFailure()

        assertEquals(null, sender.takeUnconfirmed(transaction.txID))
    }

    @Test
    fun gatewayErrorIsUnconfirmed() {
        broadcastFailsWith(HttpException(Response.error<Any>(504, "".toResponseBody(null))))

        assertEquals(transaction.txID, (broadcastFailure() as TransactionError.BroadcastUnconfirmed).txId)
    }
}
