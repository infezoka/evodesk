from __future__ import annotations

from typing import Any

from homeassistant.components.cover import (
    CoverDeviceClass,
    CoverEntity,
    CoverEntityFeature,
)
from homeassistant.config_entries import ConfigEntry
from homeassistant.core import HomeAssistant
from homeassistant.exceptions import HomeAssistantError
from homeassistant.helpers.device_registry import DeviceInfo
from homeassistant.helpers.entity_platform import AddEntitiesCallback
from homeassistant.helpers.restore_state import RestoreEntity

from .api import EvoDeckClient, EvoDeckError
from .const import (
    CONF_ALLOW_OPEN,
    CONF_PARKED_ENTITY,
    COVERS,
    DOMAIN,
)


async def async_setup_entry(
    hass: HomeAssistant,
    entry: ConfigEntry,
    async_add_entities: AddEntitiesCallback,
) -> None:
    client: EvoDeckClient = hass.data[DOMAIN][entry.entry_id]
    async_add_entities(
        EvoDeckCover(client, entry, key, spec)
        for key, spec in COVERS.items()
    )


class EvoDeckCover(RestoreEntity, CoverEntity):
    _attr_has_entity_name = True
    _attr_should_poll = False
    # Состояние предполагаемое: /v1/voice/state не опрашивается, окно могли открыть вручную.
    _attr_assumed_state = True

    def __init__(
        self,
        client: EvoDeckClient,
        entry: ConfigEntry,
        key: str,
        spec: dict[str, Any],
    ) -> None:
        self._client = client
        self._entry = entry
        self._open_command = spec["open"]
        self._close_command = spec["close"]
        self._attr_name = spec["name"]
        self._attr_unique_id = f"{entry.data['site_id']}_{key}"
        self._attr_device_class = CoverDeviceClass(spec["device_class"])
        self._attr_supported_features = (
            CoverEntityFeature.OPEN
            | CoverEntityFeature.CLOSE
            | CoverEntityFeature.STOP
        )
        self._attr_device_info = DeviceInfo(
            identifiers={(DOMAIN, entry.data["site_id"])},
            name=f"EvoDeck {entry.data['site_id']}",
            manufacturer="EvoDeck",
            model="Voice Bridge",
        )
        self._attr_is_closed = True

    async def async_added_to_hass(self) -> None:
        await super().async_added_to_hass()
        last = await self.async_get_last_state()
        # unavailable/unknown не значит «открыто»: восстанавливаем только явное состояние.
        if last is not None and last.state in ("open", "closed"):
            self._attr_is_closed = last.state == "closed"

    def _option(self, key: str, default: Any = None) -> Any:
        return self._entry.options.get(key, self._entry.data.get(key, default))

    async def _parked_ok(self) -> bool:
        entity_id = str(self._option(CONF_PARKED_ENTITY, "") or "").strip()
        if not entity_id:
            return True
        state = self.hass.states.get(entity_id)
        return state is not None and state.state == "on"

    async def async_open_cover(self, **kwargs: Any) -> None:
        if not bool(self._option(CONF_ALLOW_OPEN, False)):
            raise HomeAssistantError(
                "Открытие выключено в настройках интеграции EvoDeck Voice"
            )
        if not await self._parked_ok():
            raise HomeAssistantError(
                "Машина не на паркинге: откройте окно/люк вручную или включите parked-сущность"
            )
        try:
            await self._client.command(self._open_command, confirm=True)
        except EvoDeckError as err:
            raise HomeAssistantError(str(err)) from err
        self._attr_is_closed = False
        self.async_write_ha_state()

    async def async_close_cover(self, **kwargs: Any) -> None:
        try:
            await self._client.command(self._close_command)
        except EvoDeckError as err:
            raise HomeAssistantError(str(err)) from err
        self._attr_is_closed = True
        self.async_write_ha_state()

    async def async_stop_cover(self, **kwargs: Any) -> None:
        await self.async_close_cover()
