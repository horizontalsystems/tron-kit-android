package io.horizontalsystems.tronkit.transaction

import com.google.gson.Gson
import com.google.gson.JsonParser
import com.google.protobuf.ByteString
import io.horizontalsystems.tronkit.hexStringToByteArray
import io.horizontalsystems.tronkit.network.CreatedTransaction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tron.protos.Protocol.Transaction

// A transaction built elsewhere may carry a memo. The memo must survive the trip through the
// kit's model, since the node broadcasts what that model says, and it must be paid for: it
// makes the transaction longer and the network charges a fee for it.
class CreatedTransactionFeeTest {

    private val memo = "=:r:thor1dheycdevq39qlkxs2a6wuuzyn4aqxhve4qxtxt:5944047459:uws:100"
    private val memoHex = memo.toByteArray().joinToString("") { "%02x".format(it) }

    // A TRX transfer of 100 TRX with [memo] in its data field.
    private val rawDataHex = "0a0227e222085faafa41f460450740a0ccacb5aa345242" + memoHex +
        "5a68080112640a2d747970652e676f6f676c65617069732e636f6d2f70726f746f636f6c2e5472616e73666572436f6e7472616374" +
        "12330a1541eca9bc828a3005b9a3b909f2cc5c2a54794de05f121541fcce0e356a4bdf657c1a62c343bf965b039e517b1880c2d72f" +
        "70c0f7a8b5aa34"

    private val json = """
        {
          "visible": false,
          "txID": "edb9f19ca5f02bce78e114396533d1d8ab4baccc591bd43f79854008485c5aba",
          "raw_data": {
            "ref_block_bytes": "27e2",
            "ref_block_hash": "5faafa41f4604507",
            "expiration": 1798092564000,
            "data": "$memoHex",
            "contract": [{
              "parameter": {
                "value": {
                  "owner_address": "41eca9bc828a3005b9a3b909f2cc5c2a54794de05f",
                  "to_address": "41fcce0e356a4bdf657c1a62c343bf965b039e517b",
                  "amount": 100000000
                },
                "type_url": "type.googleapis.com/protocol.TransferContract"
              },
              "type": "TransferContract"
            }],
            "timestamp": 1798092504000
          },
          "raw_data_hex": "$rawDataHex"
        }
    """.trimIndent()

    private val gson = Gson()
    private val rawData = Transaction.raw.parseFrom(rawDataHex.hexStringToByteArray())
    private val rawDataWithoutMemo = rawData.toBuilder().clearData().build()

    private val bandwidth = Fee.Bandwidth(points = 268, price = 1000)
    private val energy = Fee.Energy(required = 64_285, price = 100)

    @Test
    fun memoSurvivesTheModel() {
        val transaction = gson.fromJson(json, CreatedTransaction::class.java)

        assertEquals(memoHex, transaction.raw_data.data)

        val sent = JsonParser.parseString(gson.toJson(transaction.raw_data)).asJsonObject
        assertEquals(memoHex, sent.get("data").asString)
    }

    @Test
    fun transactionWithoutMemoSendsNoDataField() {
        val withoutMemo = JsonParser.parseString(json).asJsonObject
        withoutMemo.getAsJsonObject("raw_data").remove("data")
        val transaction = gson.fromJson(withoutMemo, CreatedTransaction::class.java)

        val sent = JsonParser.parseString(gson.toJson(transaction.raw_data)).asJsonObject
        assertFalse(sent.has("data"))
    }

    @Test
    fun memoIsReadFromTheSignedBytes() {
        assertTrue(FeeProvider.hasMemo(rawData))
        assertEquals(ByteString.copyFromUtf8(memo), rawData.data)
        assertFalse(FeeProvider.hasMemo(rawDataWithoutMemo))
    }

    // 202 bytes of raw data, 3 to frame them, 67 for the signature, 64 for the result.
    @Test
    fun bandwidthIsThatOfTheSignedBytes() {
        assertEquals(336, FeeProvider.bandwidthPoints(rawData))
        // The memo and the two bytes that frame it.
        assertEquals(336 - (memo.length + 2).toLong(), FeeProvider.bandwidthPoints(rawDataWithoutMemo))
    }

    @Test
    fun memoAddsItsBytesAndItsFee() {
        val fees = FeeProvider.feesOfCreatedTransaction(listOf(energy, bandwidth), rawData, memoFee = 1_000_000)

        assertEquals(listOf(energy, Fee.Bandwidth(points = 336, price = 1000), Fee.Memo(1_000_000)), fees)
        assertEquals(64_285 * 100L + 336_000 + 1_000_000, fees.sumOf { it.feeInSuns })
    }

    @Test
    fun noMemoNoMemoFee() {
        val fees = FeeProvider.feesOfCreatedTransaction(listOf(bandwidth), rawDataWithoutMemo, memoFee = 1_000_000)

        assertEquals(listOf(Fee.Bandwidth(points = 268, price = 1000)), fees)
    }

    @Test
    fun networkWithoutMemoFeeChargesNone() {
        val fees = FeeProvider.feesOfCreatedTransaction(listOf(bandwidth), rawData, memoFee = 0)

        assertEquals(listOf(Fee.Bandwidth(points = 336, price = 1000)), fees)
    }

    // An activation is charged as a whole: its bandwidth is not the transaction's size.
    @Test
    fun accountActivationKeepsItsBandwidth() {
        val activation = listOf(Fee.Bandwidth(points = 100, price = 1000), Fee.AccountActivation(1_000_000))

        val fees = FeeProvider.feesOfCreatedTransaction(activation, rawData, memoFee = 1_000_000)

        assertEquals(activation + Fee.Memo(1_000_000), fees)
    }
}
