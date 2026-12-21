package ru.avtoshield.vpn.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun PairingCode(text: String, close: () -> Unit) {
    val matrix by produceState<com.google.zxing.common.BitMatrix?>(null, text) {
        value = withContext(Dispatchers.Default) { QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0) }
    }
    AlertDialog(
        onDismissRequest = close,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text("На втором телефоне откройте WireGuard и выберите «Сканировать QR-код»",
            style = MaterialTheme.typography.titleMedium) },
        text = {
            matrix?.let { code ->
                Canvas(Modifier.fillMaxWidth().aspectRatio(1f)) {
                    drawRect(Color.White)
                    val block = (size.width / code.width).toInt().coerceAtLeast(1).toFloat()
                    val margin = (size.width - block * code.width) / 2
                    for (y in 0 until code.height) for (x in 0 until code.width) {
                        if (code[x,y]) drawRect(Color.Black, Offset(margin + x*block, margin + y*block), Size(block,block))
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = close) { Text("Закрыть") } }
    )
}
