package com.ghfjfgy.cloudvm

import android.annotation.SuppressLint
import android.content.Context
import android.os.Bundle
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Logout
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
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
import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream
import java.util.concurrent.TimeUnit
import java.util.UUID

enum class OsType(val displayName: String, val workflowFile: String, val versions: List<String>, val defaultMode: String) {
    LINUX("Linux (Ubuntu)", "vm-linux.yml", listOf("ubuntu-24.04", "ubuntu-22.04"), "novnc"),
    WINDOWS("Windows", "vm-windows.yml", listOf("windows-2022", "windows-2025"), "novnc"),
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
    fun saveSessionPassword(password: String) { prefs.edit().putString("session_password", password).apply() }
    fun getSessionPassword(): String? = prefs.getString("session_password", null)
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

    suspend fun dispatchVm(os: OsType, ver: String, mins: Int, mode: String, desktopPassword: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val payload = JSONObject().put("ref", "main").put("inputs", JSONObject().put("runner_os", ver).put("duration_minutes", mins.toString()).put("access_mode", mode).put("desktop_password", desktopPassword))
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
                if (!r.isSuccessful) return Pair(null, null)
                // GitHub returns job logs as a ZIP archive, not plain text.
                val archive = r.body?.bytes() ?: ByteArray(0)
                val logText = StringBuilder()
                ZipInputStream(ByteArrayInputStream(archive)).use { zip ->
                    var entry = zip.nextEntry
                    while (entry != null) {
                        if (!entry.isDirectory) {
                            logText.append(String(zip.readBytes(), Charsets.UTF_8)).append('\n')
                        }
                        zip.closeEntry()
                        entry = zip.nextEntry
                    }
                }
                val txt = logText.toString()
                val tunnel = Regex("https://[a-zA-Z0-9-]+\\.trycloudflare\\.com").find(txt)?.value
                val web = tunnel?.let { "$it/vnc.html?autoconnect=true&resize=scale" }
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
            MaterialTheme(colorScheme = lightColorScheme(
                primary = Color(0xFF1769E0), onPrimary = Color.White,
                secondary = Color(0xFF5479B8), background = Color(0xFFF3F5F9),
                surface = Color.White, surfaceVariant = Color(0xFFE9EEF6),
                onSurface = Color(0xFF172033), onSurfaceVariant = Color(0xFF64718A),
                error = Color(0xFFBA1A1A)
            )) {
                val scope = rememberCoroutineScope()
                var api by remember { mutableStateOf<GitHubApi?>(null) }
                var user by remember { mutableStateOf<GitHubUser?>(null) }
                var repo by remember { mutableStateOf(store.getRepo()) }
                var runs by remember { mutableStateOf<List<VmRun>>(emptyList()) }
                var message by remember { mutableStateOf<String?>(null) }
                var busy by remember { mutableStateOf(false) }
                var viewerUrl by remember { mutableStateOf<String?>(null) }
                var desktopPassword by remember { mutableStateOf(store.getSessionPassword() ?: UUID.randomUUID().toString().replace("-", "").take(8)) }
                var selectedTab by remember { mutableIntStateOf(0) }

                LaunchedEffect(Unit) {
                    store.getToken()?.let { token ->
                        val client = GitHubApi(token, repo)
                        client.verifyUser().onSuccess { account ->
                            api = client
                            user = account
                            client.listRuns().onSuccess { runs = it }
                        }.onFailure { message = "تعذّر استعادة الاتصال: " + (it.message ?: "تحقق من بيانات GitHub") }
                    }
                }
                LaunchedEffect(api, viewerUrl) {
                    val client = api ?: return@LaunchedEffect
                    while (viewerUrl == null) {
                        delay(15000)
                        client.listRuns().onSuccess { runs = it }
                    }
                }

                when {
                    viewerUrl != null -> Scaffold(
                        containerColor = Color(0xFFF3F5F9),
                        topBar = {
                            TopAppBar(
                                title = { Text("سطح المكتب البعيد", fontWeight = FontWeight.SemiBold) },
                                navigationIcon = { IconButton(onClick = { viewerUrl = null }) { Icon(Icons.Default.ArrowBack, contentDescription = "رجوع") } },
                                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color(0xFFF3F5F9))
                            )
                        }
                    ) { padding ->
                        AndroidView(
                            modifier = Modifier.fillMaxSize().padding(padding),
                            factory = { context ->
                                WebView(context).apply {
                                    settings.javaScriptEnabled = true
                                    settings.domStorageEnabled = true
                                    settings.useWideViewPort = true
                                    settings.loadWithOverviewMode = true
                                    webViewClient = WebViewClient()
                                    webChromeClient = WebChromeClient()
                                    loadUrl(viewerUrl!!)
                                }
                            }
                        )
                    }
                    user != null && api != null -> {
                        var selectedOs by remember { mutableStateOf(OsType.LINUX) }
                        var selectedVersion by remember(selectedOs) { mutableStateOf(selectedOs.versions.first()) }
                        var duration by remember { mutableIntStateOf(120) }
                        var mode by remember(selectedOs) { mutableStateOf(selectedOs.defaultMode) }
                        Scaffold(
                            containerColor = Color(0xFFF3F5F9),
                            bottomBar = {
                                NavigationBar(containerColor = Color.White) {
                                    NavigationBarItem(selected = selectedTab == 0, onClick = { selectedTab = 0 }, icon = { Text("⌂", style = MaterialTheme.typography.titleLarge) }, label = { Text("الرئيسية") })
                                    NavigationBarItem(selected = selectedTab == 1, onClick = { selectedTab = 1 }, icon = { Text("▣", style = MaterialTheme.typography.titleLarge) }, label = { Text("الجلسات") })
                                    NavigationBarItem(selected = selectedTab == 2, onClick = { selectedTab = 2 }, icon = { Text("⚙", style = MaterialTheme.typography.titleLarge) }, label = { Text("الإعدادات") })
                                }
                            }
                        ) { padding ->
                            when (selectedTab) {
                                0 -> DashboardScreen(
                                    Modifier.padding(padding), user!!.login, runs,
                                    selectedOs, { selectedOs = it }, selectedVersion, { selectedVersion = it },
                                    duration, { duration = it }, mode, { mode = it }, desktopPassword, busy, message,
                                    onStart = {
                                        scope.launch {
                                            busy = true
                                            message = "جارٍ تجهيز " + selectedOs.displayName + "..."
                                            val sessionPassword = UUID.randomUUID().toString().replace("-", "").take(8)
                                            desktopPassword = sessionPassword
                                            store.saveSessionPassword(sessionPassword)
                                            api!!.dispatchVm(selectedOs, selectedVersion, duration, mode, sessionPassword)
                                                .onSuccess {
                                                    message = "تم إرسال طلب التشغيل إلى GitHub Actions."
                                                    delay(2500)
                                                    api!!.listRuns().onSuccess { runs = it }
                                                }
                                                .onFailure { message = "فشل التشغيل: " + (it.message ?: "خطأ غير معروف") }
                                            busy = false
                                        }
                                    },
                                    onRefresh = { scope.launch { busy = true; api!!.listRuns().onSuccess { runs = it }.onFailure { message = it.message }; busy = false } },
                                    onOpen = { viewerUrl = it },
                                    onCancel = { id ->
                                        scope.launch {
                                            api!!.cancelRun(id).onSuccess { message = "تم إرسال طلب إيقاف الجلسة." }.onFailure { message = it.message }
                                            delay(1200)
                                            api!!.listRuns().onSuccess { runs = it }
                                        }
                                    }
                                )
                                1 -> SessionsScreen(
                                    Modifier.padding(padding), runs,
                                    { scope.launch { api!!.listRuns().onSuccess { runs = it } } },
                                    { viewerUrl = it },
                                    { id -> scope.launch { api!!.cancelRun(id); delay(1000); api!!.listRuns().onSuccess { runs = it } } }
                                )
                                else -> SettingsScreen(
                                    Modifier.padding(padding), user!!.login, repo, { repo = it },
                                    {
                                        store.save(store.getToken().orEmpty(), repo)
                                        api = GitHubApi(store.getToken().orEmpty(), repo)
                                        message = "تم تحديث المستودع. أعد تحميل الجلسات للتحقق."
                                    },
                                    {
                                        store.clear(); api = null; user = null; runs = emptyList(); selectedTab = 0
                                    }
                                )
                            }
                        }
                    }
                    else -> {
                        var token by remember { mutableStateOf("") }
                        LoginScreen(repo, { repo = it }, token, { token = it }, busy, message) {
                            scope.launch {
                                busy = true
                                message = null
                                val client = GitHubApi(token.trim(), repo.trim())
                                client.verifyUser().onSuccess { account ->
                                    store.save(token, repo)
                                    api = GitHubApi(token.trim(), repo.trim())
                                    user = account
                                    token = ""
                                    api!!.listRuns().onSuccess { runs = it }
                                }.onFailure { message = "تعذّر الاتصال: " + (it.message ?: "تحقق من صلاحيات الرمز والمستودع") }
                                busy = false
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LoginScreen(repo: String, onRepoChange: (String) -> Unit, token: String, onTokenChange: (String) -> Unit, busy: Boolean, message: String?, onConnect: () -> Unit) {
    Box(Modifier.fillMaxSize().background(Color(0xFFF3F5F9)).padding(24.dp), contentAlignment = Alignment.Center) {
        Column(Modifier.fillMaxWidth().widthIn(max = 440.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Surface(shape = RoundedCornerShape(28.dp), color = Color(0xFF1769E0), modifier = Modifier.size(76.dp)) {
                Box(contentAlignment = Alignment.Center) { Text("☁", color = Color.White, style = MaterialTheme.typography.displaySmall) }
            }
            Text("CloudVM", style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold, color = Color(0xFF172033))
            Text("بيئة العمل السحابية، بين يديك.", style = MaterialTheme.typography.titleMedium, color = Color(0xFF64718A))
            Spacer(Modifier.height(8.dp))
            Card(shape = RoundedCornerShape(28.dp), colors = CardDefaults.cardColors(containerColor = Color.White)) {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Text("ربط حساب GitHub", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    OutlinedTextField(repo, onRepoChange, Modifier.fillMaxWidth(), singleLine = true, label = { Text("المستودع owner/repo") }, placeholder = { Text("ghfjfgy-sys/App") }, shape = RoundedCornerShape(18.dp))
                    OutlinedTextField(token, onTokenChange, Modifier.fillMaxWidth(), singleLine = true, label = { Text("GitHub Personal Access Token") }, visualTransformation = PasswordVisualTransformation(), shape = RoundedCornerShape(18.dp))
                    Text("يُحفظ الرمز محلياً في مساحة تخزين مشفّرة على جهازك.", style = MaterialTheme.typography.bodySmall, color = Color(0xFF64718A))
                    if (message != null) Text(message, color = MaterialTheme.colorScheme.error)
                    Button(onConnect, enabled = token.isNotBlank() && repo.contains("/") && !busy, modifier = Modifier.fillMaxWidth().height(54.dp), shape = RoundedCornerShape(18.dp)) {
                        if (busy) CircularProgressIndicator(Modifier.size(20.dp), color = Color.White, strokeWidth = 2.dp) else Text("اتصال آمن", fontWeight = FontWeight.SemiBold)
                    }
                }
            }
            Text("يتطلب الرمز صلاحيات Actions المناسبة للمستودع.", style = MaterialTheme.typography.bodySmall, color = Color(0xFF7C879B))
        }
    }
}

@Composable
private fun DashboardScreen(
    modifier: Modifier, login: String, runs: List<VmRun>,
    selectedOs: OsType, onSelectOs: (OsType) -> Unit,
    selectedVersion: String, onSelectVersion: (String) -> Unit,
    duration: Int, onDuration: (Int) -> Unit,
    mode: String, onMode: (String) -> Unit,
    desktopPassword: String, busy: Boolean, message: String?,
    onStart: () -> Unit, onRefresh: () -> Unit,
    onOpen: (String) -> Unit, onCancel: (Long) -> Unit
) {
    val osRows = OsType.entries.toList().chunked(2)
    LazyColumn(modifier.fillMaxSize(), contentPadding = PaddingValues(start = 18.dp, end = 18.dp, top = 14.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                Column {
                    Text("CloudVM", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = Color(0xFF172033))
                    Text("مساحة العمل السحابية", style = MaterialTheme.typography.bodySmall, color = Color(0xFF64718A))
                }
                Surface(shape = CircleShape, color = Color(0xFFE2ECFF)) {
                    Text(login.take(1).uppercase(), Modifier.padding(horizontal = 15.dp, vertical = 10.dp), color = Color(0xFF1769E0), fontWeight = FontWeight.Bold)
                }
            }
        }
        item {
            Card(shape = RoundedCornerShape(30.dp), colors = CardDefaults.cardColors(containerColor = Color(0xFF1769E0))) {
                Column(Modifier.fillMaxWidth().padding(22.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("مرحباً، " + login, color = Color(0xFFDCE8FF), style = MaterialTheme.typography.titleMedium)
                    Text("أطلق بيئة عملك\nمن أي مكان.", color = Color.White, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                    Surface(color = Color.White.copy(alpha = 0.20f), shape = CircleShape) {
                        Text("● متصل بـ GitHub", color = Color.White, modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp), style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }
        item {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                Text("بيئات التشغيل", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Text("اختر النظام", style = MaterialTheme.typography.bodySmall, color = Color(0xFF64718A))
            }
        }
        items(osRows.size) { index ->
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
                osRows[index].forEach { os ->
                    val active = os == selectedOs
                    Card(onClick = { onSelectOs(os) }, modifier = Modifier.weight(1f).height(112.dp), shape = RoundedCornerShape(24.dp),
                        border = if (active) BorderStroke(1.5.dp, Color(0xFF1769E0)) else null,
                        colors = CardDefaults.cardColors(containerColor = if (active) Color(0xFFE7EFFF) else Color.White)) {
                        Column(Modifier.fillMaxSize().padding(14.dp), verticalArrangement = Arrangement.SpaceBetween) {
                            Text(osEmoji(os), style = MaterialTheme.typography.headlineMedium)
                            Column {
                                Text(os.displayName, fontWeight = FontWeight.SemiBold, color = Color(0xFF172033))
                                Text(if (active) "محدد الآن" else "اختيار النظام", style = MaterialTheme.typography.labelSmall, color = if (active) Color(0xFF1769E0) else Color(0xFF7C879B))
                            }
                        }
                    }
                }
                if (osRows[index].size == 1) Spacer(Modifier.weight(1f))
            }
        }
        item {
            Card(shape = RoundedCornerShape(28.dp), colors = CardDefaults.cardColors(containerColor = Color.White)) {
                Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Text("إعداد الجلسة", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    Text("إصدار النظام", style = MaterialTheme.typography.labelLarge, color = Color(0xFF64718A))
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(selectedOs.versions) { version ->
                            FilterChip(selectedVersion == version, { onSelectVersion(version) }, label = { Text(version) }, shape = RoundedCornerShape(14.dp))
                        }
                    }
                    HorizontalDivider(color = Color(0xFFE9EEF6))
                    Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                        Text("مدة التشغيل", fontWeight = FontWeight.SemiBold)
                        Text(if (duration >= 60) (duration / 60).toString() + " ساعة و " + (duration % 60) + " دقيقة" else duration.toString() + " دقيقة", color = Color(0xFF1769E0), fontWeight = FontWeight.Bold)
                    }
                    Slider(value = duration.toFloat(), onValueChange = { onDuration(it.toInt().coerceIn(30, 350)) }, valueRange = 30f..350f, steps = 9)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        listOf(60, 120, 240, 350).forEach { value ->
                            FilterChip(duration == value, { onDuration(value) }, label = { Text(if (value == 350) "5:50 س" else (value / 60).toString() + " س") }, modifier = Modifier.weight(1f))
                        }
                    }
                    Text("طريقة الاتصال", style = MaterialTheme.typography.labelLarge, color = Color(0xFF64718A))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                        FilterChip(mode == "novnc", { onMode("novnc") }, label = { Text("سطح مكتب Web") }, modifier = Modifier.weight(1f))
                        FilterChip(mode == "ssh", { onMode("ssh") }, label = { Text("SSH / Terminal") }, modifier = Modifier.weight(1f))
                    }
                    Text("كلمة مرور سطح المكتب (VNC): $desktopPassword", color = Color(0xFF1769E0), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                    Text("احفظها؛ ستحتاجها عند فتح سطح المكتب. تُخزّن محلياً بصورة مشفّرة ولا تُطبع في سجل التشغيل.", color = Color(0xFF64718A), style = MaterialTheme.typography.bodySmall)
                    Button(onStart, enabled = !busy, modifier = Modifier.fillMaxWidth().height(56.dp), shape = RoundedCornerShape(18.dp)) {
                        if (busy) CircularProgressIndicator(Modifier.size(20.dp), color = Color.White, strokeWidth = 2.dp)
                        else Text("＋  تشغيل بيئة سحابية", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    }
                    if (message != null) Text(message, color = Color(0xFF1769E0), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        item {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                Text("الجلسات الأخيرة", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                TextButton(onClick = onRefresh) { Text("تحديث") }
            }
        }
        if (runs.isEmpty()) {
            item {
                Card(shape = RoundedCornerShape(24.dp), colors = CardDefaults.cardColors(containerColor = Color.White)) {
                    Column(Modifier.fillMaxWidth().padding(22.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("☁", style = MaterialTheme.typography.displaySmall, color = Color(0xFF9AA8BE))
                        Text("لا توجد جلسات بعد", fontWeight = FontWeight.SemiBold)
                        Text("شغّل أول بيئة لتظهر هنا.", color = Color(0xFF7C879B), style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        } else items(runs.take(4), key = { it.id }) { run -> RunCard(run, onOpen, onCancel) }
    }
}

@Composable
private fun SessionsScreen(modifier: Modifier, runs: List<VmRun>, onRefresh: () -> Unit, onOpen: (String) -> Unit, onCancel: (Long) -> Unit) {
    Column(modifier.fillMaxSize().padding(horizontal = 18.dp, vertical = 14.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Column {
                Text("الجلسات", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                Text("إدارة بيئاتك السحابية", color = Color(0xFF64718A))
            }
            TextButton(onClick = onRefresh) { Text("تحديث") }
        }
        Spacer(Modifier.height(14.dp))
        if (runs.isEmpty()) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text("لا توجد جلسات مسجلة حالياً", color = Color(0xFF64718A)) }
        else LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp), contentPadding = PaddingValues(bottom = 24.dp)) {
            items(runs, key = { it.id }) { run -> RunCard(run, onOpen, onCancel) }
        }
    }
}

@Composable
private fun RunCard(run: VmRun, onOpen: (String) -> Unit, onCancel: (Long) -> Unit) {
    Card(shape = RoundedCornerShape(24.dp), colors = CardDefaults.cardColors(containerColor = Color.White)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.weight(1f)) {
                    Text(run.name, fontWeight = FontWeight.Bold, color = Color(0xFF172033))
                    Text("#" + run.id.toString(), color = Color(0xFF7C879B), style = MaterialTheme.typography.labelSmall)
                }
                StatusPill(run.status)
            }
            if (run.sshCommand != null) Text(run.sshCommand, color = Color(0xFF53627A), style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { onOpen(run.connectUrl ?: run.htmlUrl) }, modifier = Modifier.weight(1f), shape = RoundedCornerShape(14.dp)) {
                    Text(if (run.connectUrl != null) "فتح الاتصال" else "عرض سجل التشغيل")
                }
                if (run.status != "completed") OutlinedButton(onClick = { onCancel(run.id) }, shape = RoundedCornerShape(14.dp)) { Text("إيقاف") }
            }
        }
    }
}

@Composable
private fun StatusPill(status: String) {
    val running = status == "in_progress"
    val queued = status == "queued" || status == "waiting"
    val background = if (running) Color(0xFFE3F5E9) else if (queued) Color(0xFFFFF3D9) else Color(0xFFE9EEF6)
    val foreground = if (running) Color(0xFF187A43) else if (queued) Color(0xFF9B6500) else Color(0xFF64718A)
    Surface(color = background, shape = CircleShape) {
        Text(
            if (running) "● يعمل" else if (queued) "◷ في الانتظار" else if (status == "completed") "✓ مكتمل" else status,
            Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
            color = foreground, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold
        )
    }
}

@Composable
private fun SettingsScreen(modifier: Modifier, login: String, repo: String, onRepoChange: (String) -> Unit, onSaveRepo: () -> Unit, onLogout: () -> Unit) {
    Column(modifier.fillMaxSize().padding(18.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text("الإعدادات", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
        Card(shape = RoundedCornerShape(24.dp), colors = CardDefaults.cardColors(containerColor = Color.White)) {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("الحساب المتصل", color = Color(0xFF64718A), style = MaterialTheme.typography.labelLarge)
                Text("@" + login, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Text("GitHub Actions", color = Color(0xFF64718A))
            }
        }
        Card(shape = RoundedCornerShape(24.dp), colors = CardDefaults.cardColors(containerColor = Color.White)) {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("المستودع", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                OutlinedTextField(repo, onRepoChange, Modifier.fillMaxWidth(), singleLine = true, label = { Text("owner/repo") })
                Button(onSaveRepo, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) { Text("حفظ المستودع") }
            }
        }
        OutlinedButton(onLogout, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) { Text("تسجيل الخروج") }
        Text("CloudVM · واجهة مستوحاة من Samsung One UI", color = Color(0xFF7C879B), style = MaterialTheme.typography.bodySmall)
    }
}

private fun osEmoji(os: OsType): String = when (os) {
    OsType.LINUX -> "🐧"
    OsType.WINDOWS -> "▦"
    OsType.MACOS -> "⌘"
    OsType.AOSP -> "🤖"
}
