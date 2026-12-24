package com.evolute.evodeck.scenario

/**
 * Поиск циклов между правилами.
 *
 * Ребро A → B, если A пишет сигнал (SetSignal), на который есть триггер у B
 * (Change/Threshold). Правило, пишущее сигнал  триггера, — цикл длины 1.
 * Учитываются все правила, включая выключенные: включение не должно создавать петлю.
 */
object CycleDetector {

    /** Граф: id правила → id правил, которые оно может запустить. */
    fun graph(rules: List<Rule>): Map<String, Set<String>> {
        // Сигналы сравниваются в каноническом виде (ключ каталога): правило могло писать
        // `0x2140045a`, а триггер другого — `doorLock`; раньше такой цикл не находился.
        val bySignal = HashMap<String, MutableSet<String>>()
        rules.forEach { r ->
            r.triggers.mapNotNull { it.signalKey }.forEach { bySignal.getOrPut(canon(it)) { LinkedHashSet() } += r.id }
        }
        return rules.associate { r ->
            // Записи — SetSignal и записывающие функции каталога (как у LoopGuard).
            r.id to LoopGuard.writes(r).map(::canon).toSet()
                .flatMap { bySignal[it].orEmpty() }
                .toCollection(LinkedHashSet())
        }
    }

    /** Канонический вид сигнала: ключ каталога или propId в нижнем регистре. */
    private fun canon(token: String): String =
        (SignalCatalog.byKey(token) ?: SignalCatalog.byId(token))?.key ?: token.trim().lowercase()

    /** Отсортированный список id правил, входящих хотя бы в один цикл. */
    fun findCycles(rules: List<Rule>): List<String> {
        val g = graph(rules)
        return Tarjan(g).run()
            .filter { scc -> scc.size > 1 || g[scc[0]].orEmpty().contains(scc[0]) }
            .flatten()
            .sorted()
    }

    /** Алгоритм Тарьяна для компонент сильной связности (итеративно, без рекурсии). */
    private class Tarjan(private val g: Map<String, Set<String>>) {
        private val index = HashMap<String, Int>()
        private val low = HashMap<String, Int>()
        private val onStack = HashSet<String>()
        private val stack = ArrayDeque<String>()
        private val out = ArrayList<List<String>>()
        private var counter = 0

        fun run(): List<List<String>> {
            g.keys.forEach { if (it !in index) visit(it) }
            return out
        }

        private fun visit(root: String) {
            val work = ArrayDeque<Pair<String, Iterator<String>>>()
            enter(root); work.addLast(root to g[root].orEmpty().iterator())
            while (work.isNotEmpty()) {
                val (v, it) = work.last()
                if (it.hasNext()) {
                    val w = it.next()
                    if (w !in index) {
                        enter(w); work.addLast(w to g[w].orEmpty().iterator())
                    } else if (w in onStack) {
                        low[v] = minOf(low.getValue(v), index.getValue(w))
                    }
                    continue
                }
                work.removeLast()
                work.lastOrNull()?.let { (p, _) -> low[p] = minOf(low.getValue(p), low.getValue(v)) }
                if (low[v] == index[v]) {
                    val scc = ArrayList<String>()
                    do {
                        val w = stack.removeLast(); onStack -= w; scc += w
                    } while (w != v)
                    out += scc
                }
            }
        }

        private fun enter(v: String) {
            index[v] = counter; low[v] = counter; counter++
            stack.addLast(v); onStack += v
        }
    }
}
