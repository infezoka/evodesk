package com.evolute.evodeck.ui.diagnostics

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.evolute.evodeck.core.RpmCapture
import com.evolute.evodeck.core.compat.WriteGate
import com.evolute.evodeck.core.learn.CommandCheck
import com.evolute.evodeck.core.learn.CommandPlan
import com.evolute.evodeck.core.learn.CommandSource
import com.evolute.evodeck.core.learn.LearnAction
import com.evolute.evodeck.core.learn.LearnedBinding
import com.evolute.evodeck.core.learn.LearnedCommands
import com.evolute.evodeck.core.learn.WriteExplain
import com.evolute.evodeck.core.learn.WriteKind
import com.evolute.evodeck.core.learn.WriteRules
import com.evolute.evodeck.ui.theme.EvoAccent
import com.evolute.evodeck.ui.theme.EvoAccentSoft
import com.evolute.evodeck.ui.theme.EvoCard2
import com.evolute.evodeck.ui.theme.EvoFg
import com.evolute.evodeck.ui.theme.EvoLine
import com.evolute.evodeck.ui.theme.EvoMuted
import com.evolute.evodeck.ui.theme.EvoOk
import com.evolute.evodeck.ui.theme.EvoWarn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Строка о команде под проверенным чтением. Проверка чтения командой не считается. */
@Composable
internal fun CommandBlock(action: LearnAction, own: LearnedBinding?, check: CommandCheck.State) {
    if (own == null || !WriteRules.readReady(own)) return
    WriteExplain.readOnly(action, WriteGate.refusal())?.let {
        Text(it, fontSize = 14.sp, color = EvoWarn)
        return
    }
    val ctx = LocalContext.current
    val c = own.command
    val fromCode by produceState(false, action.id) { value = withContext(Dispatchers.IO) { LearnedCommands.staticKnows(ctx, action.id) } }
    Text(
        if (c == null) WriteExplain.needCheck(fromCode)
        else "Команда проверена записью: ${c.key} ${c.name}" + if (c.fromTable) " (номер из кода подтверждён)" else " (выучена на этой машине)",
        fontSize = 14.sp, color = if (c == null) EvoWarn else EvoOk
    )
    if (check.action == action.id) {
        check.error?.let { Text(it, fontSize = 14.sp, color = EvoWarn) }
        check.saved?.let { Text(it, fontSize = 14.sp, color = EvoOk) }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        LearnButton(if (c == null) "Проверить команду" else "Проверить команду заново") { CommandCheck.prepare(ctx, action) }
        if (c != null) LearnButton("Отозвать команду") { CommandCheck.revoke(ctx, action) }
    }
}

/** Отдельный шаг записи: что уйдёт в машину и кнопка. До нажатия ничего не отправляется. */
@Composable
internal fun CommandAsk(action: LearnAction, check: CommandCheck.State) {
    val ctx = LocalContext.current
    when (check.stage) {
        CommandCheck.Stage.PREPARE -> Text("Проверяю, можно ли отправлять команду…", fontSize = 17.sp, color = EvoFg)
        CommandCheck.Stage.RUN -> {
            Text("Проверяю команду", fontSize = 17.sp, color = EvoFg)
            Text(
                "До двух минут. Функция пройдёт все положения и вернётся в исходное. Ничего не нажимайте и не закрывайте экран: иначе EvoDeck " +
                    "сразу вернёт исходное состояние и остановит проверку.",
                fontSize = 14.sp, color = EvoWarn
            )
        }
        CommandCheck.Stage.ASK -> {
            var chosen by remember(check.plans) { mutableStateOf<CommandPlan?>(null) }
            Text("EvoDeck отправит команду машине", fontSize = 17.sp, color = EvoWarn)
            Text(
                "Это настоящая запись, а не чтение. Машина должна стоять в P с включённым зажиганием, рядом никого. EvoDeck пройдёт положения, " +
                    "после каждого сверит сигнал, проверит, что не изменилось ничего постороннего, и вернёт всё как было.",
                fontSize = 14.sp, color = EvoFg
            )
            check.plans.first().spec.note.takeIf { it.isNotEmpty() }?.let { Text(it, fontSize = 14.sp, color = EvoMuted) }
            Text(if (check.plans.size == 1) "Команда:" else "Подходит несколько свойств, верное — не больше одного. Выберите:", fontSize = 14.sp, color = EvoMuted)
            check.plans.forEach { p ->
                val on = p == chosen
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(if (on) EvoAccentSoft else EvoCard2)
                        .border(1.dp, if (on) EvoAccent else EvoLine, RoundedCornerShape(12.dp))
                        .clickable { chosen = p }
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(p.name, fontSize = 15.sp, color = EvoFg)
                    Text(
                        "${p.key}${p.down?.let { "/$it" } ?: ""} · ${p.type} · access=${p.access} (только запись)\n" +
                            "уйдёт: ${sends(p)}\n" +
                            "чтение: ${p.readKey} ${p.readName ?: ""} ${(listOf(p.walk.back) + p.walk.steps + p.walk.back).joinToString(" → ") { RpmCapture.fmt(it.read) }}",
                        fontSize = 11.sp, color = EvoMuted, fontFamily = FontFamily.Monospace
                    )
                    Text(
                        p.source.label,
                        fontSize = 12.sp, color = if (p.source == CommandSource.STATIC || p.source == CommandSource.NAME) EvoOk else EvoWarn
                    )
                }
            }
            chosen?.let { p -> LearnButton("Отправить команду: ${action.title}", primary = true) { CommandCheck.run(ctx, p) } }
        }
        CommandCheck.Stage.IDLE -> Unit
    }
    LearnButton(if (check.stage == CommandCheck.Stage.RUN) "Остановить и вернуть как было" else "Не отправлять") { CommandCheck.cancel() }
}

/** Что именно уйдёт в машину, по порядку. */
private fun sends(p: CommandPlan): String = when (p.spec.kind) {
    WriteKind.KEY -> "нажатие, затем второе нажатие — вернуть"
    WriteKind.STEPS -> "${p.walk.steps.size} нажатий «больше», затем столько же «меньше»"
    else -> p.walk.steps.joinToString(", ") { "${RpmCapture.fmt(it.send)} («${it.label}»)" } + ", затем ${RpmCapture.fmt(p.walk.back.send)} — исходное"
}
