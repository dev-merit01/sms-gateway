package zw.co.airvote.smsgateway

import android.content.Context
import android.os.Build
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.random.Random

internal data class ApiResult(val status: Int, val json: JSONObject)

internal object GatewayApi {
    private val client = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .callTimeout(20, TimeUnit.SECONDS)
        .build()

    fun origin(input: String): String? = input.trim().toHttpUrlOrNull()?.takeIf {
        it.isHttps && it.username.isEmpty() && it.password.isEmpty() &&
            it.encodedPath == "/" && it.query == null && it.fragment == null
    }?.toString()

    suspend fun send(url: String, endpoint: String, data: JSONObject, gateway: GatewayConfig? = null) =
        withContext(Dispatchers.IO) {
            val request = Request.Builder().url(url + "api/v1/sms-gateway/" + endpoint + "/")
                .post(data.toString().toRequestBody("application/json".toMediaType()))
            if (gateway != null) request.header("Authorization", "Bearer ${gateway.id}.${gateway.token}")
            client.newCall(request.build()).execute().use { response ->
                val json = try {
                    JSONObject(response.peekBody(16_384).string())
                } catch (_: JSONException) {
                    JSONObject()
                }
                ApiResult(response.code, json)
            }
        }
}

internal object GatewayWork {
    private const val Immediate = "airvote-sms-sync"
    private const val Scheduled = "airvote-sms-heartbeat"
    private val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    fun kick(context: Context) {
        WorkManager.getInstance(context).enqueueUniqueWork(
            Immediate, ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<GatewayWorker>().setConstraints(constraints).build(),
        )
    }

    fun schedule(context: Context) {
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            Scheduled, ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<HeartbeatWorker>(15, TimeUnit.MINUTES)
                .setConstraints(constraints).build(),
        )
        kick(context)
    }
}

class HeartbeatWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        GatewayWork.kick(applicationContext)
        return Result.success()
    }
}

class GatewayWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private val store = GatewayStore(context)
    private val queue = GatewayDatabase.get(context).queue()

    override suspend fun doWork(): Result {
        try {
            var config = store.config() ?: return Result.success()
            val pending = queue.undelivered()
            val failed = queue.failed()
            val heartbeat = GatewayApi.send(
                config.url, "heartbeat", JSONObject().put("app_version", BuildConfig.VERSION_NAME)
                    .put("sim_ready", simReady()).put("pending", pending - failed).put("failed", failed)
                    .put("device_model", Build.MODEL.take(100)).put("android_sdk", Build.VERSION.SDK_INT),
                config,
            )
            if (heartbeat.status == 401) {
                store.updateFromHeartbeat(config, config.copy(enabled = false))
                store.status("Gateway credentials were revoked or expired. Contact AirVote administration.")
                return Result.success()
            }
            if (heartbeat.status == 403) {
                store.status("SMS voting is disabled for this station.")
                return Result.success()
            }
            if (heartbeat.status != 200) return Result.retry()
            val refreshed = config.applyServer(heartbeat.json)
            if (!store.updateFromHeartbeat(config, refreshed)) return Result.success()
            config = refreshed
            store.synced()
            if (store.status() == "Connection test requested." ||
                store.status() == "AirVote is unreachable. Pending messages will retry."
            ) store.status("")
            if (!config.enabled || !simReady()) return Result.success()
            queue.prune(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(30))
            for (row in queue.ready(System.currentTimeMillis())) {
                if (store.config()?.token != config.token || !simReady()) return Result.success()
                queue.update(row.id, "Sending", row.attempts)
                val payload = try {
                    JSONObject(Vault.open(requireNotNull(row.payload), row.id))
                } catch (_: Exception) {
                    queue.update(row.id, "Failed", error = "Cannot unlock stored SMS")
                    continue
                }
                val delivered = try {
                    deliver(config, row, payload)
                } catch (_: IOException) {
                    retry(row)
                    false
                }
                if (!delivered) break
            }
            return if (queue.nextDue() == null) Result.success() else Result.retry()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IOException) {
            store.status("AirVote is unreachable. Pending messages will retry.")
            return Result.retry()
        } catch (_: Exception) {
            store.status("The gateway could not synchronize. Check its configuration and storage.")
            return Result.retry()
        }
    }

    private fun simReady() = SimGate.hasPermissions(applicationContext) &&
        store.binding()?.let { SimGate.active(applicationContext, it) } == true

    private suspend fun deliver(config: GatewayConfig, row: QueuedSms, payload: JSONObject): Boolean {
        val result = GatewayApi.send(config.url, "messages", payload, config)
        if (result.status in 200..299 && result.json.optBoolean("accepted") &&
            result.json.optString("message_id") == row.id
        ) {
            queue.update(row.id, "Delivered")
            return true
        }
        return when (result.status) {
            401, 403 -> {
                queue.update(row.id, "Pending", row.attempts)
                store.status("AirVote has paused this gateway. Check station configuration.")
                false
            }
            400, 409, 413, 422 -> {
                queue.update(row.id, "Failed", error = result.json.optString("error", "Invalid message"))
                true
            }
            else -> {
                retry(row)
                false
            }
        }
    }

    private suspend fun retry(row: QueuedSms) {
        val attempt = row.attempts + 1
        val delay = (5_000L shl attempt.coerceAtMost(8)).coerceAtMost(900_000)
        queue.update(
            row.id, "Retrying", attempt,
            System.currentTimeMillis() + delay + Random.nextLong(delay / 4),
        )
    }
}
