package io.horizontalsystems.tronkit.network

import retrofit2.HttpException

/**
 * A broadcast that failed, where at least one of the nodes it was handed to gave no answer.
 * That node may have taken the transaction. [cause] is the failure the broadcast ended with.
 */
internal class BroadcastUnansweredException(override val cause: Throwable) : Exception(cause.message, cause)

/**
 * Whether a failed broadcast is the node's word that it did not take the transaction: its own
 * refusal, or an HTTP refusal of the request (bad credentials, a rate limit), which never got
 * as far as the node's transaction pool. Anything else leaves it open: no connection, a
 * timeout, an answer that cannot be read, a gateway's 5xx after the node may have been reached.
 */
internal fun saysTheNodeDidNotTakeIt(error: Throwable): Boolean = when (error) {
    is NodeResponseError -> true
    is HttpException -> error.code() in 400..499
    else -> false
}
