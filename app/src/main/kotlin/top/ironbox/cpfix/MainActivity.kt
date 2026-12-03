package top.ironbox.cpfix

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import top.ironbox.cpfix.ui.CpfixPage
import top.ironbox.cpfix.ui.CpfixTheme
import top.ironbox.cpfix.ui.PageState

class MainActivity : ComponentActivity() {
    companion object {
        init {
            Shell.setDefaultBuilder(Shell.Builder.create().setTimeout(10))
        }

        private const val POLL_MS = 1000L
        private const val STATIC_EVERY = 10
        private const val LOG_LINES = 50
    }

    private var root by mutableStateOf<Boolean?>(null)
    private var page by mutableStateOf<PageState?>(null)
    private val repo = Repository()
    private val writes = Mutex()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { CpfixTheme { Screen() } }
        lifecycleScope.launch { loop() }
    }

    @Composable
    private fun Screen() {
        val p = page
        when {
            root == false -> Message("没有 root 权限：请在 KernelSU 管理器里授予本应用超级用户权限后重开。")
            root == null -> Message("正在请求 root 权限…")
            p == null -> Message("正在读取…")
            else -> CpfixPage(p)
        }
    }

    @Composable
    private fun Message(text: String) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Text(text, Modifier.statusBarsPadding().padding(16.dp))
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
        if (p == null) page = PageState(s, ::write) else p.update(s)
    }

    /** Sysfs and cpfix.conf, one write at a time and in the order the user made them (undo included). */
    private fun write(name: String, value: Int) {
        lifecycleScope.launch {
            writes.withLock { Root.writeParam(Params.byName.getValue(name), value) }
        }
    }
}
