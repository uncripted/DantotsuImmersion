package ani.dantotsu.settings

import androidx.compose.runtime.getValue
import androidx.compose.ui.draw.rotate
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.LinearEasing
import androidx.compose.foundation.layout.offset
import ani.dantotsu.ui.theme.padding
import android.graphics.drawable.Drawable
import android.widget.ImageView
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import ani.dantotsu.R
import ani.dantotsu.immersion.ExtensionHealthResult
import ani.dantotsu.immersion.ExtensionHealthStatus
import ani.dantotsu.ui.components.NetworkImage
import ani.dantotsu.ui.theme.PoppinsFamily

/** An installed-extension row: drag handle, icon, name/version and update / delete / settings actions. */
@Composable
fun InstalledExtensionRow(
    name: String,
    version: String,
    iconUrl: String?,
    iconDrawable: Drawable?,
    showIcon: Boolean,
    hasUpdate: Boolean,
    updating: Boolean,
    onUpdate: () -> Unit,
    onDelete: () -> Unit,
    onSettings: () -> Unit,
    health: ExtensionHealthResult? = null,
    onRetest: (() -> Unit)? = null,
) {
    val tint = MaterialTheme.colorScheme.onBackground
    Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(painterResource(R.drawable.ic_round_equal_24), null, tint = tint, modifier = Modifier.offset(x = (-10).dp).padding(end = 3.dp).size(width = 40.dp, height = 24.dp))
        if (showIcon) {
            if (iconDrawable != null) {
                AndroidView({ ctx -> ImageView(ctx) }, Modifier.padding(end = 9.dp).size(40.dp), update = { it.setImageDrawable(iconDrawable) })
            } else {
                NetworkImage(iconUrl, Modifier.padding(end = 9.dp).size(40.dp))
            }
        } else {
            androidx.compose.foundation.layout.Spacer(Modifier.padding(end = 9.dp).size(40.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(
                name, color = tint, maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = TextStyle(fontFamily = PoppinsFamily, fontWeight = FontWeight.SemiBold, fontSize = 15.sp),
            )
            Text(version, color = tint, style = TextStyle(fontFamily = PoppinsFamily, fontWeight = FontWeight.SemiBold, fontSize = 10.sp))
            if (health != null && health.status != ExtensionHealthStatus.UNTESTED) {
                val (badgeBg, badgeFg, prefix) = when (health.status) {
                    ExtensionHealthStatus.WORKING -> Triple(Color(0x2E2E7D32), Color(0xFF66BB6A), "● Working")
                    ExtensionHealthStatus.CLOUDFLARE -> Triple(Color(0x33F57C00), Color(0xFFFFB74D), "▲ Cloudflare")
                    ExtensionHealthStatus.BROKEN -> Triple(Color(0x33C62828), Color(0xFFEF5350), "✕ Broken")
                    ExtensionHealthStatus.TESTING -> Triple(Color(0x22888888), tint.copy(alpha = 0.75f), "◌ Testing")
                    ExtensionHealthStatus.UNTESTED -> Triple(Color.Transparent, tint, "")
                }
                val label = if (health.status == ExtensionHealthStatus.TESTING) {
                    prefix
                } else {
                    "$prefix · ${health.detail}"
                }
                Text(
                    text = label,
                    color = badgeFg,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = TextStyle(fontFamily = PoppinsFamily, fontWeight = FontWeight.Medium, fontSize = 10.sp),
                    modifier = Modifier
                        .padding(top = 3.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(badgeBg)
                        .let { mod -> if (onRetest != null) mod.clickable { onRetest() } else mod }
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
        }
        if (updating) {
            // spins like the install icon, and takes no more taps until the update ends
            val spin = rememberInfiniteTransition(label = "update")
            val angle by spin.animateFloat(0f, 360f, infiniteRepeatable(tween(1000, easing = LinearEasing), RepeatMode.Restart), label = "spin")
            Icon(painterResource(R.drawable.ic_sync), null, tint = tint, modifier = Modifier.padding(end = 10.dp).rotate(angle))
        } else if (hasUpdate) {
            Icon(painterResource(R.drawable.ic_round_sync_24), null, tint = tint, modifier = Modifier.padding(end = 10.dp).clickable { onUpdate() })
        }
        Icon(painterResource(R.drawable.ic_round_delete_24), null, tint = tint, modifier = Modifier.padding(end = 10.dp).clickable { onDelete() })
        Icon(painterResource(R.drawable.ic_round_dots_vertical_24), null, tint = tint, modifier = Modifier.padding(end = 10.dp).clickable { onSettings() })
    }
}
