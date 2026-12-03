package top.ironbox.cpfix.proto

import android.content.Context
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.remember

const val SESSION_ASSET = "session_20261204.json"

fun loadSession(ctx: Context): Session =
    parseSession(ctx.assets.open(SESSION_ASSET).bufferedReader(Charsets.UTF_8).use { it.readText() })

class ProtoActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val session = loadSession(this)
        setContent {
            ProtoTheme {
                val state = remember { ProtoState(session) }
                ProtoApp(state)
            }
        }
    }
}
