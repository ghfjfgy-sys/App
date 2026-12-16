package com.ghfjfgy.cloudvm

import android.annotation.SuppressLint
import android.content.Context
import android.os.Bundle
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Logout
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

enum class OsType(val displayName: String, val workflowFile: String, val versions: List<String>, val defaultMode: String) {
    LINUX("Linux (Ubuntu)", "vm-linux.yml", listOf("ubuntu-24.04", "ubuntu-22.04"), "novnc"),
    WINDOWS("Windows", "vm-windows.yml", listOf("windows-2022", "windows-2025"), "ssh"),
    MACOS("macOS", "vm-macos.yml", listOf("macos-15", "macos-14"), "novnc"),
    AOSP("AOSP (Android)", "vm-aosp.yml", listOf("android-34", "android-33", "android-30"), "novnc")
}

data class VmRun(val id: Long, val name: String, val status: String, val htmlUrl: String, val connectUrl: String? = null, val sshCommand: String? = null)
data class GitHubUser(val login: String)

class TokenStore(context: Context) {
    private val masterKey = MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
    private val prefs = EncryptedSharedPreferences.create(context, "cloudvm_prefs", masterKey, EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV, EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM)
    fun save(token: String, repo: String) { prefs.edit().putString("pat", token.trim()).putString("repo", repo.trim().ifEmpty { "ghfjfgy-sys/App" }).apply() }
    fun getToken(): String? = prefs.getString("pat", null)
    fun getRepo(): String = prefs.getString("repo", "ghfjfgy-sys/App") ?: "ghfjfgy-sys/App"
    fun clear() { prefs.edit().clear().apply() }
}

class GitHubApi(private val token: String, private val repo: String) {
    private val client = OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private fun req(url: String) = Request.Builder().url(url).header("Authorization", "Bearer $token").header("Accept", "application/vnd.github+json")

    suspend fun verifyUser(): Result<GitHubUser> = withContext(Dispatchers.IO) {
        runCatching {
            client.newCall(req("https://api.github.com/user").get().build()).execute().use { r ->
                val b = r.body?.string().orEmpty()
                if (!r.isSuccessful) error("API ${r.code}: $b")
                GitHubUser(JSONObject(b).getString("login"))
            }
        }
    }

    suspend fun dispatchVm(os: OsType, ver: String, mins: Int, mode: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val payload = JSONObject().put("ref", "main").put("inputs", JSONObject().put("runner_os", ver).put("duration_minutes", mins.toString()).put("access_mode", mode))
            client.newCall(req("https://api.github.com/repos/$repo/actions/workflows/${os.workflowFile}/dispatches").post(payload.toString().toRequestBody(jsonType)).build()).execute().use { r ->
                if (!r.isSuccessful) error("Error ${r.code}: ${r.body?.string()}")
            }
        }
    }

    suspend fun listRuns(): Result<List<VmRun>> = withContext(Dispatchers.IO) {
        runCatching {
            client.newCall(req("https://api.github.com/repos/$repo/actions/runs?per_page=12").get().build()).execute().use { r ->
                val b = r.body?.string().orEmpty()
                if (!r.isSuccessful) error("Error ${r.code}")
                val arr = JSONObject(b).optJSONArray("workflow_runs") ?: return@runCatching emptyList()
                val out = mutableListOf<VmRun>()
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    if (!o.optString("path").contains("vm-")) continue
                    val id = o.getLong("id")
                    val st = o.optString("status")
                    val links = if (st == "in_progress") fetchLinks(id) else Pair(null, null)
                    out.add(VmRun(id, o.optString("name"), st, o.optString("html_url"), links.first, links.second))
                }
                out
            }
        }
    }

    private fun fetchLinks(runId: Long): Pair<String?, String?> {
        return try {
            var jobId: Long? = null
            client.newCall(req("https://api.github.com/repos/$repo/actions/runs/$runId/jobs").get().build()).execute().use { r ->
                val jobs = JSONObject(r.body?.string().orEmpty()).optJSONArray("jobs")
                if (jobs != null && jobs.length() > 0) jobId = jobs.getJSONObject(0).getLong("id")
            }
            val jid = jobId ?: return Pair(null, null)
            client.newCall(req("https://api.github.com/repos/$repo/actions/jobs/$jid/logs").get().build()).execute().use { r ->
                val txt = r.body?.string().orEmpty()
                val web = Regex("https://[a-zA-Z0-9-]+\\.trycloudflare\\.com(?:/vnc\\.html\\?autoconnect=true)?").find(txt)?.value
                    ?: Regex("https://tmate\\.io/t/[a-zA-Z0-9]+").find(txt)?.value
                val ssh = Regex("ssh [a-zA-Z0-9]+@[a-zA-Z0-9.-]+\\.tmate\\.io").find(txt)?.value
                Pair(web, ssh)
            }
        } catch (_: Exception) { Pair(null, null) }
    }

    suspend fun cancelRun(id: Long): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            client.newCall(req("https://api.github.com/repos/$repo/actions/runs/$id/cancel").post("".toRequestBody(null)).build()).execute().use { r ->
                if (!r.isSuccessful && r.code != 202) error("Cancel failed ${r.code}")
            }
        }
    }
}

class MainActivity : ComponentActivity() {
    @SuppressLint("SetJavaScriptEnabled")
    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val store = TokenStore(applicationContext)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Color(0xFF38BDF8), background = Color(0xFF0B1120), surface = Color(0xFF131C31))) {
                val scope = rememberCoroutineScope()
                var api by remember { mutableStateOf<GitHubApi?>(null) }
                var user by remember { mutableStateOf<GitHubUser?>(null) }
                var repo by remember { mutableStateOf(store.getRepo()) }
                var runs by remember { mutableStateOf<List<VmRun>>(emptyList()) }
                var msg by remember { mutableStateOf<String?>(null) }
                var busy by remember { mutableStateOf(false) }
                var viewerUrl by remember { mutableStateOf<String?>(null) }

                LaunchedEffect(Unit) {
                    store.getToken()?.let { t ->
                        val c = GitHubApi(t, repo)
                        c.verifyUser().onSuccess { u -> api = c; user = u; c.listRuns().onSuccess { runs = it } }
                    }
                }

                LaunchedEffect(api, viewerUrl) {
                    val c = api ?: return@LaunchedEffect
                    while (viewerUrl == null) { delay(15000); c.listRuns().onSuccess { runs = it } }
                }

                when {
                    viewerUrl != null -> {
                        Scaffold(topBar = {
                            TopAppBar(title = { Text("شاشة السيرفر") }, navigationIcon = {
                                IconButton(onClick = { viewerUrl = null }) { Icon(Icons.Default.ArrowBack, null) }
                            })
                        }) { p ->
                            AndroidView(modifier = Modifier.fillMaxSize().padding(p), factory = { ctx ->
                                WebView(ctx).apply {
                                    settings.javaScriptEnabled = true; settings.domStorageEnabled = true; settings.useWideViewPort = true; settings.loadWithOverviewMode = true
                                    webViewClient = WebViewClient(); webChromeClient = WebChromeClient(); loadUrl(viewerUrl!!)
                                }
                            })
                        }
                    }
                    user != null && api != null -> {
                        var selOs by remember { mutableStateOf(OsType.LINUX) }
                        var selVer by remember(selOs) { mutableStateOf(selOs.versions.first()) }
                        var selDur by remember { mutableStateOf(120) }
                        var selMode by remember(selOs) { mutableStateOf(selOs.defaultMode) }
                        Scaffold(topBar = {
                            TopAppBar(title = { Text("CloudVM (@${user!!.login})") }, actions = {
                                IconButton(onClick = { scope.launch { api!!.listRuns().onSuccess { runs = it } } }) { Icon(Icons.Default.Refresh, null) }
                                IconButton(onClick = { store.clear(); api = null; user = null }) { Icon(Icons.Default.Logout, null) }
                            })
                        }) { p ->
                            LazyColumn(modifier = Modifier.fillMaxSize().padding(p).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                item {
                                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        items(OsType.entries) { os ->
                                            FilterChip(selected = os == selOs, onClick = { selOs = os }, label = { Text(os.displayName) })
                                        }
                                    }
                                }
                                item {
                                    Card {
                                        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                                items(selOs.versions) { v -> FilterChip(selected = v == selVer, onClick = { selVer = v }, label = { Text(v) }) }
                                            }
                                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                                listOf(60 to "1h", 120 to "2h", 350 to "6h").forEach { (m, l) -> FilterChip(selected = selDur == m, onClick = { selDur = m }, label = { Text(l) }) }
                                            }
                                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                                FilterChip(selected = selMode == "novnc", onClick = { selMode = "novnc" }, label = { Text("Web VNC") })
                                                FilterChip(selected = selMode == "ssh", onClick = { selMode = "ssh" }, label = { Text("SSH") })
                                            }
                                            Button(enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = {
                                                scope.launch {
                                                    busy = true; msg = "جاري تشغيل ${selOs.displayName}..."
                                                    api!!.dispatchVm(selOs, selVer, selDur, selMode).onSuccess { msg = "تم التشغيل! انتظر 30-60 ثانية."; delay(3000); api!!.listRuns().onSuccess { runs = it } }.onFailure { msg = it.message }
                                                    busy = false
                                                }
                                            }) { Text("تشغيل VM بكبسة زر") }
                                        }
                                    }
                                }
                                if (msg != null) item { Text(msg!!, color = MaterialTheme.colorScheme.primary) }
                                items(runs, key = { it.id }) { run ->
                                    Card {
                                        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                            Text("${run.name} (${run.status})", fontWeight = FontWeight.Bold)
                                            if (run.sshCommand != null) Text("SSH: ${run.sshCommand}", style = MaterialTheme.typography.bodySmall)
                                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                Button(modifier = Modifier.weight(1f), onClick = { viewerUrl = run.connectUrl ?: run.htmlUrl }) {
                                                    Text(if (run.connectUrl != null) "دخول للشاشة" else "السجل")
                                                }
                                                if (run.status != "completed") {
                                                    OutlinedButton(onClick = { scope.launch { api!!.cancelRun(run.id); delay(1500); api!!.listRuns().onSuccess { runs = it } } }) { Text("إيقاف") }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    else -> {
                        var pat by remember { mutableStateOf("") }
                        Column(modifier = Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center) {
                            Text("CloudVM Runner", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                            Spacer(Modifier.height(16.dp))
                            OutlinedTextField(value = repo, onValueChange = { repo = it }, label = { Text("Repository (owner/repo)") }, modifier = Modifier.fillMaxWidth())
                            Spacer(Modifier.height(12.dp))
                            OutlinedTextField(value = pat, onValueChange = { pat = it }, label = { Text("GitHub PAT (API Key)") }, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
                            if (msg != null) Text(msg!!, color = MaterialTheme.colorScheme.error)
                            Spacer(Modifier.height(16.dp))
                            Button(enabled = pat.isNotBlank() && !busy, modifier = Modifier.fillMaxWidth(), onClick = {
                                scope.launch {
                                    busy = true; val c = GitHubApi(pat, repo)
                                    c.verifyUser().onSuccess { u -> store.save(pat, repo); api = c; user = u; c.listRuns().onSuccess { runs = it } }.onFailure { msg = it.message }
                                    busy = false
                                }
                            }) { Text("اتصال") }
                        }
                    }
                }
            }
        }
    }
}
