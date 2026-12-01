package io.horizontalsystems.tronkit.transaction

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.Gson
import io.horizontalsystems.tronkit.database.MainDatabase
import io.horizontalsystems.tronkit.database.Storage
import io.horizontalsystems.tronkit.decoration.DecorationManager
import io.horizontalsystems.tronkit.hexStringToByteArray
import io.horizontalsystems.tronkit.models.Address
import io.horizontalsystems.tronkit.models.Transaction
import io.horizontalsystems.tronkit.network.CreatedTransaction
import io.horizontalsystems.tronkit.network.RawData
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

// A transaction the kit sent is listed at once, as pending, and the history sync confirms it
// later. The two can come in the other order: a send that is only known to be out some time
// after its broadcast (a duplicate on a later node, a lookup that finds it in a block,
// TronKit.confirmSent) may be listed after the history has already brought it.
@RunWith(AndroidJUnit4::class)
class SentTransactionRecordTest {

    private val txId = "2d55" + "0".repeat(56) + "a84b"
    private val hash = txId.hexStringToByteArray()
    private val sent = CreatedTransaction(
        visible = false,
        txID = txId,
        raw_data = RawData(emptyList(), "0001", "0002", expiration = 1_060_000, timestamp = 1_000_000, fee_limit = null),
        raw_data_hex = "0a02",
        Error = null,
    )

    private lateinit var database: MainDatabase
    private lateinit var storage: Storage
    private lateinit var manager: TransactionManager

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        database = Room.inMemoryDatabaseBuilder(context, MainDatabase::class.java).build()
        storage = Storage(database)
        manager = TransactionManager(
            Address.fromHex("41" + "d4".repeat(20)),
            storage,
            DecorationManager(storage),
            Gson(),
        )
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun sentTransactionIsListedAsPending() {
        manager.handle(sent)

        val row = storage.getTransactions(listOf(hash)).single()
        assertFalse(row.confirmed)
        assertEquals(1_000_000L, row.timestamp)
    }

    // The history sync has moved its checkpoint past the transaction by then, so a row that
    // was put back to pending would never be confirmed again
    @Test
    fun sentTransactionTheHistoryAlreadyBroughtStaysConfirmed() {
        storage.saveTransactions(
            listOf(
                Transaction(
                    hash = hash,
                    timestamp = 1_003_000,
                    confirmed = true,
                    isFailed = true,
                    blockNumber = 88_478_247,
                    fee = 267_000,
                    netFee = 267_000,
                    contractsRaw = "[]",
                )
            )
        )
        storage.markTransactionsAsProcessed()

        manager.handle(sent)

        val row = storage.getTransactions(listOf(hash)).single()
        assertTrue(row.confirmed)
        assertTrue(row.isFailed)
        assertEquals(88_478_247L, row.blockNumber)
        assertEquals(267_000L, row.fee)
        assertEquals(1_003_000L, row.timestamp)
    }
}
