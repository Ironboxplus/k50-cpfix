package top.ironbox.cpfix.proto

import android.content.Context
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.remember
import top.ironbox.cpfix.Session
import top.ironbox.cpfix.SessionJson
import top.ironbox.cpfix.ui.CpfixPage
import top.ironbox.cpfix.ui.CpfixTheme
import top.ironbox.cpfix.ui.PageState

const val SESSION_ASSET = "session_20261204.json"

/** The recorded session through the same model the app builds from the history node and its polling. */
fun loadSession(ctx: Context): Session =
    SessionJson.parse(ctx.assets.open(SESSION_ASSET).bufferedReader(Charsets.UTF_8).use { it.readText() })

class ProtoActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val session = loadSession(this).copy(newestWallMs = System.currentTimeMillis())
        setContent {
            CpfixTheme {
                val state = remember { PageState(session) }
                CpfixPage(state)
            }
        }
    }
}
