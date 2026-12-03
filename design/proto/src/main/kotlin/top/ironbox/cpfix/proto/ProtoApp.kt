package top.ironbox.cpfix.proto

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import top.ironbox.cpfix.Params

/** Placeholder until the design lands: proves data, shared code and screenshots work. */
@Composable
fun ProtoApp(session: Session) {
    Surface {
        Column(Modifier.padding(16.dp)) {
            Text("cpfix ${session.version}")
            Text("${session.samples.size} 个样本，${session.pdos.size} 个 PDO，${Params.all.size} 个参数")
        }
    }
}
