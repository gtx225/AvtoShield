package ru.avtoshield.vpn.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ru.avtoshield.vpn.ui.theme.*

@Composable
fun NavigationDock(tabs: List<Pair<String,ImageVector>>, current: Int, select: (Int) -> Unit) {
    val haptic = LocalHapticFeedback.current
    Surface(
        modifier = Modifier.navigationBarsPadding().padding(horizontal = 14.dp, vertical = 8.dp),
        shape = CircleShape, color = SurfaceDark, border = BorderStroke(1.dp, BorderDark)
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth().padding(6.dp)) {
            val scale = LocalDensity.current.fontScale
            val wide = maxWidth >= 294.dp && scale < 1.36f
            Row(Modifier.selectableGroup().fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                tabs.forEachIndexed { index, (title, icon) ->
                    val chosen = index == current
                    val weight by animateFloatAsState(if (chosen && wide) 2.7f else 1f, tween(240), label = "tab")
                    val fill by animateColorAsState(if (chosen) Emerald else Color.Transparent, tween(200), label = "background")
                    val tint by animateColorAsState(if (chosen) BgDark else TextSecondary, tween(160), label = "icon")
                    Row(
                        Modifier.weight(weight).heightIn(min = 50.dp).clip(CircleShape).background(fill)
                            .selectable(selected = chosen, role = Role.Tab) {
                                if (!chosen) haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                select(index)
                            },
                        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically
                    ) {
                        val label = wide && chosen && weight > 2.25f
                        Icon(icon, if (label) null else title, Modifier.size(23.dp), tint)
                        if (label) {
                            Spacer(Modifier.width(6.dp))
                            Text(title, color = tint, fontWeight = FontWeight.Bold, fontSize = 13.sp,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}
