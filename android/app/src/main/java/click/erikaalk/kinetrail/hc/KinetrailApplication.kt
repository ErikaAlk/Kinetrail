package click.erikaalk.kinetrail.hc

import android.app.Application
import android.content.Context
import click.erikaalk.backup.BackupHooks
import click.erikaalk.backup.CloudBackup
import click.erikaalk.kinetrail.hc.calendar.CalendarCache
import click.erikaalk.kinetrail.hc.calendar.postDeleteMeasurement
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.time.YearMonth

class KinetrailApplication : Application() {
    internal val calendarCache by lazy { CalendarCache(cacheDir) }
    private val calendarScope = MainScope()
    private var deletion: Deferred<Result<Unit>>? = null

    // 由主线程提交和查询。Activity 重建时，已确认的删除仍需完成本机缓存清理。
    internal val pendingDeletion get() = deletion?.takeUnless { it.isCompleted }

    internal fun deleteMeasurement(token: String, month: YearMonth, recordId: String): Deferred<Result<Unit>> {
        check(pendingDeletion == null)
        return calendarScope.async {
            runCatching { postDeleteMeasurement(token, recordId) }
                .onSuccess { withContext(Dispatchers.IO) { calendarCache.invalidate(month, recordId) } }
        }.also { deletion = it }
    }

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        CloudBackup.install(base, object : BackupHooks {
            override fun includePreference(name: String, key: String) =
                name != "sync" || key == "home_screen" || key == "report_format"

            override fun includeFile(path: String) = path != "files/last-ocr.json"

            override fun exportSecrets(context: Context): JSONObject {
                val prefs = context.getSharedPreferences("sync", MODE_PRIVATE)
                return JSONObject().apply {
                    if (prefs.contains("token_ct")) {
                        put("origin", BuildConfig.KINETRAIL_ORIGIN)
                        put("token", requireNotNull(TokenStore.load(prefs)) { "推送令牌解密失败，备份已终止" })
                    }
                }
            }

            override fun importSecrets(context: Context, secrets: JSONObject) {
                val prefs = context.getSharedPreferences("sync", MODE_PRIVATE)
                // 旧备份可能携带其他设备的同步进度，恢复后应从本机重新读取。
                val editor = prefs.edit()
                prefs.all.keys.filterNot { includePreference("sync", it) }.forEach { editor.remove(it) }
                check(editor.commit()) { "清理设备同步进度失败" }
                if (secrets.optString("origin") == BuildConfig.KINETRAIL_ORIGIN && secrets.has("token")) {
                    TokenStore.save(prefs, secrets.getString("token"), synchronous = true)
                }
            }

            override fun afterFilesRestored(context: Context) {
                val calendar = Regex("""calendar-\d{4}-\d{2}\.json(\.tmp)?""")
                context.cacheDir.listFiles().orEmpty().filter { it.isFile && calendar.matches(it.name) }.forEach {
                    check(it.delete() || !it.exists()) { "清理日历缓存失败" }
                }
            }
        })
    }

    override fun onCreate() {
        super.onCreate()
        if (CloudBackup.current().isRecoveryProcess) return
        CloudBackup.current().start()
        CloudBackup.current().finishRestore()
    }
}
