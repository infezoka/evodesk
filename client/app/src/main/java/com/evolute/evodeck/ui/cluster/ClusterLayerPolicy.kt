package com.evolute.evodeck.ui.cluster

/**
 * Состояние слоя приборки без Android: вынесено из [ClusterOverlayService],
 * чтобы проверить на JVM два случая, которые ломались на машине.
 *
 * 1. Раскладка «только медиа»: у неё нет окон обычных виджетов (`views` пуст),
 *    `views.isEmpty()` нельзя считать признаком «слой не показан», иначе повторный
 *    `start` заново вызывает `show()`, `bindService()` и `watchDisplay()/watchAppOps()`
 *    и плодит слушателей.
 * 2. Повторный `onStartCommand` без reload — это не новый слой, а «уже работаю».
 */
object ClusterLayerPolicy {

    /** Что делать с очередным `onStartCommand`. */
    enum class Action {
        /** Слоя нет — строим заново. */
        SHOW,

        /** Слой есть и просят новую раскладку — пересоздаём окна на месте. */
        RELOAD,

        /** Слой уже показан — ничего не трогаем (без повторных слушателей). */
        ALREADY
    }

    /** Слой уже показан: есть хотя бы одно окно виджета. */
    fun shown(viewCount: Int): Boolean = viewCount > 0

    /** Действие по повторному запуску: [showing] — см. [shown], [reload] — extra RELOAD. */
    fun onStart(showing: Boolean, reload: Boolean): Action = when {
        !showing -> Action.SHOW
        reload -> Action.RELOAD
        else -> Action.ALREADY
    }

    /**
     * [ClusterSafety.begin] вызывается один раз на жизнь сервиса: каждый повтор
     * `startLayer` после ещё не готового дисплея — не падение и не должен
     * увеличивать счётчик аварий.
     */
    fun shouldBeginSafety(alreadyBegan: Boolean): Boolean = !alreadyBegan

    /** Повторов после первой попытки, если сторож не привязался вовремя. */
    const val GUARD_RETRIES = 2

    /**
     * Сторож не привязался: [tries] — сколько попыток подряд уже не удалось, с этой. true — снять окна и поднять слой заново,
     * false — закрыть слой. При загрузке ГУ процесс сторожа стартует долго, а закрытый слой сам не вернётся.
     */
    fun retryGuard(tries: Int): Boolean = tries <= GUARD_RETRIES

    /**
     * Идёт вызов: MODE_RINGTONE (1, входящий звонит), MODE_IN_CALL (2),
     * MODE_IN_COMMUNICATION (3) из `AudioManager`.
     */
    fun inCall(audioMode: Int): Boolean = audioMode in 1..3

    /** Закрашивать ли STOCK_CALL фоном: на вызове там штатный экран звонка. */
    fun coverCallZone(inCall: Boolean): Boolean = !inCall

    /**
     * Результат установки слоя. Медиа-слой считается работой, даже если обычных
     * окон ноль: в раскладке «только медиа» это единственное, что видно.
     */
    fun afterShow(addedViews: Int): Boolean = addedViews > 0
}
