package io.dsh.todaywmhook

import io.dsh.todaywmhook.BuildConfig

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import android.widget.Toast
import top.yukonga.miuix.kmp.theme.darkColorScheme
import top.yukonga.miuix.kmp.theme.lightColorScheme
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.io.File

class HookPulseActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        relaxAll(this)
        setContent {
            val prefs = getSharedPreferences("ui", Context.MODE_PRIVATE)
            var dark by remember { mutableStateOf(prefs.getBoolean("dark_mode", false)) }
            MiuixTheme(colors = if (dark) darkColorScheme() else lightColorScheme()) {
                HookPulseApp(
                    dark = dark,
                    onToggleDark = {
                        dark = !dark
                        prefs.edit().putBoolean("dark_mode", dark).apply()
                    },
                )
            }
        }
    }
}

private fun relaxAll(ctx: Context) {
    try {
        val dataDir = File(ctx.applicationInfo.dataDir)
        val dir = File(dataDir, "shared_prefs")
        dataDir.setExecutable(true, false)
        dataDir.setReadable(true, false)
        dir.setExecutable(true, false)
        dir.setReadable(true, false)
        for (t in HookRegistry.ALL) {
            ctx.getSharedPreferences(t.prefsName(), Context.MODE_PRIVATE)
        }
        ConfigProvider.relax(ctx)
    } catch (_: Throwable) {
    }
}

@Composable
private fun currentContext(): Context = LocalContext.current

/** 目标应用的配置：优先框架远程配置（目标进程可读），未连接服务时退回本地文件。 */
/**
 * 开关以模块本地的 SharedPreferences 为唯一事实来源（退出/重启都不会丢）；
 * LSPosed 服务在线时再镜像一份到远程 prefs，目标进程两条路都能读到。
 */
private fun prefsFor(ctx: Context, pkg: String): SharedPreferences {
    return ctx.getSharedPreferences("cfg_" + pkg.replace('.', '_'), Context.MODE_PRIVATE)
}

/** 写开关：先写本地，再尽力镜像到远程（失败不影响本地）。 */
private fun SharedPreferences.putBool(pkg: String, key: String, value: Boolean) {
    edit().putBoolean(key, value).apply()
    try {
        XposedBridge.remotePrefs(pkg)?.edit()?.putBoolean(key, value)?.apply()
    } catch (_: Throwable) {}
}

private fun openAppInfo(ctx: Context, pkg: String) {
    try {
        val i = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
        i.data = Uri.parse("package:" + pkg)
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(i)
    } catch (_: Throwable) {
    }
}

/** 通过 root 强停并重新拉起目标应用；失败时回调 false。 */
private fun restartAppWithRoot(ctx: Context, pkg: String, onDone: (Boolean) -> Unit) {
    Thread {
        var ok = false
        try {
            val p1 = Runtime.getRuntime().exec(arrayOf("su", "-c", "am force-stop " + pkg))
            ok = p1.waitFor() == 0
            if (ok) {
                val p2 = Runtime.getRuntime().exec(arrayOf("su", "-c", "monkey -p " + pkg + " 1"))
                ok = p2.waitFor() == 0
            }
        } catch (t: Throwable) {
            ok = false
        }
        val result = ok
        android.os.Handler(ctx.mainLooper).post { onDone(result) }
    }.start()
}

// ---------------------------------------------------------------- models

private data class AppState(
    val selectedPkg: String? = null,
    val search: String = "",
    val filter: String = "all",
    val tick: Int = 0,
)

@Composable
private fun HookPulseApp(dark: Boolean, onToggleDark: () -> Unit) {
    var state by remember { mutableStateOf(AppState()) }
    // LSPosed 服务连接是异步的，用这个状态驱动整个界面在连接/断开时刷新
    var svcTick by remember { mutableStateOf(0) }
    val targets = HookRegistry.ALL
    val selected = targets.firstOrNull { it.pkg == state.selectedPkg }

    DisposableEffect(Unit) {
        val listener = Runnable { svcTick++ }
        XposedBridge.addListener(listener)
        svcTick++
        onDispose { XposedBridge.removeListener(listener) }
    }

    BackHandler(enabled = selected != null) {
        state = state.copy(selectedPkg = null, tick = state.tick + 1)
    }

    if (selected == null) {
        HomeScreen(
            state = state,
            svcTick = svcTick,
            onOpen = { state = state.copy(selectedPkg = it) },
            onSearch = { state = state.copy(search = it) },
            onFilter = { state = state.copy(filter = it) },
            onTick = { state = state.copy(tick = state.tick + 1) },
            dark = dark,
            onToggleDark = onToggleDark,
        )
    } else {
        DetailScreen(
            target = selected,
            svcTick = svcTick,
            onBack = { state = state.copy(selectedPkg = null, tick = state.tick + 1) },
            onTick = { state = state.copy(tick = state.tick + 1) },
            dark = dark,
            onToggleDark = onToggleDark,
        )
    }
}

// ---------------------------------------------------------------- shared bits

@Composable
private fun AppIcon(target: HookTarget, size: Int = 44) {
    val ctx = currentContext()
    val bmp = remember(target.pkg) { loadAppIcon(ctx, target.pkg) }
    if (bmp != null) {
        Image(
            bitmap = bmp.asImageBitmap(),
            contentDescription = target.name,
            modifier = Modifier
                .size(size.dp)
                .clip(RoundedCornerShape((size * 0.24).dp)),
        )
    } else {
        Box(
            modifier = Modifier
                .size(size.dp)
                .clip(RoundedCornerShape((size * 0.28).dp))
                .background(Color(target.color)),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = target.name.take(1),
                fontSize = (size * 0.42).sp,
                color = Color.White,
                fontWeight = FontWeight.Bold,
            )
        }
    }
}

/**
 * 读取目标应用真实图标。
 *
 * Android 11+ 有包可见性限制，模块已在 Manifest 声明 QUERY_ALL_PACKAGES，
 * 并用 launcher intent 兜底，因此新增 HookTarget 无需再改任何配置即可自动取到图标。
 * 这里再做三级降级，应对个别 ROM 的限制：
 *   1) getApplicationIcon(pkg)
 *   2) getApplicationInfo(pkg, 0).loadIcon(pm)
 *   3) 通过 launcher Intent 解析出的 ActivityInfo 取图标
 * 全部失败才返回 null（界面退化为首字母色块）。
 */
private fun loadAppIcon(ctx: Context, pkg: String): Bitmap? {
    val pm = ctx.packageManager
    val d: android.graphics.drawable.Drawable? = try {
        pm.getApplicationIcon(pkg)
    } catch (t: Throwable) {
        null
    } ?: try {
        pm.getApplicationInfo(pkg, 0).loadIcon(pm)
    } catch (t: Throwable) {
        null
    } ?: try {
        val intent = android.content.Intent(android.content.Intent.ACTION_MAIN, null)
            .addCategory(android.content.Intent.CATEGORY_LAUNCHER)
            .setPackage(pkg)
        pm.queryIntentActivities(intent, 0).firstOrNull()?.activityInfo?.loadIcon(pm)
    } catch (t: Throwable) {
        null
    }

    if (d == null) return null
    return try {
        val w = if (d.intrinsicWidth > 0) d.intrinsicWidth else 96
        val h = if (d.intrinsicHeight > 0) d.intrinsicHeight else 96
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        d.setBounds(0, 0, w, h)
        d.draw(c)
        b
    } catch (t: Throwable) {
        null
    }
}

@Composable
private fun Pill(text: String, bg: Color, fg: Color) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(bg)
            .padding(horizontal = 8.dp, vertical = 3.dp),
    ) {
        Text(text = text, fontSize = 10.sp, color = fg, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun StatusPill(target: HookTarget, refresh: Int = 0, enabled: Boolean = true) {
    val c = currentContext()
    val last = remember(target.pkg, refresh) {
        c.getSharedPreferences("hook_status", Context.MODE_PRIVATE)
            .getLong("last_" + target.pkg.replace('.', '_'), 0L)
    }
    when {
        !enabled -> Pill("已关闭", Color(0xFFF1F5F9), Color(0xFF64748B))
        XposedBridge.running(target.pkg) -> Pill("已注入 · 运行中", Color(0xFFE7F8EF), Color(0xFF0F7647))
        XposedBridge.inScope(target.pkg) == true ->
            Pill("作用域已授权", Color(0xFFEEF2FF), Color(0xFF3730A3))
        last > 0L -> Pill("曾注入过", Color(0xFFE7F8EF), Color(0xFF0F7647))
        else -> Pill("未检测到注入", Color(0xFFFEF3C7), Color(0xFF92400E))
    }
}

@Composable
private fun ModePill(restartRequired: Boolean) {
    if (restartRequired) {
        Pill("需重启", Color(0xFFEEF2FF), Color(0xFF3730A3))
    } else {
        Pill("实时", Color(0xFFE7F8EF), Color(0xFF0F7647))
    }
}

// ---------------------------------------------------------------- home

@Composable
private fun HomeScreen(
    state: AppState,
    svcTick: Int,
    onOpen: (String) -> Unit,
    onSearch: (String) -> Unit,
    onFilter: (String) -> Unit,
    onTick: () -> Unit,
    dark: Boolean,
    onToggleDark: () -> Unit,
) {
    val c = currentContext()
    val cs = MiuixTheme.colorScheme
    val targets = HookRegistry.ALL
    val status = remember(state.tick) { c.getSharedPreferences("hook_status", Context.MODE_PRIVATE) }

    var enabledApps = 0
    var enabledFeatures = 0
    var totalFeatures = 0
    for (t in targets) {
        val p = prefsFor(c, t.pkg)
        val master = p.getBoolean(Config.MASTER, false)
        if (master) enabledApps++
        for (f in t.features) {
            totalFeatures++
            if (master && p.getBoolean(f.key, f.defOn)) enabledFeatures++
        }
    }
    val injected = targets.count { XposedBridge.running(it.pkg) }

    var poll by remember { mutableStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) {
            kotlinx.coroutines.delay(3000)
            poll++
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(title = "HookPulse", largeTitle = "HookPulse")
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 8.dp),
        ) {
            // module header
            Row(
                modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Image(
                    painter = androidx.compose.ui.res.painterResource(R.drawable.ic_module_logo),
                    contentDescription = "HookPulse",
                    modifier = Modifier
                        .size(36.dp)
                        .clip(RoundedCornerShape(12.dp)),
                )
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text("HookPulse", fontSize = 17.sp, fontWeight = FontWeight.Bold, color = cs.onSurface)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(if (XposedBridge.active()) Color(0xFF10B981) else Color(0xFFF59E0B)),
                        )
                        Spacer(Modifier.width(5.dp))
                        Text(
                            if (XposedBridge.active()) XposedBridge.frameworkLabel()
                            else "未连接 LSPosed · 请启用模块",
                            fontSize = 11.sp,
                            color = cs.onSurfaceVariantSummary,
                        )
                    }
                }
                // 右上角明暗切换
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(cs.surfaceContainerHigh)
                        .clickable { onToggleDark() },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(if (dark) "☾" else "☀", fontSize = 16.sp, color = cs.onSurface)
                }
            }

            var showExt by remember { mutableStateOf(false) }
            // stats：三张卡一排
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                StatCard("已启用应用", "$enabledApps / ${targets.size}", Modifier.weight(1f))
                UpdateCheckCard(Modifier.weight(1f))
                ExtEntryCard(Modifier.weight(1f)) { showExt = true }
            }

            if (showExt) {
                ExtensionsDialog(onDismiss = { showExt = false })
            }

            Spacer(Modifier.height(10.dp))

            // search
            TextField(
                value = state.search,
                onValueChange = onSearch,
                modifier = Modifier.fillMaxWidth(),
                label = "搜索应用名称或包名",
            )

            Spacer(Modifier.height(8.dp))

            // filter chips
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip("全部", state.filter == "all") { onFilter("all") }
                FilterChip("已启用", state.filter == "enabled") { onFilter("enabled") }
                FilterChip("待注入", state.filter == "unscoped") { onFilter("unscoped") }
            }

            Spacer(Modifier.height(10.dp))

            val q = state.search.trim().lowercase()
            val list = targets.filter { t ->
                val p = prefsFor(c, t.pkg)
                val master = p.getBoolean(Config.MASTER, false)
                val injectedNow = XposedBridge.running(t.pkg)
                val okFilter = when (state.filter) {
                    "enabled" -> master
                    "unscoped" -> !injectedNow
                    else -> true
                }
                val okSearch = q.isEmpty() || t.name.lowercase().contains(q) || t.pkg.lowercase().contains(q)
                okFilter && okSearch
            }

            if (list.isEmpty()) {
                Box(Modifier.fillMaxWidth().padding(vertical = 40.dp), contentAlignment = Alignment.Center) {
                    Text("没有匹配的应用", color = cs.onSurfaceVariantSummary, fontSize = 13.sp)
                }
            }

            for (t in list) {
                AppCard(t, onOpen, onTick, svcTick, poll)
                Spacer(Modifier.height(8.dp))
            }

        }
    }
}

@Composable
private fun StatCard(label: String, value: String, modifier: Modifier = Modifier) {
    val cs = MiuixTheme.colorScheme
    Card(modifier = modifier) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            Text(label, fontSize = 11.sp, color = cs.onSurfaceVariantSummary)
            Spacer(Modifier.height(2.dp))
            Text(value, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = cs.onSurface)
        }
    }
}

private object UpdateChecker {
    const val DEFAULT_REPO = "Cokelce/HookPulse"

    /**
     * 判断 Releases 的 tag 是否比当前版本新。
     * tag 两种写法都支持：
     *  - 点分版本号 v5.4 / 5.4.1 → 与当前 versionName 按分量比较
     *  - 纯数字 v30 / 30 → 与当前 versionCode 比较
     */
    fun isNewerThan(tag: String, curCode: Int, curName: String): Boolean {
        val raw = tag.trim().trimStart('v', 'V')
        if (raw.isEmpty()) return false
        if (raw.all { it.isDigit() }) {
            val t = raw.toIntOrNull() ?: return false
            return t > curCode
        }
        val tagParts = raw.split('.').map { it.filter { c -> c.isDigit() }.toIntOrNull() ?: 0 }
        val curParts = curName.trim().trimStart('v', 'V')
            .split('.').map { it.filter { c -> c.isDigit() }.toIntOrNull() ?: 0 }
        val n = maxOf(tagParts.size, curParts.size)
        for (i in 0 until n) {
            val a = tagParts.getOrElse(i) { 0 }
            val b = curParts.getOrElse(i) { 0 }
            if (a != b) return a > b
        }
        return false
    }

    /** GitHub Releases 最新版：{owner}/{repo} -> [tag, apkUrl, body, releasePageUrl] 或 null。 */
    fun checkGithub(ownerRepo: String): Array<String>? {
        val url = "https://api.github.com/repos/$ownerRepo/releases/latest"
        val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
        conn.connectTimeout = 8000
        conn.readTimeout = 8000
        conn.setRequestProperty("Accept", "application/vnd.github+json")
        conn.setRequestProperty("User-Agent", "HookPulse")
        if (conn.responseCode != 200) return null
        val obj = org.json.JSONObject(conn.inputStream.bufferedReader().readText())
        val tag = obj.optString("tag_name", "")
        val body = obj.optString("body", "")
        var apk = ""
        val assets = obj.optJSONArray("assets")
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                if (a.optString("name", "").endsWith(".apk")) {
                    apk = a.optString("browser_download_url", "")
                    break
                }
            }
        }
        val page = obj.optString("html_url", "https://github.com/$ownerRepo/releases/latest")
        return arrayOf(tag, apk, body, page)
    }
}

@Composable
private fun UpdateCheckCard(modifier: Modifier = Modifier) {
    val c = currentContext()
    val cs = MiuixTheme.colorScheme
    val prefs = remember { c.getSharedPreferences("update", Context.MODE_PRIVATE) }
    var state by remember { mutableStateOf(prefs.getString("last_state", "") ?: "") }
    var checking by remember { mutableStateOf(false) }
    var body by remember { mutableStateOf(prefs.getString("last_body", "") ?: "") }
    var apkUrl by remember { mutableStateOf(prefs.getString("last_apk_url", "") ?: "") }
    var tagName by remember { mutableStateOf(prefs.getString("last_tag", "") ?: "") }
    var showDetail by remember { mutableStateOf(false) }

    fun runCheck() {
        if (checking) return
        val repo = UpdateChecker.DEFAULT_REPO
        checking = true
        state = "checking"
        Thread {
            var text: String
            var newState = "latest"
            var apk = ""
            var page = ""
            var relBody = ""
            var tag = ""
            try {
                val r = UpdateChecker.checkGithub(repo.trim())
                if (r == null) {
                    text = "检查失败：仓库不存在或无 Releases"
                } else {
                    tag = r[0]; apk = r[1]; page = r[3]
                    relBody = r[2]
                    val cur = try {
                        val pi = c.packageManager.getPackageInfo(c.packageName, 0)
                        if (android.os.Build.VERSION.SDK_INT >= 28) pi.longVersionCode.toInt() else pi.versionCode
                    } catch (t: Throwable) { 0 }
                    val newer = UpdateChecker.isNewerThan(tag, cur, currentVersionName(c))
                    if (newer) {
                        newState = "has_new"
                        text = "发现新版本 $tag"
                    } else {
                        text = "已是最新版本（$tag）"
                    }
                }
            } catch (t: Throwable) {
                text = "检查失败：" + (t.message ?: t.javaClass.simpleName)
            }
            prefs.edit()
                .putString("last_result", text)
                .putString("last_state", newState)
                .putString("last_apk_url", apk)
                .putString("last_repo_url", page)
                .putString("last_body", relBody)
                .putString("last_tag", tag)
                .apply()
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                checking = false
                state = newState
                body = relBody
                apkUrl = apk
                tagName = tag
                if (newState == "has_new") {
                    // 有新版本：直接弹出更新弹窗
                    showDetail = true
                } else {
                    android.widget.Toast.makeText(c, text, android.widget.Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    Card(modifier = modifier.clickable { runCheck() }) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            Text("检查更新", fontSize = 11.sp, color = cs.onSurfaceVariantSummary)
            Spacer(Modifier.height(2.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    when {
                        checking -> "检查中…"
                        state == "has_new" -> "有新版本"
                        else -> "v" + currentVersionName(c)
                    },
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (state == "has_new") Color(0xFF0F7647) else Color(0xFF4F46E5),
                )
                Spacer(Modifier.width(4.dp))
                Text("›", fontSize = 15.sp, color = Color(0xFF4F46E5), fontWeight = FontWeight.Bold)
            }
        }
    }

    if (showDetail) {
        UpdateDetailDialog(
            tag = tagName,
            body = body,
            apkUrl = apkUrl,
            onDownload = { if (apkUrl.isNotBlank()) openInBrowser(c, apkUrl) },
            onDismiss = { showDetail = false },
        )
    }
}

/** 从 Release markdown 正文里取一行人类可读的摘要（去掉 #、*、反引号等标记）。 */
private fun releaseSummary(body: String): String {
    if (body.isBlank()) return "该版本未提供更新说明"
    for (raw in body.lines()) {
        var line = raw.trim()
        if (line.isEmpty()) continue
        if (line.startsWith("#")) line = line.trimStart('#').trim()
        if (line.isEmpty()) continue
        line = line.replace("**", "").replace("`", "").replace("*", "")
        line = line.trim()
        if (line.isEmpty()) continue
        return line
    }
    return "该版本未提供更新说明"
}

/** 把 Release markdown 正文转成适合纯文本显示的内容（去标记、去空行）。 */
private fun plainReleaseText(body: String): String {
    if (body.isBlank()) return "该版本未提供更新说明"
    val out = StringBuilder()
    for (raw in body.lines()) {
        var line = raw.trim()
        if (line.isEmpty()) continue
        val isBullet = line.startsWith("-") || line.startsWith("*")
        if (isBullet) line = line.trimStart('-', '*').trim()
        if (line.startsWith("#")) line = line.trimStart('#').trim()
        line = line.replace("**", "").replace("`", "")
        if (line.isEmpty()) continue
        out.append(if (isBullet) "· " else "").append(line).append('\n')
    }
    return out.toString().trim().ifEmpty { "该版本未提供更新说明" }
}

/** 更新详情弹窗：完整更新说明 + 下载按钮。 */
@Composable
private fun UpdateDetailDialog(
    tag: String,
    body: String,
    apkUrl: String,
    onDownload: () -> Unit,
    onDismiss: () -> Unit,
) {
    val cs = MiuixTheme.colorScheme
    Dialog(onDismissRequest = onDismiss) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column {
                // 顶部插画区（用模块图标代替火箭插画）
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(120.dp)
                        .background(
                            androidx.compose.ui.graphics.Brush.verticalGradient(
                                listOf(Color(0xFFDBE7FF), Color(0xFFF3F6FF))
                            )
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("🚀", fontSize = 44.sp)
                }
                Column(Modifier.padding(18.dp)) {
                    Text(
                        "发现新版本" + if (tag.isNotBlank()) "  " + tag else "",
                        fontSize = 16.sp, fontWeight = FontWeight.Bold,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(10.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 260.dp)
                            .verticalScroll(rememberScrollState())
                    ) {
                        Text(
                            plainReleaseText(body),
                            fontSize = 12.sp,
                            color = cs.onSurfaceVariantSummary,
                        )
                    }
                    Spacer(Modifier.height(12.dp))
                    if (apkUrl.isNotBlank()) {
                        Text(
                            apkUrl,
                            fontSize = 10.sp,
                            color = cs.onSurfaceVariantSummary,
                            modifier = Modifier.clickable(onClick = onDownload),
                        )
                        Spacer(Modifier.height(4.dp))
                    }
                    Button(
                        onClick = {
                            onDownload()
                            onDismiss()
                        },
                        enabled = apkUrl.isNotBlank(),
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("立即升级") }
                    Spacer(Modifier.height(4.dp))
                    TextButton("稍后再说", onClick = onDismiss, modifier = Modifier.fillMaxWidth())
                }
            }
        }
    }
}

/** 用系统 DownloadManager 下载 APK；失败时退化到浏览器打开。 */
private fun openInBrowser(c: Context, url: String) {
    try {
        val i = Intent(Intent.ACTION_VIEW, Uri.parse(url))
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        c.startActivity(i)
    } catch (t: Throwable) {
        android.widget.Toast.makeText(c, "无法打开下载地址", android.widget.Toast.LENGTH_LONG).show()
    }
}

/** 截断长文本并加省略号。 */
private fun ellipsis(s: String, max: Int): String {
    if (s.length <= max) return s
    return s.take(max - 1).trimEnd() + "…"
}

/** 读取当前安装包的 versionName。 */
private fun currentVersionName(c: Context): String {
    return try {
        c.packageManager.getPackageInfo(c.packageName, 0).versionName ?: ""
    } catch (t: Throwable) {
        ""
    }
}

@Composable
private fun ExtEntryCard(modifier: Modifier = Modifier, onClick: () -> Unit) {
    val cs = MiuixTheme.colorScheme
    Card(modifier = modifier.clickable { onClick() }) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            Text("拓展功能", fontSize = 11.sp, color = cs.onSurfaceVariantSummary)
            Spacer(Modifier.height(2.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("进入", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFF4F46E5))
                Spacer(Modifier.width(4.dp))
                Text("›", fontSize = 15.sp, color = Color(0xFF4F46E5), fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
private fun ExtensionsDialog(onDismiss: () -> Unit) {
    val cs = MiuixTheme.colorScheme
    Dialog(onDismissRequest = onDismiss) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(18.dp)) {
                Text("拓展功能", fontSize = 16.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(8.dp))
                Text(
                    "以下能力为预留入口，后续版本逐步开放：",
                    fontSize = 12.sp, color = cs.onSurfaceVariantSummary,
                )
                Spacer(Modifier.height(8.dp))
                listOf(
                    "配置导入 / 导出（开发中）",
                    "Hook 命中日志查看（开发中）",
                    "更多应用适配（按注册表接入）",
                ).forEach { item ->
                    Text("· $item", fontSize = 13.sp, color = cs.onSurface)
                    Spacer(Modifier.height(4.dp))
                }
                Spacer(Modifier.height(12.dp))
                Button(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) { Text("知道了") }
            }
        }
    }
}

@Composable
private fun MiniChip(label: String, active: Boolean, onClick: () -> Unit) {
    val fg = if (active) Color(0xFF4F46E5) else Color(0xFF64748B)
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(if (active) Color(0xFFEEF2FF) else Color(0xFFF1F5F9))
            .clickable { onClick() }
            .padding(horizontal = 16.dp, vertical = 7.dp),
    ) {
        Text(label, fontSize = 12.sp, color = fg, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun FilterChip(label: String, active: Boolean, onClick: () -> Unit) {
    val cs = MiuixTheme.colorScheme
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(if (active) Color(0xFFEEF2FF) else cs.surfaceContainerHigh)
            .clickable { onClick() }
            .padding(horizontal = 14.dp, vertical = 6.dp),
    ) {
        Text(
            label,
            fontSize = 12.sp,
            color = if (active) Color(0xFF3730A3) else cs.onSurfaceVariantSummary,
            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
        )
    }
}

@Composable
private fun AppCard(target: HookTarget, onOpen: (String) -> Unit, onTick: () -> Unit, svcTick: Int, poll: Int) {
    val c = currentContext()
    val cs = MiuixTheme.colorScheme
    val prefs = prefsFor(c, target.pkg)
    var master by remember(target.pkg) { mutableStateOf(prefs.getBoolean(Config.MASTER, false)) }
    val onCount = if (master) target.features.count { prefs.getBoolean(it.key, it.defOn) } else 0

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onOpen(target.pkg) },
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AppIcon(target, 44)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(target.name, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = cs.onSurface)
                    Spacer(Modifier.width(6.dp))
                    Text(target.versionLabel, fontSize = 10.sp, color = cs.onSurfaceVariantSummary)
                }
                Text(target.pkg, fontSize = 10.sp, color = cs.onSurfaceVariantSummary)
                Spacer(Modifier.height(4.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    StatusPill(target, svcTick + poll, master)
                    Text("$onCount/${target.features.size} 功能开启", fontSize = 10.sp, color = cs.onSurfaceVariantSummary)
                }
            }
            Switch(
                checked = master,
                onCheckedChange = { v ->
                    master = v
                    prefs.putBool(target.pkg, Config.MASTER, v)
                    if (v) autoRequestScope(c, target)
                    onTick()
                },
            )
        }
    }
}

/** 打开应用开关时自动向 LSPosed 申请作用域。 */
private fun autoRequestScope(ctx: Context, target: HookTarget) {
    val scoped = XposedBridge.inScope(target.pkg)
    if (scoped == true) return
    if (!XposedBridge.active()) {
        Toast.makeText(ctx, "未连接 LSPosed，请先在 LSPosed 中启用本模块", Toast.LENGTH_LONG).show()
        return
    }
    XposedBridge.requestScope(
        target.pkg,
        { Toast.makeText(ctx, "已为「${target.name}」申请作用域，强停该应用后生效", Toast.LENGTH_SHORT).show() },
        { msg -> Toast.makeText(ctx, "申请作用域失败：$msg", Toast.LENGTH_LONG).show() },
    )
}

@Composable
private fun ScopeHintDialog(target: HookTarget, onDismiss: () -> Unit) {
    val dialogCtx = currentContext()
    var busy by remember { mutableStateOf(false) }
    Dialog(onDismissRequest = onDismiss) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(18.dp)) {
                Text("为「${target.name}」申请作用域", fontSize = 16.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(8.dp))
                Text(
                    if (XposedBridge.active())
                        "可以直接向 LSPosed 申请把该应用加入作用域；授权后强停应用即可生效。"
                    else
                        "未连接到 LSPosed 服务。请先在 LSPosed 中启用本模块，再回来申请作用域。",
                    fontSize = 13.sp,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
                Spacer(Modifier.height(14.dp))
                Button(
                    onClick = {
                        busy = true
                        XposedBridge.requestScope(
                            target.pkg,
                            {
                                busy = false
                                Toast.makeText(dialogCtx, "已授权作用域，请重启应用", Toast.LENGTH_SHORT).show()
                                onDismiss()
                            },
                            { msg ->
                                busy = false
                                Toast.makeText(dialogCtx, "申请失败：" + msg, Toast.LENGTH_LONG).show()
                            },
                        )
                    },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(if (busy) "申请中…" else "申请作用域") }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(onClick = onDismiss, modifier = Modifier.weight(1f)) { Text("关闭") }
                    Button(
                        onClick = { openAppInfo(dialogCtx, target.pkg); onDismiss() },
                        modifier = Modifier.weight(1f),
                    ) { Text("打开应用信息") }
                }
            }
        }
    }
}

// ---------------------------------------------------------------- detail

@Composable
private fun DetailScreen(
    target: HookTarget,
    svcTick: Int,
    onBack: () -> Unit,
    onTick: () -> Unit,
    dark: Boolean,
    onToggleDark: () -> Unit,
) {
    val c = currentContext()
    val cs = MiuixTheme.colorScheme
    val prefs = prefsFor(c, target.pkg)
    var master by remember(target.pkg) { mutableStateOf(prefs.getBoolean(Config.MASTER, false)) }
    var refresh by remember { mutableStateOf(0) }
    val detailCtx = currentContext()

    val categories = target.features.map { it.category }.distinct()

    Scaffold(
        topBar = {
            TopAppBar(
                title = target.name,
                largeTitle = target.name,
                navigationIcon = {
                    IconButton(onClick = onBack) { Text("‹", fontSize = 22.sp) }
                },
                actions = {
                    Box(
                        modifier = Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .background(cs.surfaceContainerHigh)
                            .clickable { onToggleDark() },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(if (dark) "☾" else "☀", fontSize = 14.sp, color = cs.onSurface)
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 8.dp),
        ) {
            // summary card
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        AppIcon(target, 48)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(target.name, fontSize = 16.sp, fontWeight = FontWeight.Bold, color = cs.onSurface)
                            Text(target.pkg + " · " + target.versionLabel, fontSize = 10.sp, color = cs.onSurfaceVariantSummary)
                            Spacer(Modifier.height(4.dp))
                            StatusPill(target, svcTick, master)
                        }
                        Switch(
                            checked = master,
                            onCheckedChange = {
                                master = it
                                prefs.putBool(target.pkg, Config.MASTER, it)
                                if (it) autoRequestScope(c, target)
                                onTick()
                            },
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(1.dp)
                            .background(cs.dividerLine),
                    )
                    Spacer(Modifier.height(10.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        val onCount = if (master) target.features.count { prefs.getBoolean(it.key, it.defOn) } else 0
                        Text(
                            "已开启功能 $onCount / ${target.features.size}",
                            fontSize = 12.sp, color = cs.onSurfaceVariantSummary,
                            modifier = Modifier.weight(1f),
                        )
                        MiniChip("全开", active = true) {
                            for (f in target.features) prefs.putBool(target.pkg, f.key, true)
                            refresh++
                            onTick()
                        }
                        Spacer(Modifier.width(8.dp))
                        MiniChip("全关", active = false) {
                            for (f in target.features) prefs.putBool(target.pkg, f.key, false)
                            refresh++
                            onTick()
                        }
                    }
                }
            }

            Spacer(Modifier.height(10.dp))

            // restart action row
            Card(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            restartAppWithRoot(detailCtx, target.pkg) { ok ->
                                if (ok) {
                                    Toast.makeText(detailCtx, "已重启「${target.name}」", Toast.LENGTH_SHORT).show()
                                } else {
                                    Toast.makeText(detailCtx, "获取 Root 失败，请手动强停", Toast.LENGTH_LONG).show()
                                    openAppInfo(detailCtx, target.pkg)
                                }
                            }
                        }
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier = Modifier
                            .size(30.dp)
                            .clip(RoundedCornerShape(9.dp))
                            .background(Color(0xFFEEF2FF)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("⟳", fontSize = 16.sp, color = Color(0xFF4F46E5), fontWeight = FontWeight.Bold)
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text("重启应用", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = cs.onSurface)
                        Text(
                            "强停并重新拉起，让“需重启”的 Hook 生效",
                            fontSize = 11.sp, color = cs.onSurfaceVariantSummary,
                        )
                    }
                    Text("›", fontSize = 16.sp, color = cs.onSurfaceVariantSummary)
                }
            }

            // feature groups
            key(refresh) {
                for (cat in categories) {
                    Spacer(Modifier.height(12.dp))
                    SmallTitle(text = cat)
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column {
                            val items = target.features.filter { it.category == cat }
                            for ((idx, f) in items.withIndex()) {
                                FeatureRow(
                                    feature = f,
                                    checked = master && prefs.getBoolean(f.key, f.defOn),
                                    enabled = master,
                                    onChecked = { v ->
                                        prefs.putBool(target.pkg, f.key, v)
                                        refresh++
                                        onTick()
                                    },
                                )
                                if (idx != items.lastIndex) {
                                    Box(
                                        Modifier
                                            .fillMaxWidth()
                                            .padding(start = 14.dp)
                                            .height(1.dp)
                                            .background(cs.dividerLine),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(12.dp))
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp)) {
                    Text("说明", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = cs.onSurface)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "· 标记“实时”的功能切换后立即生效\n" +
                            "· 标记“需重启”的功能要强停并重开目标应用\n" +
                            "· 团队同步、云存储等服务端校验的能力无法本地解除\n" +
                            "· “验真显示通过/时间地点可编辑”只改本机，服务端仍会判定",
                        fontSize = 11.sp,
                        color = cs.onSurfaceVariantSummary,
                    )
                }
            }
            Spacer(Modifier.height(20.dp))
        }
    }
}

@Composable
private fun FeatureRow(
    feature: HookFeature,
    checked: Boolean,
    enabled: Boolean,
    onChecked: (Boolean) -> Unit,
) {
    val cs = MiuixTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(feature.title, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = cs.onSurface)
                Spacer(Modifier.width(6.dp))
                ModePill(feature.restartRequired)
            }
            Text(feature.desc, fontSize = 11.sp, color = cs.onSurfaceVariantSummary)
        }
        Switch(checked = checked, onCheckedChange = onChecked, enabled = enabled)
    }
}
