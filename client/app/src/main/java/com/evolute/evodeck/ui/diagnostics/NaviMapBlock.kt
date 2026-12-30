package com.evolute.evodeck.ui.diagnostics

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.evolute.evodeck.core.navi.car.NaviMapProbe
import com.evolute.evodeck.ui.theme.EvoAccent
import com.evolute.evodeck.ui.theme.EvoCard
import com.evolute.evodeck.ui.theme.EvoFg
import com.evolute.evodeck.ui.theme.EvoLine
import com.evolute.evodeck.ui.theme.EvoMuted
import com.evolute.evodeck.ui.theme.EvoOk
import com.evolute.evodeck.ui.theme.EvoWarn

/** Проверка: отдаст ли Навигатор карту и манёвры EvoDeck. Приборку не трогает (docs/CLUSTER-MINIMAP.md). */
@Composable
internal fun NaviMapBlock() {
    val ctx = LocalContext.current
    val s by NaviMapProbe.state.collectAsState()
    DisposableEffect(Unit) { onDispose { NaviMapProbe.cancel() } }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(EvoCard.copy(alpha = 0.92f))
            .border(1.dp, EvoLine, RoundedCornerShape(18.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text("Карта для приборки", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = EvoFg)
        Text(
            "Проверка, отдаст ли Яндекс Навигатор большую карту и манёвры самому EvoDeck. Стоя на месте, откройте Навигатор, " +
                "постройте маршрут, вернитесь сюда и нажмите кнопку. Идёт до минуты. Приборка не меняется, карта появится здесь.",
            fontSize = 13.sp, color = EvoMuted
        )
        s.error?.let { Text(it, fontSize = 13.sp, color = EvoWarn) }
        if (s.running) Text(s.line.orEmpty(), fontSize = 14.sp, color = EvoAccent)
        s.report?.let { r ->
            Text(r.verdict, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = if (r.gotMap) EvoOk else EvoWarn)
            r.tripLine(withRoad = true)?.let { Text(it, fontSize = 13.sp, color = EvoFg) }
            s.frame?.let {
                Image(
                    it.asImageBitmap(), "Кадр карты от Навигатора", contentScale = ContentScale.Fit,
                    modifier = Modifier.size(580.dp, 400.dp).clip(RoundedCornerShape(14.dp)).border(1.dp, EvoLine, RoundedCornerShape(14.dp))
                )
            }
            Text(
                "Навигатор ${r.navigator ?: "—"} · API ${r.api ?: "—"} · кадров ${r.frames}. Итог без улиц и картинки — в пакете логов.",
                fontSize = 12.sp, color = EvoMuted, fontFamily = FontFamily.Monospace
            )
        }
        if (s.running) LabButton("Прервать") { NaviMapProbe.cancel() }
        else LabButton(if (s.report == null) "Проверить карту для приборки" else "Проверить ещё раз", primary = s.report == null) { NaviMapProbe.start(ctx) }
    }
}
