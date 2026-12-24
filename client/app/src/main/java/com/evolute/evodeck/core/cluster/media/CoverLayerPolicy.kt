package com.evolute.evodeck.core.cluster.media

import com.evolute.evodeck.layout.Zone
import com.evolute.evodeck.ui.cluster.ClusterLayoutStore
import com.evolute.evodeck.ui.cluster.ClusterWidget

/**
 * Какие виджеты показывает слой приборки. Чистые функции, тесты без Android.
 *
 * С 1.82 карточка EvoDeck `MEDIA` отключена: обложку/трек рисует штатная
 * `com.seres.media.listen` через нативный хук (`evo-coverhook64.so`, source 90),
 * переключатель «Обложка трека на приборке» — в редакторе приборки. Виджет
 * `MEDIA` из старых раскладок в слой не попадает; параметры сохранены для
 * совместимости вызовов.
 */
object CoverLayerPolicy {

    /** Запасные зоны для MEDIA, если в раскладке его нет: штатная, над ней, сверху слева. */
    val CANDIDATE_RECTS: List<Zone> = listOf(
        ClusterLayoutStore.MEDIA_RECT,
        Zone(16, 312, 384, 392),
        Zone(16, 8, 384, 88)
    )

    fun layerWidgets(layout: List<ClusterWidget>, coverOn: Boolean, mediaOnly: Boolean): List<ClusterWidget> {
        // Карточка EvoDeck на приборке отключена: обложку/трек показывает
        // штатная com.seres.media.listen через нативный хук (тумблер в редакторе
        // приборки). Виджет MEDIA из старых раскладок не показываем.
        return layout.filter { it.kind != ClusterWidget.Kind.MEDIA }
    }

    /** Только карточки MEDIA (включённые); если в раскладке их нет — одна в свободной зоне. */
    fun mediaWidgets(layout: List<ClusterWidget>): List<ClusterWidget> {
        val media = layout.filter { it.kind == ClusterWidget.Kind.MEDIA }.map { it.copy(enabled = true) }
        if (media.isNotEmpty()) return media
        // В режиме «только обложка» других окон нет — пересечения не важны, берём штатную зону.
        return listOf(newMedia(layout, ClusterLayoutStore.MEDIA_RECT))
    }

    /** Раскладка, где MEDIA есть и включён. Остальные виджеты не трогаются. */
    fun withCover(layout: List<ClusterWidget>): List<ClusterWidget> {
        if (layout.any { it.kind == ClusterWidget.Kind.MEDIA }) {
            return layout.map { if (it.kind == ClusterWidget.Kind.MEDIA && !it.enabled) it.copy(enabled = true) else it }
        }
        val shown = layout.filter { it.enabled }
        val rect = CANDIDATE_RECTS.firstOrNull { r -> shown.none { it.rect.intersects(r) } }
            ?: ClusterLayoutStore.MEDIA_RECT
        return layout + newMedia(layout, rect)
    }

    private fun newMedia(layout: List<ClusterWidget>, rect: Zone): ClusterWidget {
        val id = if (layout.none { it.id == "media" }) "media" else "media-cover"
        return ClusterWidget(id, ClusterWidget.Kind.MEDIA, rect)
    }
}
