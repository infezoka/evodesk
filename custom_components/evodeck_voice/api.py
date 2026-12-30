from __future__ import annotations

import asyncio
import json
from typing import Any

import aiohttp


class EvoDeckError(Exception):
    """Relay rejected a command or is unreachable."""


class EvoDeckClient:
    def __init__(
        self,
        session: aiohttp.ClientSession,
        base_url: str,
        site_id: str,
        ha_token: str,
    ) -> None:
        self._session = session
        self._base = base_url.rstrip("/")
        self.site_id = site_id
        self._token = ha_token

    async def command(
        self,
        command: str,
        *,
        confirm: bool = False,
        timeout: int = 8,
    ) -> dict[str, Any]:
        url = f"{self._base}/v1/voice/command"
        payload = {
            "command": command,
            "confirm": confirm,
            "timeout": timeout,
        }
        try:
            async with self._session.post(
                url,
                json=payload,
                headers={"X-Ha-Token": self._token},
                timeout=aiohttp.ClientTimeout(total=timeout + 6),
            ) as resp:
                status = resp.status
                text = await resp.text()
                try:
                    parsed = json.loads(text) if text.strip() else None
                except ValueError:
                    parsed = None
                data = parsed if isinstance(parsed, dict) else {}
                if status >= 400 or not data.get("ok"):
                    detail = data.get("message") or data.get("detail")
                    if detail:
                        raise EvoDeckError(str(detail))
                    suffix = f": {text[:120]}" if text.strip() and status >= 400 else ""
                    raise EvoDeckError(f"HTTP {status}{suffix}")
                return data
        except asyncio.TimeoutError as err:
            raise EvoDeckError("машина не ответила вовремя") from err
        except aiohttp.ClientError as err:
            raise EvoDeckError(f"сервер недоступен: {err}") from err
        except EvoDeckError:
            raise
        except (ValueError, TypeError) as err:
            raise EvoDeckError(f"некорректный ответ сервера: {err}") from err

    async def validate(self) -> None:
        if not self._base.startswith(("http://", "https://")):
            raise EvoDeckError("укажите адрес сервера (https://...)")
        url = f"{self._base}/v1/voice/state"
        try:
            async with self._session.get(
                url,
                params={"site": self.site_id},
                headers={"X-Ha-Token": self._token},
                timeout=aiohttp.ClientTimeout(total=10),
            ) as resp:
                text = await resp.text()
                if resp.status != 200:
                    raise EvoDeckError(f"HTTP {resp.status}: {text[:120]}")
                # 200 от чужого сайта/заглушки (неверный URL) не должен
                # проходить проверку: relay отвечает JSON-объектом со state.
                try:
                    data = json.loads(text) if text.strip() else None
                except ValueError:
                    data = None
                if not isinstance(data, dict) or "state" not in data:
                    raise EvoDeckError("ответ не похож на EvoDeck relay: проверьте адрес сервера")
        except asyncio.TimeoutError as err:
            raise EvoDeckError("сервер не ответил вовремя") from err
        except aiohttp.ClientError as err:
            raise EvoDeckError(f"сервер недоступен: {err}") from err
        except EvoDeckError:
            raise
        except (ValueError, TypeError) as err:
            # UnicodeDecodeError и т.п. -> «не удалось подключиться», а не «Unknown error».
            raise EvoDeckError(f"некорректный ответ сервера: {err}") from err
