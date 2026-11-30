package zw.co.airvote.smsgateway

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

internal object Vault {
    private const val Alias = "airvote-sms-v1"

    @Synchronized
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(Alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(
                    Alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
            generateKey()
        }
    }

    fun seal(text: String, purpose: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(purpose.toByteArray())
        return Base64.encodeToString(cipher.iv + cipher.doFinal(text.toByteArray()), Base64.NO_WRAP)
    }

    fun open(text: String, purpose: String): String {
        val bytes = Base64.decode(text, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, 12))
        cipher.updateAAD(purpose.toByteArray())
        return cipher.doFinal(bytes, 12, bytes.size - 12).decodeToString()
    }
}

internal data class GatewayConfig(
    val url: String,
    val id: String,
    val token: String,
    val station: String,
    val logo: String,
    val prefix: String,
    val enabled: Boolean,
) {
    fun applyServer(data: JSONObject) = copy(
        station = data.getString("station"),
        logo = data.getString("station_logo_url"),
        prefix = data.getString("prefix"),
        enabled = data.getBoolean("enabled"),
    )

    fun json() = JSONObject().put("url", url).put("id", id).put("token", token)
        .put("station", station).put("logo", logo).put("prefix", prefix).put("enabled", enabled)
}

internal data class Binding(val id: Int, val slot: Int, val operator: String)

internal class GatewayStore(context: Context) {
    private val prefs = context.getSharedPreferences("gateway", Context.MODE_PRIVATE)

    fun config(): GatewayConfig? {
        val encrypted = prefs.getString("config", null) ?: return null
        val data = JSONObject(Vault.open(encrypted, "config"))
        return GatewayConfig(
            data.getString("url"), data.getString("id"), data.getString("token"),
            data.getString("station"), data.getString("logo"), data.getString("prefix"),
            data.getBoolean("enabled"),
        )
    }

    fun save(config: GatewayConfig) = synchronized(configuration) {
        check(prefs.edit().putString("config", Vault.seal(config.json().toString(), "config")).commit())
    }

    fun updateFromHeartbeat(previous: GatewayConfig, next: GatewayConfig): Boolean =
        synchronized(configuration) {
            val current = config()
            if (current == null || current.id != previous.id || current.token != previous.token) return@synchronized false
            save(next)
            true
        }

    fun binding(): Binding? {
        val id = prefs.getInt("subscription", -1)
        if (id < 0) return null
        return Binding(id, prefs.getInt("slot", -1), prefs.getString("operator", "")!!)
    }

    fun bind(binding: Binding) {
        check(prefs.edit().putInt("subscription", binding.id).putInt("slot", binding.slot)
            .putString("operator", binding.operator).commit())
    }

    fun status(value: String) {
        prefs.edit().putString("status", value).apply()
    }

    fun status(): String = prefs.getString("status", "")!!
    fun lastSync(): Long = prefs.getLong("last_sync", 0)
    fun synced() { prefs.edit().putLong("last_sync", System.currentTimeMillis()).apply() }

    fun clear() = synchronized(configuration) { check(prefs.edit().clear().commit()) }

    companion object {
        private val configuration = Any()
        val captureLock = Mutex()
    }
}

@Entity
internal data class QueuedSms(
    @PrimaryKey val id: String,
    val receivedAt: Long,
    val payload: String?,
    val status: String = "Pending",
    val attempts: Int = 0,
    val dueAt: Long = 0,
    val error: String = "",
)

@Dao
internal interface QueueDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun enqueue(row: QueuedSms)

    @Query("SELECT * FROM QueuedSms ORDER BY receivedAt DESC LIMIT 100")
    fun recent(): Flow<List<QueuedSms>>

    @Query("SELECT status, COUNT(*) AS total FROM QueuedSms GROUP BY status")
    fun counts(): Flow<List<QueueCount>>

    @Query("SELECT COUNT(*) FROM QueuedSms WHERE status != 'Delivered'")
    suspend fun undelivered(): Int

    @Query("SELECT COUNT(*) FROM QueuedSms WHERE status = 'Failed'")
    suspend fun failed(): Int

    @Query("SELECT * FROM QueuedSms WHERE status IN ('Pending','Retrying','Sending') AND dueAt <= :now ORDER BY receivedAt, id LIMIT 40")
    suspend fun ready(now: Long): List<QueuedSms>

    @Query("SELECT MIN(dueAt) FROM QueuedSms WHERE status IN ('Pending','Retrying','Sending')")
    suspend fun nextDue(): Long?

    @Query("UPDATE QueuedSms SET status = :status, attempts = :attempts, dueAt = :dueAt, error = :error, payload = CASE WHEN :status = 'Delivered' THEN NULL ELSE payload END WHERE id = :id")
    suspend fun update(id: String, status: String, attempts: Int = 0, dueAt: Long = 0, error: String = "")

    @Query("UPDATE QueuedSms SET status = 'Pending', attempts = 0, dueAt = 0, error = '' WHERE status = 'Failed'")
    suspend fun retryFailed()

    @Query("DELETE FROM QueuedSms WHERE status = 'Delivered'")
    suspend fun clearDelivered()

    @Query("DELETE FROM QueuedSms WHERE status = 'Delivered' AND receivedAt < :threshold")
    suspend fun prune(threshold: Long)
}

internal data class QueueCount(val status: String, val total: Int)

@Database(entities = [QueuedSms::class], version = 1)
internal abstract class GatewayDatabase : RoomDatabase() {
    abstract fun queue(): QueueDao

    companion object {
        @Volatile private var instance: GatewayDatabase? = null

        fun get(context: Context): GatewayDatabase = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(
                context.applicationContext, GatewayDatabase::class.java, "gateway.db",
            ).build().also { instance = it }
        }
    }
}
