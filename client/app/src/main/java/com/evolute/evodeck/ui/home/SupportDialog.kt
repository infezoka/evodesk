package com.evolute.evodeck.ui.home

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.evolute.evodeck.BuildConfig
import com.evolute.evodeck.R
import com.evolute.evodeck.ui.theme.EvoAccent
import com.evolute.evodeck.ui.theme.EvoCard
import com.evolute.evodeck.ui.theme.EvoFg
import com.evolute.evodeck.ui.theme.EvoMuted

/** Текст под QR в диалогах поддержки и «О программе». */
internal const val SUPPORT_TEXT =
    "Разработка и поддержка этого приложения — дело одного человека. " +
        "Ваша поддержка — это сигнал: «Продолжай, это полезно»."

/**
 * Диалог поддержки проекта: QR CloudTips по центру и подпись под ним.
 * Открывается с главного экрана кнопкой в правом верхнем углу.
 */
@Composable
internal fun SupportDialog(onDismiss: () -> Unit) {
    SupportDialogFrame(title = "Поддержать проект", version = null, onDismiss = onDismiss)
}

/**
 * «О программе»: версия приложения и тот же QR поддержки по центру.
 * Открывается из нижней строки левой рельсы («О программе»).
 */
@Composable
internal fun AboutDialog(onDismiss: () -> Unit) {
    SupportDialogFrame(
        title = "О программе",
        version = "EvoDeck · версия ${BuildConfig.VERSION_NAME} (${BuildConfig.CHANNEL})",
        onDismiss = onDismiss
    )
}

@Composable
private fun SupportDialogFrame(title: String, version: String?, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = EvoCard,
        title = {
            Text(title, fontSize = 21.sp, fontWeight = FontWeight.SemiBold, color = EvoFg)
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (version != null) {
                    Text(
                        version,
                        fontSize = 15.sp,
                        color = EvoMuted,
                        textAlign = TextAlign.Center
                    )
                }
                Box(
                    Modifier
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color.White)
                        .padding(8.dp)
                ) {
                    Image(
                        painter = painterResource(R.drawable.cloudtips_qr),
                        contentDescription = "QR-код для поддержки проекта",
                        modifier = Modifier.size(176.dp),
                        contentScale = ContentScale.Fit
                    )
                }
                Text(
                    SUPPORT_TEXT,
                    fontSize = 14.sp,
                    lineHeight = 19.sp,
                    color = EvoFg,
                    textAlign = TextAlign.Center
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Закрыть", color = EvoAccent, fontSize = 16.sp)
            }
        }
    )
}
