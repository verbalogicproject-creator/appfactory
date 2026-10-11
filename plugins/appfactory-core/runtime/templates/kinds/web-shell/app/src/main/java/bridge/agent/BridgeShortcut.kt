package {{APPLICATION_ID}}.bridge.agent

import android.content.Context
import android.content.Intent
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import {{APPLICATION_ID}}.R

/**
 * Publishes the "Agent bridge" launcher shortcut (long-press the app icon).
 *
 * Built in code, not res/xml/shortcuts.xml, because a static shortcut has to name its target
 * package as a literal string -- and the debug variant's applicationId carries a `.debug`
 * suffix. The literal therefore pointed at the RELEASE package: on a phone with both
 * installed, the debug app's shortcut opened (or tried to open) the other app's private
 * screen, which the system refuses. The symptom was "app isn't installed" from the launcher
 * and a crash dialog, neither of which names the real cause. Observed on the device,
 * 2026-09-17.
 *
 * An explicit Intent built from THIS context can only ever name this variant.
 */
object BridgeShortcut {
    private const val ID = "agent_bridge"

    fun publish(context: Context) {
        val intent = Intent(context, BridgeActivity::class.java).setAction(Intent.ACTION_VIEW)
        val shortcut = ShortcutInfoCompat.Builder(context, ID)
            .setShortLabel(context.getString(R.string.bridge_shortcut))
            .setLongLabel(context.getString(R.string.bridge_shortcut))
            .setIcon(IconCompat.createWithResource(context, R.mipmap.ic_launcher))
            .setIntent(intent)
            .build()
        runCatching { ShortcutManagerCompat.pushDynamicShortcut(context, shortcut) }
    }
}
