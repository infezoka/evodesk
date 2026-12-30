package com.evolute.evodeck.ui.cluster

import com.evolute.evodeck.core.VehicleGateway

/**
 * Карточка тормоза по потоку VehicleGateway (основной процесс): те же состояние, строки
 * и порог рекуперации, что в :cluster (ClusterOverlayService), иначе превью и приборка
 * показывали бы разное.
 */
fun brakeLampCard(v: VehicleGateway.State, featureNote: String?): BrakeCaption.Card =
    BrakeCaption.of(
        fresh = v.ts > 0L, brake = v.brakePedal, powerKw = v.battKw, regen = v.regen, featureNote = featureNote,
        standing = VehicleGateway.standing(v.speedKmh)
    )

/** Состояние индикатора из потока VehicleGateway (основной процесс). */
fun brakeLampState(v: VehicleGateway.State): BrakeLampState = brakeLampCard(v, null).state
