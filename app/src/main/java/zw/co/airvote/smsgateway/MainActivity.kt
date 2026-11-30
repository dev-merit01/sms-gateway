package zw.co.airvote.smsgateway

import android.Manifest
import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import coil.compose.AsyncImage
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

class MainActivity : ComponentActivity() {
    private val store by lazy { GatewayStore(this) }
    private val queue by lazy { GatewayDatabase.get(this).queue() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MaterialTheme(
                colorScheme = lightColorScheme(
                    primary = Color(0xFF332C6D), secondary = Color(0xFF3C665D),
                    surface = Color(0xFFF8F7FC), background = Color(0xFFF5F3FA),
                ),
            ) {
                Surface(Modifier.fillMaxSize()) { GatewayScreen() }
            }
        }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun GatewayScreen() {
        var config by remember { mutableStateOf<GatewayConfig?>(null) }
        var initialLoaded by remember { mutableStateOf(false) }
        var binding by remember { mutableStateOf<Binding?>(null) }
        var page by remember { mutableStateOf("Dashboard") }
        var ready by remember { mutableStateOf(false) }
        var permissionsGranted by remember { mutableStateOf(false) }
        var connections by remember { mutableStateOf(emptyList<Binding>()) }
        var status by remember { mutableStateOf("") }
        var problem by remember { mutableStateOf("") }
        var lastSync by remember { mutableLongStateOf(0L) }
        var connected by remember { mutableStateOf(false) }
        var busy by remember { mutableStateOf(false) }
        var unpair by remember { mutableStateOf(false) }
        var rotate by remember { mutableStateOf(false) }
        var rotationCode by remember { mutableStateOf("") }
        var authorizedAction by remember { mutableStateOf<(() -> Unit)?>(null) }
        val recent by queue.recent().collectAsStateWithLifecycle(emptyList())
        val counts by queue.counts().collectAsStateWithLifecycle(emptyList())
        val totals = counts.associate { it.status to it.total }
        val delivered = totals["Delivered"] ?: 0
        val failed = totals["Failed"] ?: 0
        val pending = totals.values.sum() - delivered - failed

        suspend fun refresh() {
            val result = withContext(Dispatchers.IO) { runCatching { store.config() } }
            if (result.isFailure) problem = "Gateway credentials could not be unlocked. Contact AirVote administration."
            config = result.getOrNull()
            binding = store.binding()
            permissionsGranted = SimGate.hasPermissions(this)
            connections = SimGate.subscriptions(this).map(SimGate::binding).filter { it.slot >= 0 }
            ready = permissionsGranted && connections.any { it.id == binding?.id && it.slot == binding?.slot }
            status = store.status()
            lastSync = store.lastSync()
            connected = connected()
            initialLoaded = true
        }

        val requestPermissions = rememberLauncherForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions(),
        ) {
            lifecycleScope.launch { refresh() }
        }
        val confirm = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (it.resultCode == Activity.RESULT_OK) authorizedAction?.invoke()
            authorizedAction = null
        }

        @Suppress("DEPRECATION")
        fun authorize(action: () -> Unit) {
            val keyguard = getSystemService(KeyguardManager::class.java)
            val intent = keyguard?.createConfirmDeviceCredentialIntent(
                "AirVote configuration", "Confirm the station phone’s screen lock",
            )
            if (intent == null) {
                problem = "Set a device screen lock before changing the voting SIM or unpairing."
            } else {
                authorizedAction = action
                confirm.launch(intent)
            }
        }

        LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
            lifecycleScope.launch {
                refresh()
                if (config != null) GatewayWork.schedule(this@MainActivity)
            }
        }
        LaunchedEffect(Unit) {
            while (true) {
                refresh()
                delay(3_000)
            }
        }

        Scaffold(
            topBar = {
                TopAppBar(title = {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Image(painterResource(R.drawable.ic_gateway), null, Modifier.size(30.dp))
                        Text("AirVote SMS Gateway", style = MaterialTheme.typography.titleLarge)
                    }
                })
            },
            bottomBar = {
                if (config != null && binding != null) {
                    NavigationBar {
                        for (tab in listOf("Dashboard", "Activity", "Settings")) {
                            NavigationBarItem(
                                selected = page == tab, onClick = { page = tab },
                                icon = { Text(when (tab) { "Dashboard" -> "◉"; "Activity" -> "≡"; else -> "⚙" }) },
                                label = { Text(tab) },
                            )
                        }
                    }
                }
            },
        ) { insets ->
            Column(
                Modifier.padding(insets).fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                if (problem.isNotEmpty()) Text(problem, color = MaterialTheme.colorScheme.error)
                if (!initialLoaded) {
                    CircularProgressIndicator()
                } else {
                    val paired = config
                    when {
                        paired == null && pending + failed > 0 -> {
                            Text("Queued SMS require the original gateway credentials. Contact AirVote administration.")
                        }
                        paired == null -> PairingForm(busy) { rawUrl, rawCode ->
                            val origin = GatewayApi.origin(rawUrl)
                            val code = rawCode.trim().lowercase()
                            if (origin == null || !Regex("[a-f0-9]{32}").matches(code)) {
                                problem = "Enter the HTTPS AirVote server address and the 32-character pairing code."
                            } else {
                                busy = true
                                problem = ""
                                lifecycleScope.launch {
                                    try {
                                        val response = GatewayApi.send(origin, "pair", JSONObject().put("code", code))
                                        if (response.status != 201) {
                                            problem = "Pairing was declined. Check the server and ask for a current pairing code."
                                        } else {
                                            withContext(Dispatchers.IO) {
                                                val id = response.json.getString("gateway_id")
                                                val token = response.json.getString("credential")
                                                store.save(GatewayConfig(origin, id, token, "", "", "", false).applyServer(response.json))
                                            }
                                            refresh()
                                            GatewayWork.schedule(this@MainActivity)
                                        }
                                    } catch (_: Exception) {
                                        problem = "Could not complete pairing. Check the connection and try again."
                                    } finally {
                                        busy = false
                                    }
                                }
                            }
                        }
                        binding == null || page == "Settings" -> {
                            Text(paired.station, style = MaterialTheme.typography.headlineSmall)
                            Text("Voting SIM", style = MaterialTheme.typography.titleLarge)
                            Text("Select only the SIM assigned to this station’s official voting number.")
                            if (!permissionsGranted) {
                                Button(onClick = {
                                    requestPermissions.launch(arrayOf(
                                        Manifest.permission.RECEIVE_SMS, Manifest.permission.READ_PHONE_STATE,
                                    ))
                                }) { Text("Grant SMS and SIM permissions") }
                            }
                            for (candidate in connections) {
                                OutlinedButton(
                                    enabled = permissionsGranted,
                                    onClick = {
                                        authorize {
                                            store.bind(candidate)
                                            store.status("")
                                            page = "Dashboard"
                                            lifecycleScope.launch { refresh() }
                                            GatewayWork.schedule(this@MainActivity)
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(simLabel(candidate) + if (candidate.id == binding?.id) "  •  Selected" else "")
                                }
                            }
                            if (permissionsGranted && connections.isEmpty()) Text("No active voting SIM detected.")
                            HorizontalDivider()
                            Text("Diagnostics", style = MaterialTheme.typography.titleLarge)
                            Text("App version ${BuildConfig.VERSION_NAME}")
                            Text("SMS permissions · " + if (permissionsGranted) "Granted" else "Required")
                            Text("Internet · " + if (connected) "Connected" else "Offline")
                            Text("Last successful server contact · " + formatTime(lastSync))
                            if (status.isNotBlank()) Text(status)
                            OutlinedButton(onClick = {
                                store.status("Connection test requested.")
                                GatewayWork.kick(this@MainActivity)
                            }) { Text("Test connection") }
                            Text("Keep the phone powered and open the app again after a force stop. If deliveries stall with the screen off, check Android’s battery settings.")
                            Text("Only newly received SMS with the station’s vote prefix and a confirmed voting SIM can enter the queue.")
                            OutlinedButton(onClick = {
                                authorize { rotationCode = ""; rotate = true }
                            }) { Text("Replace gateway credentials") }
                            OutlinedButton(enabled = !busy && pending + failed == 0, onClick = { unpair = true }) {
                                Text("Unpair this device")
                            }
                            if (pending + failed > 0) Text("Unpairing is available once all queued SMS are delivered.")
                        }
                        page == "Activity" -> {
                            Text("Message activity", style = MaterialTheme.typography.headlineSmall)
                            if (failed > 0) {
                                OutlinedButton(onClick = {
                                    lifecycleScope.launch {
                                        queue.retryFailed()
                                        GatewayWork.kick(this@MainActivity)
                                    }
                                }) { Text("Retry failed messages") }
                            }
                            if (recent.isEmpty()) Text("Eligible SMS will appear here after receipt.")
                            for (row in recent) {
                                ElevatedCard(Modifier.fillMaxWidth()) {
                                    Column(Modifier.padding(14.dp)) {
                                        Text(row.status, style = MaterialTheme.typography.titleMedium)
                                        Text(formatTime(row.receivedAt))
                                        if (row.error.isNotBlank()) Text(row.error.replace('_', ' '))
                                    }
                                }
                            }
                        }
                        else -> {
                            val logo = paired.url.toHttpUrlOrNull()?.resolve(paired.logo)
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                if (paired.logo.isNotBlank() && logo?.isHttps == true && logo.host == paired.url.toHttpUrlOrNull()?.host) {
                                    AsyncImage(logo.toString(), null, Modifier.size(44.dp))
                                }
                                Text(paired.station, style = MaterialTheme.typography.headlineSmall)
                            }
                            val forwarding = when {
                                !paired.enabled -> "SMS voting is paused for this station"
                                !permissionsGranted -> "SMS permissions required"
                                !ready -> "Voting SIM unavailable"
                                !connected -> "Offline · eligible SMS are queued"
                                else -> "Voting SMS capture enabled"
                            }
                            ElevatedCard(Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                    Text(forwarding, style = MaterialTheme.typography.titleMedium)
                                    binding?.let { Text(simLabel(it)) }
                                    Text("Vote prefix · ${paired.prefix}")
                                    Text("Last server contact · ${formatTime(lastSync)}")
                                    if (status.isNotBlank()) Text(status)
                                }
                            }
                            Text("SMS activity", style = MaterialTheme.typography.titleLarge)
                            Metric("Eligible SMS received", totals.values.sum())
                            Metric("Delivered to AirVote", delivered)
                            Metric("Pending synchronization", pending)
                            Metric("Failed deliveries", failed)
                            Text("Delivery confirms that AirVote received the SMS. Song verification and counting happen in AirVote.")
                        }
                    }
                }
            }
        }
        if (rotate) {
            AlertDialog(
                onDismissRequest = { if (!busy) rotate = false },
                title = { Text("Replace gateway credentials") },
                text = {
                    OutlinedTextField(
                        rotationCode, { rotationCode = it }, label = { Text("Rotation code") },
                        singleLine = true, enabled = !busy,
                    )
                },
                confirmButton = {
                    TextButton(
                        enabled = !busy && Regex("[a-fA-F0-9]{32}").matches(rotationCode.trim()),
                        onClick = {
                            val previous = config ?: return@TextButton
                            busy = true
                            lifecycleScope.launch {
                                try {
                                    val data = JSONObject().put("gateway_id", previous.id)
                                        .put("code", rotationCode.trim().lowercase())
                                    val result = GatewayApi.send(previous.url, "pair", data)
                                    check(result.status == 201 && result.json.getString("gateway_id") == previous.id)
                                    withContext(Dispatchers.IO) {
                                        store.save(previous.copy(token = result.json.getString("credential")).applyServer(result.json))
                                    }
                                    store.status("")
                                    refresh()
                                    GatewayWork.schedule(this@MainActivity)
                                } catch (_: Exception) {
                                    problem = "Could not replace credentials. Ask your administrator for a current rotation code."
                                } finally {
                                    rotate = false
                                    rotationCode = ""
                                    busy = false
                                }
                            }
                        },
                    ) { Text("Replace") }
                },
                dismissButton = { TextButton(enabled = !busy, onClick = { rotate = false }) { Text("Cancel") } },
            )
        }
        if (unpair) {
            AlertDialog(
                onDismissRequest = { unpair = false },
                title = { Text("Unpair this device?") },
                text = { Text("Automatic forwarding will stop. A new administrator pairing code is required to reconnect.") },
                confirmButton = {
                    TextButton(onClick = {
                        unpair = false
                        authorize {
                            lifecycleScope.launch {
                                busy = true
                                try {
                                    val cleared = withContext(Dispatchers.IO) {
                                        GatewayStore.captureLock.withLock {
                                            if (queue.undelivered() != 0) return@withLock false
                                            val current = store.config() ?: return@withLock true
                                            val reply = GatewayApi.send(current.url, "unpair", JSONObject(), current)
                                            check(reply.status == 200 || reply.status == 401)
                                            store.clear()
                                            queue.clearDelivered()
                                            true
                                        }
                                    }
                                    if (cleared) {
                                        page = "Dashboard"
                                        problem = ""
                                        refresh()
                                    } else {
                                        problem = "A message entered the queue. Deliver it before unpairing."
                                    }
                                } catch (_: Exception) {
                                    problem = "Could not confirm unpairing with AirVote. Check your connection and try again."
                                } finally {
                                    busy = false
                                }
                            }
                        }
                    }) { Text("Unpair") }
                },
                dismissButton = { TextButton(onClick = { unpair = false }) { Text("Cancel") } },
            )
        }
    }

    @Composable
    private fun Metric(label: String, value: Int) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label)
            Text(value.toString(), style = MaterialTheme.typography.titleMedium)
        }
    }

    @Composable
    private fun PairingForm(busy: Boolean, submit: (String, String) -> Unit) {
        var server by remember { mutableStateOf("") }
        var code by remember { mutableStateOf("") }
        Text("Pair a station phone", style = MaterialTheme.typography.headlineSmall)
        Text("Use the AirVote server address and pairing code provided by your administrator.")
        OutlinedTextField(
            server, { server = it }, label = { Text("AirVote server HTTPS address") }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            code, { code = it }, label = { Text("Pairing code") }, singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Button(onClick = { submit(server, code) }, enabled = !busy) { Text(if (busy) "Pairing…" else "Pair gateway") }
    }

    private fun connected(): Boolean {
        val manager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        return manager.getNetworkCapabilities(manager.activeNetwork)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
    }

    private fun simLabel(value: Binding) =
        "SIM ${value.slot + 1} · ${value.operator.ifBlank { "Unknown operator" }}"

    private fun formatTime(value: Long): String {
        if (value == 0L) return "Never"
        return DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm").withZone(ZoneId.systemDefault())
            .format(Instant.ofEpochMilli(value))
    }
}
