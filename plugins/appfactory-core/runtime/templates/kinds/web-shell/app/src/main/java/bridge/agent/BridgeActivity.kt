package {{APPLICATION_ID}}.bridge.agent

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

/**
 * The bridge's own screen, opened from the launcher shortcut (long-press the app icon).
 *
 * Deliberately NOT part of the app's web UI: switching an agent bridge on is a decision about
 * the device, not a feature of the page, and the page must never be able to reach this.
 * `exported="false"` in the manifest means only the launcher (and this app) can open it --
 * verified on the phone, where Termux's `am start` was refused with a SecurityException.
 *
 * The pairing code shown here contains the PORT for a reason: the client is told exactly
 * where to connect, so it never scans, and the port is already bound when the code appears.
 */
class BridgeActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme { Surface(Modifier.fillMaxSize()) { Screen() } } }
    }

    @Composable
    private fun Screen() {
        val server = remember { BridgeHost.start(this) }
        val version by server.version.collectAsState()
        val tick = remember { mutableLongStateOf(0L) }
        // The pairing window counts down, so the screen refreshes even when nothing happened.
        LaunchedEffect(Unit) { while (true) { delay(1000); tick.longValue++ } }
        @Suppress("UNUSED_EXPRESSION") version; tick.longValue
        Column(Modifier.padding(16.dp).verticalScroll(rememberScrollState())) {
            Text("Agent bridge", fontSize = 22.sp)
            Text("state: ${server.state}")
            Text(server.pairingDisplay(), fontSize = 24.sp, fontFamily = FontFamily.Monospace)
            Text("session: ${server.sessionId()}")
            Button(onClick = { server.on() }) { Text("Turn the bridge ON") }
            Button(onClick = { server.newCode() }) { Text("New pairing code") }
            Button(onClick = { server.revoke("user") }) { Text("Revoke the agent's access") }
            Button(onClick = { server.off() }) { Text("Turn the bridge OFF") }
            // The previous run's crash, if any. A release build has no probe server, so
            // without this a crash on a shipped app is simply unreachable -- which is exactly
            // the wall this hit during Phase 1a.
            val crash = remember(version) {
                runCatching {
                    {{APPLICATION_ID}}.CrashLog.path(this@BridgeActivity)
                        ?.takeIf { it.isFile }?.readText()
                }.getOrNull()
            }
            if (crash != null) {
                Text("last crash", fontSize = 16.sp)
                Text(crash.take(1400), fontSize = 9.sp, fontFamily = FontFamily.Monospace)
            }
            Text("activity", fontSize = 16.sp)
            server.logTail(25).reversed().forEach {
                Text(it, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
            }
        }
    }
}
