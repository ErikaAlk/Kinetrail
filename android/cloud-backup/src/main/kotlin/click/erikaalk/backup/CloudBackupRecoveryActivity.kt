package click.erikaalk.backup

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.lifecycleScope
import click.erikaalk.coloroskit.CoText
import click.erikaalk.coloroskit.CoTheme
import click.erikaalk.coloroskit.components.CoAlertDialog
import click.erikaalk.coloroskit.components.CoBarAction
import click.erikaalk.coloroskit.components.CoCardGroup
import click.erikaalk.coloroskit.components.CoDialogButton
import click.erikaalk.coloroskit.components.CoDialogButtonRole
import click.erikaalk.coloroskit.components.CoPanelTitleBar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class CloudBackupRecoveryActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        check(CloudBackup.current().isRecoveryProcess)
        setContent {
            CoTheme {
                var confirm by remember { mutableStateOf(false) }
                var completed by remember { mutableStateOf(false) }
                var busy by remember { mutableStateOf(false) }
                Column(Modifier.fillMaxSize().statusBarsPadding()) {
                    CoPanelTitleBar("恢复管理", CoBarAction("关闭", text = "关闭", onClick = { finish() }))
                    CoText(if (completed) "已取消本次恢复，可以重新打开应用" else "取消待恢复操作时，会使用保留的目录恢复原有应用数据。云端历史备份不会删除。")
                    CoCardGroup {
                        item("恢复原有数据", enabled = !busy && !completed, onClick = { confirm = true })
                    }
                }
                if (confirm) CoAlertDialog(
                    onDismissRequest = { confirm = false }, title = "取消本次恢复", message = "将取消待恢复的云端快照，并恢复本机原有数据。",
                    buttons = listOf(CoDialogButton("继续等待") { confirm = false }, CoDialogButton("恢复原有数据", CoDialogButtonRole.Danger) {
                        confirm = false
                        busy = true
                        lifecycleScope.launch {
                            withContext(Dispatchers.IO) { CloudBackup.current().cancelPendingRestore() }
                            completed = true
                            busy = false
                        }
                    }),
                )
            }
        }
    }
}
