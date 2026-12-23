package ru.avtoshield.vpn.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import ru.avtoshield.vpn.ui.theme.*
import kotlin.math.sin

@Composable
fun GuardianHelp(topic: String, hint: String, hat: Boolean) {
    var speaking by remember { mutableStateOf(false) }
    BackHandler(enabled = speaking) { speaking = false }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(topic, Modifier.weight(1f), fontSize = 22.sp, fontWeight = FontWeight.Bold, color = TextPrimary)
        LittleGuardian(hat, speaking) { speaking = !speaking }
    }
    AnimatedVisibility(
        visible = speaking,
        enter = expandVertically(tween(280), expandFrom = Alignment.Top) +
            fadeIn(tween(220)) + slideInVertically(tween(280)) { -it / 5 },
        exit = shrinkVertically(tween(200), shrinkTowards = Alignment.Top) + fadeOut(tween(150))
    ) {
        Column(Modifier.fillMaxWidth().padding(bottom = 8.dp), horizontalAlignment = Alignment.End) {
            Canvas(Modifier.padding(end = 15.dp).size(18.dp, 9.dp)) {
                drawPath(Path().apply {
                    moveTo(0f, size.height + 1f)
                    lineTo(size.width * .58f, 0f)
                    lineTo(size.width, size.height + 1f)
                    close()
                }, EmeraldSoft)
            }
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp))
                    .drawBehind { drawRect(EmeraldSoft) }
                    .clickable(role = Role.Button, onClickLabel = "Скрыть подсказку") { speaking = false }
                    .padding(start = 16.dp, end = 12.dp, top = 12.dp, bottom = 12.dp)
            ) {
                AnimatedContent(hint, Modifier.weight(1f), label = "hint") { message ->
                    Text(message, Modifier.heightIn(max = 144.dp).verticalScroll(rememberScrollState())
                        .semantics { liveRegion = LiveRegionMode.Polite },
                        color = TextPrimary, fontSize = 14.sp, lineHeight = 20.sp)
                }
                Spacer(Modifier.width(10.dp))
                Icon(Icons.Rounded.Close, null, Modifier.size(20.dp), tint = Emerald)
            }
        }
    }
}

@Composable
private fun LittleGuardian(hat: Boolean, speaking: Boolean, toggle: () -> Unit) {
    val owner = LocalLifecycleOwner.current
    val phase = remember { mutableFloatStateOf(0f) }
    val energy = animateFloatAsState(if (speaking) 1f else 0f, tween(240), label = "attention")
    LaunchedEffect(owner, speaking) {
        if (speaking) owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val start = withFrameNanos { it }
            while (true) {
                withFrameNanos { phase.floatValue = (it - start) / 1e9f }
                delay(22)
            }
        }
    }
    Canvas(Modifier.size(48.dp).semantics {
        contentDescription = if (speaking) "Скрыть подсказку" else "Спросить Щита"
    }.clickable(role = Role.Button, onClick = toggle).graphicsLayer {
        rotationZ = 8f * sin(phase.floatValue * 3.8f) * energy.value
        translationY = -2.dp.toPx() * sin(phase.floatValue * 5f) * energy.value
    }) {
        val unit = size.minDimension / 228f
        val t = phase.floatValue
        val look = energy.value
        val blink = (1f - kotlin.math.abs(t % 3.2f - .62f) * 8f).coerceAtLeast(0f) * look
        withTransform({
            translate(center.x, center.y + if (hat) 18f * unit else 0f)
            scale(unit, unit, Offset.Zero)
        }) {
            drawCircle(Emerald.copy(alpha = .14f * look), 86f, Offset.Zero)
            drawCircle(Emerald, 75f, Offset.Zero, style = Stroke(7f))
            for (x in listOf(-23f, 23f)) {
                val eye = Offset(x - 6f * look, 8f * look)
                val half = Offset(0f, 10f * (1f - blink))
                drawLine(Emerald, eye - half, eye + half, 16f, StrokeCap.Round)
            }
            if (hat) winterHat(0f, t)
        }
    }
}
