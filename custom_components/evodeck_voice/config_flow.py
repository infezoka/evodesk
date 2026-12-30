from __future__ import annotations

from typing import Any

import voluptuous as vol

from homeassistant import config_entries
from homeassistant.core import callback
from homeassistant.helpers.aiohttp_client import async_get_clientsession

from .api import EvoDeckClient, EvoDeckError
from .const import (
    CONF_ALLOW_OPEN,
    CONF_BASE_URL,
    CONF_HA_TOKEN,
    CONF_PARKED_ENTITY,
    CONF_SITE_ID,
    DEFAULT_BASE_URL,
    DOMAIN,
)


class EvoDeckConfigFlow(config_entries.ConfigFlow, domain=DOMAIN):
    VERSION = 1

    async def async_step_user(
        self, user_input: dict[str, Any] | None = None
    ):
        errors: dict[str, str] = {}
        if user_input is not None:
            user_input = dict(user_input)
            user_input[CONF_SITE_ID] = str(user_input.get(CONF_SITE_ID, "")).strip()
            user_input[CONF_HA_TOKEN] = str(user_input.get(CONF_HA_TOKEN, "")).strip()
            user_input[CONF_BASE_URL] = str(user_input.get(CONF_BASE_URL, "")).strip()
            client = EvoDeckClient(
                async_get_clientsession(self.hass),
                user_input[CONF_BASE_URL],
                user_input[CONF_SITE_ID],
                user_input[CONF_HA_TOKEN],
            )
            try:
                await client.validate()
            except EvoDeckError:
                errors["base"] = "cannot_connect"
            else:
                await self.async_set_unique_id(user_input[CONF_SITE_ID])
                self._abort_if_unique_id_configured()
                return self.async_create_entry(
                    title=f"EvoDeck {user_input[CONF_SITE_ID]}",
                    data=user_input,
                )

        schema = vol.Schema(
            {
                vol.Required(CONF_BASE_URL, default=DEFAULT_BASE_URL): str,
                vol.Required(CONF_SITE_ID): str,
                vol.Required(CONF_HA_TOKEN): str,
                vol.Optional(CONF_ALLOW_OPEN, default=False): bool,
                vol.Optional(CONF_PARKED_ENTITY, default=""): str,
            }
        )
        return self.async_show_form(
            step_id="user",
            data_schema=schema,
            errors=errors,
        )

    @staticmethod
    @callback
    def async_get_options_flow(config_entry):
        return EvoDeckOptionsFlow()


class EvoDeckOptionsFlow(config_entries.OptionsFlow):
    async def async_step_init(
        self, user_input: dict[str, Any] | None = None
    ):
        if user_input is not None:
            data = dict(user_input)
            data[CONF_ALLOW_OPEN] = bool(data.get(CONF_ALLOW_OPEN, False))
            # Очищенное поле HA может не прислать: пустая строка должна снимать parked-сущность.
            data[CONF_PARKED_ENTITY] = str(data.get(CONF_PARKED_ENTITY, "") or "").strip()
            return self.async_create_entry(title="", data=data)

        entry = self.hass.config_entries.async_get_entry(self.handler)
        current = {**(entry.data if entry else {}), **(entry.options if entry else {})}
        schema = vol.Schema(
            {
                vol.Optional(
                    CONF_ALLOW_OPEN,
                    default=bool(current.get(CONF_ALLOW_OPEN, False)),
                ): bool,
                vol.Optional(
                    CONF_PARKED_ENTITY,
                    description={
                        "suggested_value": str(current.get(CONF_PARKED_ENTITY, "") or "")
                    },
                ): str,
            }
        )
        return self.async_show_form(step_id="init", data_schema=schema)
