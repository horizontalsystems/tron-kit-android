package io.horizontalsystems.tronkit.network

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch

// Whether any of the nodes holds the transaction in a block.
//
// A node that does not have it says nothing about the others: another node may be the one
// that took it, and a node can be a few blocks behind. So every node is asked, and one that
// has it is enough. A node that cannot be asked counts as not having it.
//
// All are asked at once and the first that has it ends the lookup: asked in turn, a node
// that stays silent would use up the time the caller allows before the next one is reached.
internal suspend fun anyNodeHasTransaction(nodes: List<INodeApiProvider>, txID: String): Boolean =
    channelFlow {
        nodes.forEach { node ->
            launch { send(hasTransaction(node, txID)) }
        }
    }.firstOrNull { it } ?: false

private suspend fun hasTransaction(node: INodeApiProvider, txID: String): Boolean =
    try {
        node.isTransactionOnChain(txID)
    } catch (error: CancellationException) {
        throw error
    } catch (error: Throwable) {
        false
    }
