package com.evolute.evodeck.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow

/**
 * `collectAsState`, который собирает поток только пока экран STARTED и не чаще [minIntervalMs].
 *
 * Зачем (docs/CPU-LOAD.md): обычный `collectAsState` продолжает собирать поток и
 * рекомпозировать экран, когда Activity в фоне (ON_STOP). На ГУ включён системный
 * AccessibilityService (`com.ts.car.scene.WindowMonitorService`), поэтому каждая
 * рекомпозиция ещё и запускает полный обход дерева семантики Compose. Поток машины
 * (~5 Гц) так держал главный поток EvoDeck на ~14% CPU даже за Яндекс Музыкой.
 *
 * Возврат на экран сразу подставляет текущее [StateFlow.value]; промежуточные значения
 * при троттлинге пропускаются (conflate), последнее всегда доходит.
 */
@Composable
fun <T> StateFlow<T>.collectAsStateWhenStarted(minIntervalMs: Long = 0L): State<T> {
    val flow = this
    val owner = LocalLifecycleOwner.current
    val out = remember(flow) { mutableStateOf(flow.value) }
    LaunchedEffect(flow, owner, minIntervalMs) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            out.value = flow.value
            if (minIntervalMs <= 0L) {
                flow.collect { out.value = it }
            } else {
                // StateFlow сам конфлюирует: пока спим minIntervalMs, промежуточные значения
                // схлопываются, последнее доходит следующим тиком.
                flow.collect {
                    out.value = it
                    delay(minIntervalMs)
                }
            }
        }
    }
    return out
}
