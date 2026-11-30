package zw.co.airvote.smsgateway

import android.content.Intent
import android.telephony.SubscriptionManager
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class GatewayStorageTest {
    @Test fun rejectsMissingConflictingAndMalformedSubscriptionMetadata() {
        val key = SubscriptionManager.EXTRA_SUBSCRIPTION_INDEX
        assertNull(SimGate.receivingId(Intent()))
        assertNull(SimGate.receivingId(Intent().putExtra("slot", 0)))
        assertNull(SimGate.receivingId(Intent().putExtra(key, 2).putExtra("subscription", 3L)))
        assertNull(SimGate.receivingId(Intent().putExtra(key, -1)))
        assertNull(SimGate.receivingId(Intent().putExtra(key, "2")))
        assertEquals(2, SimGate.receivingId(Intent().putExtra(key, 2).putExtra("subscription", 2L)))
    }

    @Test fun acknowledgesQueueExactlyOnceAndErasesDeliveredPayload() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, GatewayDatabase::class.java).build()
        try {
            val dao = db.queue()
            val body = "Synthetic SMS test"
            val encrypted = Vault.seal(body, "receipt-one")
            assertFalse(encrypted.contains(body))
            assertEquals(body, Vault.open(encrypted, "receipt-one"))
            dao.enqueue(QueuedSms("receipt-one", 3L, encrypted))
            dao.enqueue(QueuedSms("receipt-one", 4L, Vault.seal("Duplicate", "receipt-one")))
            assertEquals(1, dao.undelivered())
            assertEquals(3L, dao.ready(5L).single().receivedAt)
            dao.update("receipt-one", "Delivered")
            assertEquals(0, dao.undelivered())
            assertNull(dao.recent().first().single().payload)
        } finally {
            db.close()
        }
    }
}
