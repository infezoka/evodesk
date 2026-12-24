package com.evolute.evodeck.ui.diagnostics

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.evolute.evodeck.core.charge.ChargeState
import com.evolute.evodeck.ui.theme.EvoCard
import com.evolute.evodeck.ui.theme.EvoFg
import com.evolute.evodeck.ui.theme.EvoLine
import com.evolute.evodeck.ui.theme.EvoMuted

/** Зарядка: только показ того, что прислала машина (docs/CHARGE-SYSTEM.md). */
@Composable
internal fun ChargeBlock(state: ChargeState) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(EvoCard.copy(alpha = 0.92f))
            .border(1.dp, EvoLine, RoundedCornerShape(18.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Text("Зарядка", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = EvoFg)
        state.rows().forEach { (title, value) ->
            Row {
                Text(title, fontSize = 13.sp, color = EvoMuted, modifier = Modifier.weight(1f))
                Text(value, fontSize = 13.sp, color = EvoFg)
            }
        }
        Text(
            "Только показ: зарядкой EvoDeck не управляет. Об ошибках и крышке порта предупреждает сама машина. " +
                "«Из розетки» — напряжение на ток, «в батарею» меньше: часть уходит на обогрев и потери.",
            fontSize = 12.sp, color = EvoMuted
        )
    }
}
