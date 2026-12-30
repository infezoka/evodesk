"""
Multi-tenant voice bridge.

One "site" = one car + one Home Assistant. Each site has:
  - site_id        public id used by the car and HA
  - device_token   secret used by EvoDeck to poll commands
  - ha_token       secret used by Home Assistant to enqueue commands

The server never executes shell. It only stores command IDs from a template;
EvoDeck validates the same IDs locally before touching the car.

Endpoints (all under /v1):
  POST /sites                         admin: create a site
  GET  /sites                         admin: list sites
  POST /sites/{site_id}/rotate        admin: rotate device token
  GET  /voice/templates               public: shared command templates
  POST /voice/command                 HA: enqueue + wait for result
  GET  /voice/poll?site=...           car: take next command
  POST /voice/result                  car: report result
  GET  /voice/state?site=...          HA: last known states
  GET  /voice/health                  public: counters
"""

from __future__ import annotations

import asyncio
import hashlib
import hmac
import json
import os
import re
import secrets
import threading
import time
import uuid
from pathlib import Path
from typing import Any, Dict, Optional

from fastapi import APIRouter, Header, HTTPException, Request
from fastapi.responses import FileResponse, JSONResponse
from pydantic import BaseModel

from .config import config

router = APIRouter()

_LOCK = threading.RLock()
_SAFE = re.compile(r"[^A-Za-z0-9._-]+")
_CLAIMS: Dict[str, list] = {}


def _allow_claim(ip: str) -> bool:
    limit = max(1, int(config.VOICE_CLAIM_PER_HOUR))
    now = time.time()
    key = ip or "?"
    with _LOCK:
        bucket = [t for t in _CLAIMS.get(key, []) if now - t < 3600]
        if len(bucket) >= limit:
            _CLAIMS[key] = bucket
            return False
        bucket.append(now)
        _CLAIMS[key] = bucket
        # Не копим пустые/просроченные ключи (память и старые IP).
        if len(_CLAIMS) > 256:
            for k in list(_CLAIMS.keys()):
                fresh = [t for t in _CLAIMS[k] if now - t < 3600]
                if fresh:
                    _CLAIMS[k] = fresh
                else:
                    _CLAIMS.pop(k, None)
        return True

VOICE = Path(config.VOICE_DIR)
SITES = VOICE / "sites"
QUEUE = VOICE / "queue"
INFLIGHT = VOICE / "inflight"
RESULTS = VOICE / "results"
STATE = VOICE / "state"
for _d in (SITES, QUEUE, INFLIGHT, RESULTS, STATE):
    _d.mkdir(parents=True, exist_ok=True)

# Shared templates. A site picks one; the car still validates locally.
TEMPLATES: Dict[str, Dict[str, Any]] = {
    "f515": {
        "title": "Seres F515 / Evolute i-Space",
        "description": "Окна, люк, шторка. Открытие — только confirm + parked.",
        "commands": {
            "car.windows.close_all": {
                "title": "Закрыть все окна",
                "risk": "safe",
                "ha": {"entity": "cover.car_windows", "action": "close"},
            },
            "car.windows.open_all": {
                "title": "Открыть все окна",
                "risk": "confirm",
                "ha": {"entity": "cover.car_windows", "action": "open"},
            },
            "car.sunroof.close": {
                "title": "Закрыть люк",
                "risk": "safe",
                "ha": {"entity": "cover.car_sunroof", "action": "close"},
            },
            "car.sunroof.open": {
                "title": "Открыть люк",
                "risk": "confirm",
                "ha": {"entity": "cover.car_sunroof", "action": "open"},
            },
            "car.sunshade.close": {
                "title": "Закрыть шторку",
                "risk": "safe",
                "ha": {"entity": "cover.car_sunshade", "action": "close"},
            },
            "car.sunshade.open": {
                "title": "Открыть шторку",
                "risk": "confirm",
                "ha": {"entity": "cover.car_sunshade", "action": "open"},
            },
        },
    }
}


class SiteCreate(BaseModel):
    name: str
    device_id: str = ""
    template: str = "f515"


def _safe(value: Any, fallback: str) -> str:
    s = _SAFE.sub("_", str(value or "")).strip("._")[:80]
    return s or fallback


def _site_file(site_id: str) -> Path:
    return SITES / f"{_safe(site_id, 'unknown')}.json"


def _read_json(path: Path, default: Any) -> Any:
    try:
        if not path.is_file():
            return default
        return json.loads(path.read_text(encoding="utf-8"))
    except Exception:
        return default


def _write_json(path: Path, value: Any) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    # Уникальный tmp: общий "<name>.tmp" у двух писателей (сервер + voiceadmin
    # в другом процессе) давал перекрёстную подмену файла и FileNotFoundError.
    tmp = path.with_name(f".{path.name}.{os.getpid()}.{uuid.uuid4().hex}.tmp")
    try:
        tmp.write_text(json.dumps(value, ensure_ascii=False, indent=2), encoding="utf-8")
        os.replace(tmp, path)
    finally:
        try:
            tmp.unlink(missing_ok=True)
        except OSError:
            pass


def _load_custom_templates() -> None:
    """Optional /data/voice/templates.json merges extra car templates."""
    path = VOICE / "templates.json"
    custom = _read_json(path, None)
    if isinstance(custom, dict):
        for name, value in custom.items():
            if isinstance(value, dict) and isinstance(value.get("commands"), dict):
                TEMPLATES[str(name)] = value


_load_custom_templates()


def _token_eq(a: Optional[str], b: Optional[str]) -> bool:
    if not a or not b:
        return False
    # compare_digest на str падает TypeError на не-ASCII (заголовок в latin-1) -> 500.
    return hmac.compare_digest(
        str(a).encode("utf-8", "surrogatepass"), str(b).encode("utf-8", "surrogatepass")
    )


def _require_admin(provided: Optional[str]) -> None:
    if not config.ADMIN_KEY:
        if config.ALLOW_NO_AUTH:
            return
        raise HTTPException(status_code=503, detail="admin key not configured")
    if not _token_eq(provided, config.ADMIN_KEY):
        raise HTTPException(status_code=401, detail="admin key mismatch")


def _site_by_token(token: Optional[str], field: str) -> Dict[str, Any]:
    if not token:
        raise HTTPException(status_code=401, detail=f"{field} required")
    for p in SITES.glob("*.json"):
        site = _read_json(p, None)
        if isinstance(site, dict) and _token_eq(token, site.get(field)):
            if not site.get("enabled", True):
                raise HTTPException(status_code=403, detail="site disabled")
            return site
    raise HTTPException(status_code=401, detail=f"{field} mismatch")


def _site_by_id(site_id: str) -> Dict[str, Any]:
    site = _read_json(_site_file(site_id), None)
    if not isinstance(site, dict):
        raise HTTPException(status_code=404, detail="site not found")
    return site


def _template(site: Dict[str, Any]) -> Dict[str, Any]:
    name = site.get("template") or "f515"
    # Fail-closed: шаблон сайта пропал (сломан/удалён templates.json) — не
    # подменяем его f515 с командами открытия, а не разрешаем ничего.
    template = TEMPLATES.get(str(name))
    return template if isinstance(template, dict) else {}


def _command_def(site: Dict[str, Any], command: str) -> Optional[Dict[str, Any]]:
    commands = _template(site).get("commands")
    if not isinstance(commands, dict):
        return None
    definition = commands.get(command)
    # Кривая запись в templates.json (не объект) не должна давать 500.
    return definition if isinstance(definition, dict) else None


def _queue_dir(site_id: str) -> Path:
    d = QUEUE / _safe(site_id, "unknown")
    d.mkdir(parents=True, exist_ok=True)
    return d


def _inflight_dir(site_id: str) -> Path:
    d = INFLIGHT / _safe(site_id, "unknown")
    d.mkdir(parents=True, exist_ok=True)
    return d


def _result_path(site_id: str, request_id: str) -> Path:
    return RESULTS / _safe(site_id, "unknown") / f"{_safe(request_id, 'none')}.json"


def _state_path(site_id: str) -> Path:
    return STATE / f"{_safe(site_id, 'unknown')}.json"


RESULT_TTL = 24 * 3600  # кэш request_id и поздние ответы машины
STALE_JOB_TTL = 3600    # queue/inflight: expires = +120 с, час — заведомо мусор
_PRUNE_EVERY = 300
_LAST_PRUNE: Dict[str, float] = {}


def _prune_site(site_id: str) -> None:
    """Без чистки results/ копится вечно: каждая команда HA — новый файл."""
    key = _safe(site_id, "unknown")
    now = time.time()
    with _LOCK:
        if now - _LAST_PRUNE.get(key, 0.0) < _PRUNE_EVERY:
            return
        _LAST_PRUNE[key] = now
    # Скан без _LOCK: poll/result переживают исчезновение файла (missing_ok).
    for folder, ttl in ((RESULTS / key, RESULT_TTL), (QUEUE / key, STALE_JOB_TTL),
                        (INFLIGHT / key, STALE_JOB_TTL)):
        if not folder.is_dir():
            continue
        for p in folder.iterdir():
            try:
                if p.is_file() and now - p.stat().st_mtime > ttl:
                    p.unlink(missing_ok=True)
            except OSError:
                pass


def _job_id(command: str, raw_request_id: Any) -> str:
    """request_id от HA — ключ идемпотентности в пределах одной команды.

    Шаблон из docs ставит request_id = now().timestamp()|int: две разные
    команды в одну секунду иначе затирали очередь друг друга и получали чужой
    кэшированный результат («люк закрыт», хотя закрывали окна).
    """
    raw = str(raw_request_id or "").strip()
    if not raw:
        return uuid.uuid4().hex
    digest = hashlib.sha256(f"{command}\n{raw}".encode("utf-8", "surrogatepass")).hexdigest()
    return f"{_safe(raw, 'r')[:40]}-{digest[:16]}"


def _merge_state(site_id: str, command: str, result: Dict[str, Any]) -> None:
    with _LOCK:
        path = _state_path(site_id)
        state = _read_json(path, {})
        if not isinstance(state, dict):
            state = {}
        state[command] = {
            "ok": bool(result.get("ok")),
            "state": str(result.get("state", "")),
            "message": str(result.get("message", "")),
            "ts": int(result.get("ts") or time.time()),
        }
        _write_json(path, state)


@router.post("/v1/sites")
def create_site(payload: SiteCreate, x_admin_key: Optional[str] = Header(None)):
    _require_admin(x_admin_key)
    if payload.template not in TEMPLATES:
        raise HTTPException(status_code=400, detail="unknown template")
    site_id = "site_" + secrets.token_hex(4)
    record = {
        "site_id": site_id,
        "name": payload.name.strip()[:80] or site_id,
        "device_id": payload.device_id.strip()[:80],
        "template": payload.template,
        "device_token": secrets.token_urlsafe(32),
        "ha_token": secrets.token_urlsafe(32),
        "enabled": True,
        "created": int(time.time()),
    }
    _write_json(_site_file(site_id), record)
    return {"ok": True, "site": record}


@router.post("/v1/sites/claim")
def claim_site(
    payload: SiteCreate,
    request: Request,
    x_invite_code: Optional[str] = Header(None),
):
    """Self-service site creation for friends on a public server.

    Disabled unless LOG_VOICE_INVITE is set. The invite is a shared onboarding
    code, not a per-user secret; rotate it if it leaks.
    """
    if not config.VOICE_INVITE:
        raise HTTPException(status_code=503, detail="self-registration disabled")
    if not _token_eq(x_invite_code, config.VOICE_INVITE):
        raise HTTPException(status_code=401, detail="invite code mismatch")
    # До лимита: опечатка в template не должна съедать попытку из часовой квоты.
    if payload.template not in TEMPLATES:
        raise HTTPException(status_code=400, detail="unknown template")
    # X-Forwarded-For задаёт клиент (легко подменить); доверенный адрес даёт
    # uvicorn --proxy-headers сам через request.client.
    client_ip = request.client.host if request.client else "?"
    if not _allow_claim(client_ip):
        raise HTTPException(status_code=429, detail="too many sites from this IP")
    site_id = "site_" + secrets.token_hex(4)
    record = {
        "site_id": site_id,
        "name": payload.name.strip()[:80] or site_id,
        "device_id": payload.device_id.strip()[:80],
        "template": payload.template,
        "device_token": secrets.token_urlsafe(32),
        "ha_token": secrets.token_urlsafe(32),
        "enabled": True,
        "created": int(time.time()),
    }
    _write_json(_site_file(site_id), record)
    return {"ok": True, "site": record}


@router.get("/v1/sites")
def list_sites(x_admin_key: Optional[str] = Header(None)):
    _require_admin(x_admin_key)
    items = []
    for p in sorted(SITES.glob("*.json")):
        site = _read_json(p, None)
        if isinstance(site, dict):
            items.append(site)
    return {"count": len(items), "items": items}


@router.post("/v1/sites/{site_id}/rotate")
def rotate_token(
    site_id: str,
    field: str = "device",
    x_admin_key: Optional[str] = Header(None),
):
    _require_admin(x_admin_key)
    if field not in ("device", "ha", "both"):
        raise HTTPException(status_code=400, detail="field must be device|ha|both")
    with _LOCK:
        site = _site_by_id(site_id)
        if field in ("device", "both"):
            site["device_token"] = secrets.token_urlsafe(32)
        if field in ("ha", "both"):
            site["ha_token"] = secrets.token_urlsafe(32)
        _write_json(_site_file(site_id), site)
        return {"ok": True, "site": site}


@router.post("/v1/sites/{site_id}/enabled")
def set_site_enabled(
    site_id: str,
    value: bool = True,
    x_admin_key: Optional[str] = Header(None),
):
    _require_admin(x_admin_key)
    with _LOCK:
        site = _site_by_id(site_id)
        site["enabled"] = bool(value)
        _write_json(_site_file(site_id), site)
        return {"ok": True, "site": site}


@router.get("/v1/voice/templates")
def voice_templates():
    return {"templates": TEMPLATES}


@router.get("/v1/voice/download")
def voice_download():
    """Download the Home Assistant custom component zip."""
    path = Path(__file__).resolve().parent.parent / "web" / "evodeck_voice.zip"
    if not path.is_file():
        raise HTTPException(status_code=404, detail="integration zip not published")
    return FileResponse(
        str(path),
        filename="evodeck_voice.zip",
        media_type="application/zip",
    )


@router.get("/v1/voice/health")
def voice_health():
    sites = len(list(SITES.glob("*.json")))
    queued = sum(1 for _ in QUEUE.glob("*/*.json")) if QUEUE.exists() else 0
    return {"ok": True, "sites": sites, "queued": queued, "time": int(time.time())}


@router.post("/v1/voice/command")
async def voice_command(
    payload: Dict[str, Any],
    x_ha_token: Optional[str] = Header(None),
):
    site = _site_by_token(x_ha_token, "ha_token")
    command = str(payload.get("command", "")).strip()
    if not command:
        raise HTTPException(status_code=400, detail="command required")
    definition = _command_def(site, command)
    if definition is None:
        raise HTTPException(status_code=400, detail="command not allowed for this site")
    if definition.get("risk") != "safe" and payload.get("confirm") is not True:
        raise HTTPException(status_code=409, detail="confirm required for this command")

    args = payload.get("args") or {}
    if not isinstance(args, dict):
        raise HTTPException(status_code=400, detail="args must be an object")
    try:
        timeout = float(payload.get("timeout") or 8.0)
    except (TypeError, ValueError, OverflowError):  # 1e400 как целое -> OverflowError
        raise HTTPException(status_code=400, detail="timeout must be a number")
    timeout = max(1.0, min(timeout, 20.0)) if timeout == timeout else 8.0  # NaN -> 8

    raw_request_id = payload.get("request_id")
    job_id = _job_id(command, raw_request_id)
    # Наружу (HA) — исходный request_id; машина видит только job_id.
    request_id = _safe(raw_request_id, job_id) if str(raw_request_id or "").strip() else job_id
    site_id = site["site_id"]
    # Чистка и для сайта без машины: иначе каждая команда HA, пока машина
    # не опрашивает (продана/выключена), навсегда оставляла файл в очереди.
    _prune_site(site_id)
    result_path = _result_path(site_id, job_id)

    cached = _read_json(result_path, None)
    if isinstance(cached, dict):
        body = {"ok": bool(cached.get("ok")), "state": cached.get("state", "cached"),
                "message": cached.get("message", ""), "request_id": request_id, "cached": True}
        return JSONResponse(status_code=200 if body["ok"] else 502, content=body)

    now = int(time.time())
    safe = definition.get("risk") == "safe"
    item = {
        "id": job_id,
        "command": command,
        "args": args,
        "risk": definition.get("risk", "confirm"),
        "ts": now,
        # SAFE (закрыть) ждёт позднего опроса 2 мин. CONFIRM (открыть) живёт не
        # дольше ожидания HA: если ожидающий запрос умер без очистки ниже
        # (рестарт/kill сервера), машина не откроет окна «из прошлого».
        "expires": now + (120 if safe else int(timeout) + 1),
    }
    queued = _queue_dir(site_id) / f"{job_id}.json"
    inflight = _inflight_dir(site_id) / f"{job_id}.json"
    with _LOCK:
        # Повтор того же request_id, пока первый ещё в очереди/у машины, или
        # результат пришёл после чтения кэша выше: не ставим второй экземпляр
        # (иначе машина выполнит команду дважды).
        if not result_path.exists() and not queued.exists() and not inflight.exists():
            _write_json(queued, item)

    for _ in range(int(timeout * 10)):
        result = _read_json(result_path, None)
        if isinstance(result, dict):
            body = {
                "ok": bool(result.get("ok")),
                "state": str(result.get("state", "")),
                "message": str(result.get("message", "")),
                "request_id": request_id,
            }
            return JSONResponse(status_code=200 if body["ok"] else 502, content=body)
        await asyncio.sleep(0.1)

    # Not executed yet: keep SAFE close commands for a late poll; cancel CONFIRM
    # open commands so a delayed retry cannot open something unexpectedly.
    if not safe:
        with _LOCK:
            queued.unlink(missing_ok=True)
            inflight.unlink(missing_ok=True)
    return JSONResponse(status_code=504, content={
        "ok": False,
        "state": "timeout",
        "message": "машина не ответила за отведённое время",
        "request_id": request_id,
    })


@router.get("/v1/voice/poll")
def voice_poll(site: str, x_device_token: Optional[str] = Header(None)):
    record = _site_by_token(x_device_token, "device_token")
    if record["site_id"] != _safe(site, "unknown"):
        raise HTTPException(status_code=403, detail="wrong site for this token")

    site_id = record["site_id"]
    _prune_site(site_id)
    qdir = _queue_dir(site_id)
    idir = _inflight_dir(site_id)
    now = int(time.time())

    def _mtime(path: Path) -> float:
        try:
            return path.stat().st_mtime
        except OSError:
            return 0.0

    with _LOCK:
        # Re-queue only SAFE commands left in flight by a crashed/reconnected car.
        # CONFIRM commands are cancelled: a delayed open must not fire unexpectedly.
        for old in list(idir.glob("*.json")):
            item = _read_json(old, None)
            if not isinstance(item, dict):
                old.unlink(missing_ok=True)
                continue
            if now - int(item.get("ts", 0)) > 60:
                if item.get("risk") == "safe" and int(item.get("expires", 0)) > now:
                    try:
                        os.replace(old, qdir / old.name)
                    except FileNotFoundError:
                        pass
                else:
                    old.unlink(missing_ok=True)
        for path in sorted(qdir.glob("*.json"), key=_mtime):
            item = _read_json(path, None)
            if not isinstance(item, dict):
                path.unlink(missing_ok=True)
                continue
            if int(item.get("expires") or 0) and int(item["expires"]) < now:
                path.unlink(missing_ok=True)
                continue
            claimed = idir / path.name
            try:
                os.replace(path, claimed)
            except FileNotFoundError:
                continue
            return {
                "id": item.get("id"),
                "command": item.get("command"),
                "args": item.get("args") or {},
                "ts": item.get("ts", now),
            }
    return {"id": None}


@router.post("/v1/voice/result")
def voice_result(payload: Dict[str, Any], x_device_token: Optional[str] = Header(None)):
    record = _site_by_token(x_device_token, "device_token")
    site_id = record["site_id"]
    request_id = _safe(payload.get("id") or payload.get("request_id") or "", "")
    if not request_id:
        raise HTTPException(status_code=400, detail="id required")
    ok = payload.get("ok") is True  # строка "false" не должна стать успехом
    result = {
        "ok": ok,
        "state": str(payload.get("state", "ok" if ok else "error"))[:80],
        "message": str(payload.get("message", ""))[:500],
        "ts": int(time.time()),
    }
    inflight = _inflight_dir(site_id) / f"{request_id}.json"
    with _LOCK:
        job = _read_json(inflight, None)
        _write_json(_result_path(site_id, request_id), result)
        inflight.unlink(missing_ok=True)
        # Команда — из выданной задачи, иначе от машины, но только из шаблона
        # сайта: произвольные ключи не должны копиться в state.
        issued = job.get("command") if isinstance(job, dict) else None
        command = str(issued or payload.get("command") or "").strip()
        if command and _command_def(record, command) is not None:
            _merge_state(site_id, command, result)
    return {"ok": True}


@router.get("/v1/voice/state")
def voice_state(site: str, x_ha_token: Optional[str] = Header(None)):
    record = _site_by_token(x_ha_token, "ha_token")
    if record["site_id"] != _safe(site, "unknown"):
        raise HTTPException(status_code=403, detail="wrong site for this token")
    return {"site": record["site_id"], "state": _read_json(_state_path(record["site_id"]), {})}
