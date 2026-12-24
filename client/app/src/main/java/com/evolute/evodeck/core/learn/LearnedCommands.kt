package com.evolute.evodeck.core.learn

import android.content.Context
import android.os.SystemClock
import com.evolute.evodeck.core.InstallId
import com.evolute.evodeck.core.Journal
import com.evolute.evodeck.core.PlatformAdapterClient
import com.evolute.evodeck.core.VehicleGateway
import com.evolute.evodeck.core.climate.ClimateSignals
import com.evolute.evodeck.core.compat.CompatRuntime
import com.evolute.evodeck.core.compat.CompatStore
import com.evolute.evodeck.core.compat.PropTables
import com.evolute.evodeck.core.compat.ReferenceNames
import com.evolute.evodeck.core.compat.WriteGate
import com.evolute.evodeck.core.power.PowerGate
import java.io.File

/**
 * Номер команды для рабочих функций: [CommandResolver] с обстановкой этой машины. Сам ничего не отправляет.
 *
 * Команда не выучена, а прошивка проверенная — отвечает сразу номером из кода: адаптер не спрашиваем. Любая ошибка — тоже номер из
 * кода, то есть поведение до обучения, и пускать ли его, решает [WriteGate]. Звать не с главного потока.
 */
object LearnedCommands {
    private class Cached(val sign: String, val atMs: Long, val ref: CommandRef)

    /** Прошивку и модель машины не перечитываем на каждую команду моста (моргание — раз в 350 мс). */
    private const val FRESH_MS = 5_000L

    /** Идёт «Проверить команду»: остальные команды подождут, иначе проверка увидит чужое изменение. */
    @Volatile var checking = false
    const val CHECKING = "идёт проверка команды в «Обучении действиям», повторите после неё"

    @Volatile private var model: String? = null
    private val cache = HashMap<String, Cached>()
    private val logged = HashMap<String, String>()

    @Synchronized
    fun resolve(ctx: Context, action: String): CommandRef {
        val spec = requireNotNull(WriteAllow.of(action)) { action }
        val app = ctx.applicationContext
        val sign = signature(app.filesDir)
        val now = SystemClock.elapsedRealtime()
        cache[action]?.takeIf { it.sign == sign && now - it.atMs < FRESH_MS }?.let { return it.ref }
        val ref = runCatching {
            val store = CompatStore(app.filesDir)
            val own = store.profile()?.firmware?.let { LearnedStore(app.filesDir).own(it) }.orEmpty()
            if (own[action]?.command == null) CommandRef(spec.refId)
            else env(app).let { e -> CommandResolver.resolve(spec, e, e.firmware?.let { LearnedStore(app.filesDir).own(it) }.orEmpty()) }
        }.getOrElse { CommandRef(spec.refId, why = it.message ?: it.javaClass.simpleName) }
        cache[action] = Cached(sign, now, ref)
        val text = if (ref.learned) "команда $action — выученный номер ${ref.key}" else ref.why?.let { "команда $action — номер из кода ${ref.key}: $it" }
        if (text != null && logged.put(action, text) != text) Journal.line("learn: $text")
        return ref
    }

    /** Есть ли у [action] действующая выученная команда. */
    fun usable(ctx: Context, action: String?): Boolean = action != null && resolve(ctx, action).learned

    /** Управляется ли [action] номером из кода на этой прошивке ([DynamicWritePolicy.staticKnows]). Не с главного потока. */
    fun staticKnows(ctx: Context, action: String): Boolean = runCatching {
        WriteAllow.of(action)?.let { DynamicWritePolicy.staticKnows(it, env(ctx.applicationContext)) } ?: false
    }.getOrDefault(false)

    /** Разрешение слать выученный номер [ref] мосту ПТФ: null — можно. Спрашивается перед каждой командой. */
    fun permit(ctx: Context, action: String, ref: CommandRef): (() -> String?)? =
        if (!ref.learned) null else ({ if (resolve(ctx, action) == ref) null else "выученная команда отозвана или больше не подходит" })

    /** Во что превратить строку статической команды; null — она идёт прежним путём, через [WriteGate]. */
    fun route(ctx: Context, line: String): LearnedRoute? {
        val r = LearnedRoute.of(line) { resolve(ctx, it.action) }
        if (r !is LearnedRoute.Send || r.cmd.off) return r
        return facts(null, null).refusal()?.let { LearnedRoute.Refuse(it) } ?: r
    }

    /** Показания для [CommandFacts]: общий поток, те же, что у карточек. */
    internal fun facts(visible: Boolean?, automation: String?): CommandFacts {
        val v = VehicleGateway.state.value
        return CommandFacts(
            ageMs = v.receivedAtMs?.let { SystemClock.elapsedRealtime() - it }, speedKmh = v.speedKmh, gear = v.gearSelector,
            ready = ClimateSignals.ready(v.raw), screenOn = PowerGate.screenOnFlow.value, visible = visible, automation = automation
        )
    }

    /**
     * Полный привод: уставка водителя там в левой зоне. Показываем её карточке, только когда этой зоной управляет проверенная
     * команда; иначе остаётся «уставка в другой зоне».
     */
    fun refreshZone(ctx: Context) {
        val c = resolve(ctx, "climate.temp").command
        val name = c?.let { CompatStore(ctx.applicationContext.filesDir).names()[it.readKey] }
        ClimateSignals.driverLeft = name != null && ReferenceNames.NAMES.getValue(ClimateSignals.LEFT_ZONE) in PropTables.aliases(name)
    }

    internal fun env(app: Context): DynamicWritePolicy.Env {
        val store = CompatStore(app.filesDir)
        return DynamicWritePolicy.Env(
            firmware = runCatching { CompatRuntime.readFirmware(app) }.getOrNull(), profile = store.profile()?.firmware,
            names = store.names(), access = store.access(),
            // В процессе модель не меняется; не ответил — спросим в другой раз.
            model = model ?: PlatformAdapterClient.get(app, DynamicWritePolicy.MODEL_KEY)?.takeIf { it.isNotBlank() }?.also {
                model = it
                Journal.line("learn: модель машины по штатному адаптеру — ${it.take(40)}")
            },
            gate = WriteGate.refusal(), device = InstallId.get(app.filesDir)
        )
    }

    /** Файлы, от которых зависит ответ: привязку мог изменить и другой процесс. */
    private fun signature(dir: File): String =
        (dir.listFiles { f -> f.name.startsWith(LearnedStore.PREFIX) || f.name == CompatStore.NAMES || f.name == CompatStore.PROFILE || f.name == CompatStore.PROPS })
            .orEmpty().sortedBy { it.name }.joinToString { "${it.name}:${it.length()}:${it.lastModified()}" } + "|${WriteGate.refusal()}"
}
