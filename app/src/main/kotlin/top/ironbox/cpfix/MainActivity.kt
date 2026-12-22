package top.ironbox.cpfix

import android.Manifest
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import top.ironbox.cpfix.ui.CpfixPage
import top.ironbox.cpfix.ui.NoRootMessage
import top.ironbox.cpfix.ui.StatusMessage
import top.ironbox.cpfix.ui.CpfixTheme
import top.ironbox.cpfix.ui.PageState

class MainActivity : ComponentActivity() {
    companion object {
        private const val POLL_MS = 1000L
        private const val STATIC_EVERY = 10
        private const val LOG_LINES = 50
    }

    private var root by mutableStateOf<Boolean?>(null)
    private var page by mutableStateOf<PageState?>(null)
    private var notifyOn by mutableStateOf(false)
    private var askedNotifyOnce = false
    private val repo = Repository()
    private val writes = Mutex()

    private val requestNotifyPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        askedNotifyOnce = true
        if (granted) {
            PowerNotifyPrefs.setEnabled(this, true)
            notifyOn = true
            page?.notifyEnabled = true
            PowerNotifyService.sync(this)
        } else {
            PowerNotifyPrefs.setEnabled(this, false)
            notifyOn = false
            page?.notifyEnabled = false
            PowerNotifyService.stop(this)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        PowerNotifyService.ensureChannel(this)
        notifyOn = PowerNotifyPrefs.isEnabled(this) && PowerNotifyService.hasPermission(this)
        if (PowerNotifyPrefs.isEnabled(this) && !PowerNotifyService.hasPermission(this)) {
            requestNotifyPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            PowerNotifyService.sync(this)
        }
        setContent { CpfixTheme { Screen() } }
        lifecycleScope.launch { loop() }
    }

    override fun onResume() {
        super.onResume()
        notifyOn = PowerNotifyPrefs.isEnabled(this) && PowerNotifyService.hasPermission(this)
        page?.notifyEnabled = notifyOn
        PowerNotifyService.sync(this)
    }

    private fun toggleNotify() {
        if (notifyOn) {
            PowerNotifyPrefs.setEnabled(this, false)
            notifyOn = false
            page?.notifyEnabled = false
            PowerNotifyService.stop(this)
            PowerMonitorJobService.syncSchedule(this)
        } else if (PowerNotifyService.hasPermission(this)) {
            PowerNotifyPrefs.setEnabled(this, true)
            notifyOn = true
            page?.notifyEnabled = true
            PowerNotifyService.sync(this)
        } else if (askedNotifyOnce && !shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)) {
            runCatching {
                startActivity(
                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, packageName),
                )
            }
        } else {
            requestNotifyPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    @Composable
    private fun Screen() {
        val p = page
        when {
            root == false -> NoRootMessage()
            root == null -> StatusMessage("正在请求 root 权限", "请在弹出的窗口里选择允许。", loading = true)
            p == null -> StatusMessage("读取中", "正在读取充电状态…", loading = true)
            else -> CpfixPage(p)
        }
    }

    /** Samples, history and parameters are read only while the activity is started; nothing runs in the background. */
    private suspend fun loop() {
        val ok = Root.available()
        root = ok
        if (!ok) return
        repeatOnLifecycle(Lifecycle.State.STARTED) {
            apply(repo.enter())
            launch {
                snapshotFlow { page?.sheet == true }.distinctUntilChanged().filter { it }.collect {
                    page?.log = Root.tail(Paths.LOG, LOG_LINES)
                    apply(repo.refreshStatic())
                }
            }
            var tick = 0
            while (true) {
                delay(POLL_MS)
                apply(repo.poll())
                if (++tick % STATIC_EVERY == 0) apply(repo.refreshStatic())
            }
        }
    }

    private fun apply(s: Session) {
        val p = page
        if (p == null) {
            page = PageState(
                s,
                onWrite = ::write,
                initialNotifyEnabled = notifyOn,
                onToggleNotify = ::toggleNotify,
            )
        } else {
            p.update(s)
            p.notifyEnabled = notifyOn
        }
    }

    /** Sysfs and cpfix.conf, one write at a time and in the order the user made them (undo included). */
    private fun write(name: String, value: Int) {
        lifecycleScope.launch {
            writes.withLock { Root.writeParam(Params.byName.getValue(name), value) }
        }
    }
}

