package ru.avtoshield.vpn.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.withTransform
import ru.avtoshield.vpn.ui.theme.Emerald
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

@Composable
fun GuardianHelp(topic: String, hint: String, hat: Boolean) {
    var showHelp by remember { mutableStateOf(false) }

    Canvas(
        modifier = Modifier
            .size(48.dp)
            .semantics {
                contentDescription = "Помощь: $topic"
                role = Role.Button
            }
            .clickable { showHelp = true }
    ) {
        val unit = size.minDimension / 228f
        withTransform({
            translate(center.x, center.y + if (hat) 18f * unit else 0f)
            scale(unit, unit, Offset.Zero)
        }) {
            drawCircle(Emerald, 75f, Offset.Zero, style = Stroke(7f))
            for (x in listOf(-23f, 23f)) {
                drawLine(Emerald, Offset(x, -10f), Offset(x, 10f), 16f, StrokeCap.Round)
            }
            if (hat) winterHat(0f, 0f)
        }
    }

    if (showHelp) {
        AlertDialog(
            onDismissRequest = { showHelp = false },
            title = { Text(topic) },
            text = { Text(hint) },
            confirmButton = {
                TextButton(onClick = { showHelp = false }) { Text("Понятно") }
            }
        )
    }
}
