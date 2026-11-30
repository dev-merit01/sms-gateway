package zw.co.airvote.smsgateway

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Telephony
import android.telephony.SubscriptionInfo
import android.telephony.SubscriptionManager
import androidx.core.content.ContextCompat
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.json.JSONObject

internal object SimGate {
    fun subscriptions(context: Context): List<SubscriptionInfo> = try {
        context.getSystemService(SubscriptionManager::class.java)?.activeSubscriptionInfoList.orEmpty()
    } catch (_: SecurityException) {
        emptyList()
    } catch (_: UnsupportedOperationException) {
        emptyList()
    }

    fun binding(info: SubscriptionInfo) =
        Binding(info.subscriptionId, info.simSlotIndex, info.carrierName?.toString().orEmpty())

    fun active(context: Context, expected: Binding): Boolean =
        expected.slot >= 0 && subscriptions(context).any {
            it.subscriptionId == expected.id && it.simSlotIndex == expected.slot
        }

    fun hasPermissions(context: Context): Boolean =
        listOf(Manifest.permission.RECEIVE_SMS, Manifest.permission.READ_PHONE_STATE).all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }

    @Suppress("DEPRECATION")
    fun receivingId(intent: Intent): Int? {
        val extras = intent.extras ?: return null
        val keys = listOf(SubscriptionManager.EXTRA_SUBSCRIPTION_INDEX, "subscription")
        val metadata = keys.filter(extras::containsKey)
        if (metadata.isEmpty()) return null
        val ids = metadata.map { key ->
            when (val value = extras.get(key)) {
                is Int -> value.takeIf { it >= 0 }
                is Long -> value.takeIf { it in 0L..Int.MAX_VALUE.toLong() }?.toInt()
                else -> null
            }
        }
        return ids.firstOrNull()?.takeIf { value -> ids.all { it == value } }
    }
}

internal object VoteEligibility {
    private val telephone = Regex("""\+?[0-9][0-9 ()-]{6,22}""")

    private val privateNotice = Regex(
        """\b(?:otp|one[- ]time password|verification code)\b[^\d\n]{0,28}\d{4,8}\b|\b(?:transaction alert|never share this code)\b""",
        RegexOption.IGNORE_CASE,
    )

    fun allowed(sender: String, body: String, prefix: String): Boolean {
        if (!telephone.matches(sender) || body.length !in 1..2048) return false
        if (!Regex("[A-Z][A-Z0-9]{1,15}").matches(prefix)) return false
        if (privateNotice.containsMatchIn(body)) return false
        val token = Regex("""^(${Regex.escape(prefix)})[\s:]+\S""", RegexOption.IGNORE_CASE)
        return token.containsMatchIn(body.trim())
    }

    fun deliveryId(gateway: String, subscription: Int, pdus: List<ByteArray>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(gateway.toByteArray())
        digest.update(ByteBuffer.allocate(4).putInt(subscription).array())
        for (pdu in pdus) {
            digest.update(ByteBuffer.allocate(4).putInt(pdu.size).array())
            digest.update(pdu)
        }
        val bytes = digest.digest()
        bytes[6] = ((bytes[6].toInt() and 0x0f) or 0x80).toByte()
        bytes[8] = ((bytes[8].toInt() and 0x3f) or 0x80).toByte()
        return ByteBuffer.wrap(bytes).let { UUID(it.long, it.long).toString() }
    }
}

class VotingSmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val receivedAt = System.currentTimeMillis()
        val pending = goAsync()
        val app = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                withTimeout(8_000) {
                    GatewayStore.captureLock.withLock { capture(app, intent, receivedAt) }
                }
            } catch (_: Exception) {
                GatewayStore(app).status("SMS capture failed. Check permissions and device storage.")
            } finally {
                pending.finish()
            }
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun capture(context: Context, intent: Intent, receivedAt: Long) {
        val store = GatewayStore(context)
        if (!SimGate.hasPermissions(context)) return
        val expected = store.binding() ?: return
        if (!SimGate.active(context, expected)) {
            store.status("Voting SIM changed. Confirm the official SIM again.")
            return
        }
        val receivingId = SimGate.receivingId(intent)
        if (receivingId == null) {
            store.status("An incoming SMS had no reliable SIM identity. Forwarding was blocked.")
            return
        }
        if (receivingId != expected.id) return

        val config = store.config() ?: return
        if (!config.enabled) return
        val parts = Telephony.Sms.Intents.getMessagesFromIntent(intent)
        if (parts.isNullOrEmpty() || parts.any { it == null }) return
        val sender = parts.first().originatingAddress ?: return
        if (parts.any { it.originatingAddress != sender || it.messageBody == null }) return
        val body = parts.joinToString("") { it.messageBody }
        if (!VoteEligibility.allowed(sender, body, config.prefix)) return

        val pdus = (intent.extras?.get("pdus") as? Array<*>)?.map {
            it as? ByteArray ?: return
        } ?: return
        if (pdus.size != parts.size) return
        val id = VoteEligibility.deliveryId(config.id, receivingId, pdus)
        val payload = JSONObject().put("message_id", id).put("sender", sender)
            .put("message", body).put("received_at", Instant.ofEpochMilli(receivedAt).toString())
        GatewayDatabase.get(context).queue().enqueue(
            QueuedSms(id, receivedAt, Vault.seal(payload.toString(), id)),
        )
        GatewayWork.kick(context)
    }
}
