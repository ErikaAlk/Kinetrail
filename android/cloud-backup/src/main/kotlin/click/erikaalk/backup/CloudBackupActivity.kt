package click.erikaalk.backup

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.work.WorkInfo
import androidx.work.WorkManager
import click.erikaalk.coloroskit.CoText
import click.erikaalk.coloroskit.CoTheme
import click.erikaalk.coloroskit.components.CoAlertDialog
import click.erikaalk.coloroskit.components.CoBarAction
import click.erikaalk.coloroskit.components.CoCard
import click.erikaalk.coloroskit.components.CoCardGroup
import click.erikaalk.coloroskit.components.CoDialogButton
import click.erikaalk.coloroskit.components.CoDialogButtonRole
import click.erikaalk.coloroskit.components.CoPanelTitleBar
import click.erikaalk.coloroskit.components.CoTextField
import click.erikaalk.coloroskit.components.CoTrailing
import click.erikaalk.coloroskit.tokens.CoTokens
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

class CloudBackupActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { CoTheme { BackupScreen { finish() } } }
    }
}

@Composable
fun CloudBackupRestoreEntry(enabled: Boolean = true) {
    val context = LocalContext.current
    CoTheme {
        CoCardGroup {
            item("从云端恢复", enabled = enabled, trailing = CoTrailing.Arrow, onClick = { CloudBackup.open(context) })
        }
    }
}

@Composable
private fun BackupScreen(onBack: () -> Unit) {
    val backup = CloudBackup.current()
    val initial = remember { backup.configuration() }
    var address by remember { mutableStateOf(initial?.address.orEmpty()) }
    var username by remember { mutableStateOf(initial?.username.orEmpty()) }
    var password by remember { mutableStateOf("") }
    var encryptionPassword by remember { mutableStateOf("") }
    var repeated by remember { mutableStateOf("") }
    var automatic by remember { mutableStateOf(initial?.automatic ?: false) }
    var configured by remember { mutableStateOf(initial != null) }
    var savedAccount by remember { mutableStateOf(initial?.let { it.address to it.username }) }
    var selected by remember { mutableStateOf<BackupSnapshot?>(null) }
    var task by remember { mutableStateOf<UUID?>(null) }
    val info = task?.let { id -> WorkManager.getInstance(backup.context).getWorkInfoByIdFlow(id).collectAsState(initial = null).value }
    val busy = info?.state?.isFinished == false || task != null && info == null
    val snapshots = backup.cachedSnapshots()
    Column(Modifier.fillMaxSize().background(CoTokens.Color.surfaceGrouped.current).statusBarsPadding().navigationBarsPadding()) {
        CoPanelTitleBar("云端备份", CoBarAction("返回", text = "返回", onClick = onBack))
        Column(
            Modifier.verticalScroll(rememberScrollState()).imePadding().padding(bottom = CoTokens.List.listBottomPadding),
            verticalArrangement = Arrangement.spacedBy(CoTokens.List.cardGapMin),
        ) {
            val tooShort = encryptionPassword.isNotEmpty() && encryptionPassword.length < CloudBackup.MIN_ENCRYPTION_PASSWORD
            val mismatch = repeated.length >= encryptionPassword.length && repeated != encryptionPassword
            val validAddress = CloudBackup.isAddress(address)
            val hidden = PasswordVisualTransformation()
            val passwordKeyboard = KeyboardOptions(keyboardType = KeyboardType.Password)
            CoCard(contentPadding = PaddingValues(horizontal = CoTokens.List.paddingH)) {
                CoTextField(address, { address = it.trim() }, label = "WebDAV 地址", enabled = !busy,
                    error = if (address.length > "https://".length && !validAddress) "请填写以 https:// 开头的完整地址" else null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
                CoTextField(username, { username = it.trim() }, label = "用户名", enabled = !busy)
                CoTextField(password, { password = it }, label = if (configured) "更换登录密码" else "登录密码", enabled = !busy,
                    keyboardOptions = passwordKeyboard, visualTransformation = hidden)
            }
            CoCard(contentPadding = PaddingValues(horizontal = CoTokens.List.paddingH)) {
                CoTextField(encryptionPassword, { encryptionPassword = it }, label = if (configured) "更换加密密码" else "加密密码", enabled = !busy,
                    error = if (tooShort) "至少需要 ${CloudBackup.MIN_ENCRYPTION_PASSWORD} 位" else null,
                    keyboardOptions = passwordKeyboard, visualTransformation = hidden)
                if (encryptionPassword.isNotEmpty()) CoTextField(repeated, { repeated = it }, label = "再次输入加密密码", enabled = !busy,
                    error = if (mismatch) "两次输入的加密密码不一致" else null,
                    keyboardOptions = passwordKeyboard, visualTransformation = hidden)
            }
            CoText("备份在手机上加密后再上传，内容包含应用数据和连接凭据。忘记加密密码后无法恢复备份，请另外保存。更换加密密码后，之前的备份仍需使用原来的加密密码恢复。",
                Modifier.padding(horizontal = CoTokens.List.paddingH), style = CoTokens.Type.bodyS)
            CoCardGroup {
                item("自动备份", summary = "每天在 Wi-Fi 连接且电量充足时备份", enabled = !busy,
                    trailing = CoTrailing.Switch(automatic) { automatic = it })
                val sameAccount = savedAccount == address to username
                val complete = validAddress && username.isNotEmpty() && (password.isNotEmpty() || configured && sameAccount) &&
                    (encryptionPassword.isNotEmpty() || configured) && !tooShort && (encryptionPassword.isEmpty() || repeated == encryptionPassword)
                item("保存配置", enabled = !busy && complete, onClick = {
                    backup.configure(address, username, password, encryptionPassword, automatic)
                    password = ""
                    encryptionPassword = ""
                    repeated = ""
                    val saved = requireNotNull(backup.configuration())
                    address = saved.address
                    savedAccount = saved.address to saved.username
                    configured = true
                    task = backup.enqueue("refresh")
                })
            }
            CoCardGroup {
                item("立即备份", enabled = configured && !busy, onClick = { task = backup.enqueue("backup") })
                item("刷新历史备份", enabled = configured && !busy, onClick = { task = backup.enqueue("refresh") })
            }
            val status = when {
                busy -> "正在处理，请保持网络连接"
                info?.state == WorkInfo.State.FAILED -> "操作失败，请检查 WebDAV 地址、用户名、密码、网络和可用空间"
                info?.state == WorkInfo.State.CANCELLED -> "操作已取消"
                info?.state == WorkInfo.State.SUCCEEDED -> "操作已完成"
                else -> ""
            }
            if (status.isNotEmpty()) CoText(status, Modifier.padding(horizontal = CoTokens.List.paddingH), style = CoTokens.Type.bodyS)
            if (java.io.File(backup.workDir, "restore-ready.json").exists()) {
                CoCardGroup {
                    item("应用恢复数据", summary = "应用将关闭，重新打开后使用恢复的数据", enabled = !busy,
                        onClick = { android.os.Process.killProcess(android.os.Process.myPid()) })
                }
            }
            if (snapshots.isEmpty() && configured && !busy) CoText("暂无云端备份", Modifier.padding(horizontal = CoTokens.List.paddingH))
            if (snapshots.isNotEmpty()) CoCardGroup {
                for (snapshot in snapshots) {
                    val time = snapshot.createdAt.atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))
                    item(time, summary = "${(snapshot.size + 1023) / 1024} KB", enabled = !busy,
                        trailing = CoTrailing.Status("恢复", arrow = false), onClick = { selected = snapshot })
                }
            }
        }
    }
    selected?.let { snapshot ->
        CoAlertDialog(
            onDismissRequest = { selected = null }, title = "恢复云端备份",
            message = "完整校验后将替换本机应用数据。请先备份尚未保存的新数据。恢复后需要关闭并重新打开应用。",
            buttons = listOf(
                CoDialogButton("取消") { selected = null },
                CoDialogButton("恢复数据", CoDialogButtonRole.Danger) {
                    task = backup.enqueue("restore", snapshot.name)
                    selected = null
                },
            ),
        )
    }
}
