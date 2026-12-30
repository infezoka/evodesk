"""
EvoDeck — приёмник логов.

Независимый от лицензий сервис: принимает probe-дампы, logcat и файлы
диагностики с головного устройства и складывает их на диск по устройствам.

Эндпоинты:
  GET  /healthz                 — проверка живости
  POST /v1/logs                 — загрузка файлов (X-Api-Key)
  GET  /v1/logs                 — список сохранённого (X-Admin-Key)
  GET  /v1/logs/download        — скачать один файл по rel-пути (X-Admin-Key)
  /v1/learned…                  — привязки «Обучения действиям», см. learned.py
"""
import os
import re
import json
import time
import hmac
import hashlib
import threading
import uuid
from datetime import datetime, timezone
from pathlib import Path
from typing import List, Optional

from fastapi import Body, FastAPI, UploadFile, File, Form, Header, HTTPException, Query, Request
from fastapi.responses import FileResponse, JSONResponse

from .config import config
from .learned import MAX_BYTES, BadBook, LearnedStore
from .voice import router as voice_router

app = FastAPI(title="EvoDeck Logs", version="1.0")
app.include_router(voice_router)

BASE = Path(config.DATA_DIR)
BASE.mkdir(parents=True, exist_ok=True)

APP = Path(config.APP_DIR)
APP.mkdir(parents=True, exist_ok=True)
LATEST = APP / "latest.json"
EXTRAS = APP / "extras"
_PUBLISH_LOCK = threading.Lock()
_LEARNED_LOCK = threading.Lock()

_SAFE = re.compile(r"[^A-Za-z0-9._-]+")


def _write_json_atomic(path: Path, value) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_name(f".{path.name}.{os.getpid()}.{uuid.uuid4().hex}.tmp")
    try:
        tmp.write_text(json.dumps(value, ensure_ascii=False, indent=2), encoding="utf-8")
        os.replace(tmp, path)
    finally:
        try:
            tmp.unlink(missing_ok=True)
        except OSError:
            pass


LEARNED = LearnedStore(Path(config.LEARNED_DIR), config.LEARNED_MIN_DEVICES, _write_json_atomic)


def _sanitize(name: str, fallback: str) -> str:
    name = (name or "").strip().replace("\\", "/").split("/")[-1]
    name = _SAFE.sub("_", name).strip("._")
    name = name[:80]
    return name or fallback


def _key_eq(provided: Optional[str], expected: Optional[str]) -> bool:
    # compare_digest по str падает TypeError на не-ASCII (заголовок приходит в
    # latin-1) -> анонимный 500; сравниваем байты и за постоянное время.
    if not provided or not expected:
        return False
    return hmac.compare_digest(
        str(provided).encode("utf-8", "surrogatepass"), str(expected).encode("utf-8", "surrogatepass")
    )


def _require(provided: Optional[str], expected: str, what: str) -> None:
    # Fail-closed: пустой ключ на сервере = доступ закрыт, пока не задан
    # LOG_ALLOW_NO_AUTH=1 (осознанная локальная отладка).
    if not expected:
        if config.ALLOW_NO_AUTH:
            return
        raise HTTPException(status_code=503, detail=f"{what} key not configured on server")
    if not _key_eq(provided, expected):
        raise HTTPException(status_code=401, detail=f"{what} key mismatch")


def _require_update(provided: Optional[str]) -> None:
    """Обновления: принимаем отдельный read-only ключ или старый API_KEY."""
    allowed = {k for k in (config.UPDATE_KEY, config.API_KEY) if k}
    if not allowed:
        if config.ALLOW_NO_AUTH:
            return
        raise HTTPException(status_code=503, detail="update key not configured on server")
    if not any(_key_eq(provided, k) for k in allowed):
        raise HTTPException(status_code=401, detail="update key mismatch")


# Ключ multipart-загрузок проверяем ДО разбора тела: FastAPI сначала читает
# форму (файлы уходят во временный каталог) и только потом зовёт обработчик с
# _require — анонимный клиент мог гнать на диск сервера сколько угодно.
_EARLY_AUTH = {
    "/v1/logs": ("x-api-key", lambda key: _require(key, config.API_KEY, "api")),
    "/v1/app/publish": ("x-admin-key", lambda key: _require(key, config.ADMIN_KEY, "admin")),
}


class _EarlyAuthMiddleware:
    def __init__(self, inner):
        self.inner = inner

    async def __call__(self, scope, receive, send):
        rule = None
        if scope.get("type") == "http" and scope.get("method") == "POST":
            rule = _EARLY_AUTH.get(scope.get("path", ""))
        if rule is not None:
            name, check = rule
            value = None
            for k, v in scope.get("headers") or []:
                if k.decode("latin-1").lower() == name:
                    value = v.decode("latin-1")
                    break
            try:
                check(value)
            except HTTPException as exc:
                response = JSONResponse({"detail": exc.detail}, status_code=exc.status_code)
                await response(scope, receive, send)
                return
        await self.inner(scope, receive, send)


app.add_middleware(_EarlyAuthMiddleware)


def _resolve_in_base(rel: str) -> Path:
    base = BASE.resolve()
    try:
        target = (BASE / rel).resolve()
    except (OSError, ValueError):  # NUL-байт в пути: 400, а не 500
        raise HTTPException(status_code=400, detail="bad path")
    if base not in target.parents and target != base:
        raise HTTPException(status_code=400, detail="path outside base")
    return target


def _create_unique(out_dir: Path, stamp: str, fname: str):
    """Новый файл без перезаписи: одинаковые имена в одном запросе или в ту же
    секунду раньше молча затирали друг друга (пропадали логи)."""
    for n in range(1000):
        dst = out_dir / (f"{stamp}-{fname}" if n == 0 else f"{stamp}-{n}-{fname}")
        try:
            return dst, dst.open("xb")
        except FileExistsError:
            continue
    raise HTTPException(status_code=409, detail="too many files with the same name")


@app.get("/healthz")
def healthz():
    return {"ok": True, "time": int(time.time())}


@app.post("/v1/logs")
async def upload_logs(
    files: List[UploadFile] = File(...),
    device: str = Form("unknown"),
    kind: str = Form("misc"),
    note: str = Form(""),
    x_api_key: Optional[str] = Header(None),
):
    _require(x_api_key, config.API_KEY, "api")

    dev = _sanitize(device, "unknown")
    knd = _sanitize(kind, "misc")
    stamp = datetime.now(timezone.utc).strftime("%Y%m%d-%H%M%S")
    out_dir = BASE / dev / knd
    out_dir.mkdir(parents=True, exist_ok=True)

    limit = config.MAX_UPLOAD_MB * 1024 * 1024
    saved = []
    created: List[Path] = []
    try:
        for uf in files:
            fname = _sanitize(uf.filename or "file.bin", "file.bin")
            dst, out = _create_unique(out_dir, stamp, fname)
            created.append(dst)
            size = 0
            with out:
                while True:
                    chunk = await uf.read(1024 * 256)
                    if not chunk:
                        break
                    size += len(chunk)
                    if size > limit:
                        raise HTTPException(status_code=413, detail=f"{fname} > {config.MAX_UPLOAD_MB}MB")
                    out.write(chunk)
            saved.append({"path": str(dst.relative_to(BASE)), "bytes": size})

        if note:
            dst, out = _create_unique(out_dir, stamp, "note.txt")
            created.append(dst)
            with out:
                out.write(note.encode("utf-8", "replace"))
    except BaseException:
        # Запрос не принят (413 и т.п.): не оставляем половину файлов — клиент повторит.
        for p in created:
            try:
                p.unlink(missing_ok=True)
            except OSError:
                pass
        raise

    return {"ok": True, "device": dev, "kind": knd, "saved": saved}


@app.get("/v1/logs")
def list_logs(
    device: Optional[str] = Query(None),
    x_admin_key: Optional[str] = Header(None),
):
    _require(x_admin_key, config.ADMIN_KEY, "admin")
    root = BASE if not device else (BASE / _sanitize(device, "unknown"))
    items = []
    if root.exists():
        for p in sorted(root.rglob("*")):
            if p.is_file():
                st = p.stat()
                items.append({
                    "path": str(p.relative_to(BASE)),
                    "bytes": st.st_size,
                    "mtime": int(st.st_mtime),
                })
    return {"count": len(items), "items": items}


@app.get("/v1/logs/download")
def download_log(
    path: str = Query(...),
    x_admin_key: Optional[str] = Header(None),
):
    _require(x_admin_key, config.ADMIN_KEY, "admin")
    target = _resolve_in_base(path)
    if not target.is_file():
        raise HTTPException(status_code=404, detail="not found")
    return FileResponse(str(target), filename=target.name)


# ------------------------------------------------------------- самообновление
# Каналы: test / release. Для каждого — latest-<channel>.json и app-<channel>-<vc>.apk.

def _sha256(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 256), b""):
            h.update(chunk)
    return h.hexdigest()


def _channel(c: Optional[str]) -> str:
    c = (c or "release").strip().lower()
    return c if c in ("test", "release", "fogbrake", "fogbrake-test") else "release"


def _latest_path(channel: str) -> Path:
    return APP / f"latest-{channel}.json"


@app.post("/v1/app/publish")
async def publish_app(
    file: UploadFile = File(...),
    versionCode: int = Form(...),
    versionName: str = Form(""),
    notes: str = Form(""),
    channel: str = Form("release"),
    x_admin_key: Optional[str] = Header(None),
):
    _require(x_admin_key, config.ADMIN_KEY, "admin")
    ch = _channel(channel)
    fname = f"app-{ch}-{int(versionCode)}.apk"
    dst = APP / fname
    tmp = APP / f".{fname}.{os.getpid()}.{uuid.uuid4().hex}.tmp"
    try:
        size = 0
        with tmp.open("wb") as out:
            while True:
                chunk = await file.read(1024 * 256)
                if not chunk:
                    break
                out.write(chunk)
                size += len(chunk)
            out.flush()
            os.fsync(out.fileno())
        sha = _sha256(tmp)
        meta = {
            "channel": ch,
            "versionCode": int(versionCode),
            "versionName": versionName,
            "notes": notes,
            "filename": fname,
            "size": size,
            "sha256": sha,
            "published": int(time.time()),
        }
        with _PUBLISH_LOCK:
            os.replace(tmp, dst)
            _write_json_atomic(_latest_path(ch), meta)
    finally:
        try:
            tmp.unlink(missing_ok=True)
        except OSError:
            pass
    return {"ok": True, **meta}


@app.get("/v1/app/latest")
def app_latest(channel: str = "release", x_api_key: Optional[str] = Header(None)):
    _require_update(x_api_key)
    lp = _latest_path(_channel(channel))
    if not lp.exists():
        raise HTTPException(status_code=404, detail="no app published")
    data = json.loads(lp.read_text(encoding="utf-8"))
    data["download_url"] = (config.BASE_URL or "") + f"/v1/app/download?channel={data['channel']}"
    return data


@app.get("/v1/app/download")
def app_download(channel: str = "release", x_api_key: Optional[str] = Header(None)):
    _require_update(x_api_key)
    lp = _latest_path(_channel(channel))
    if not lp.exists():
        raise HTTPException(status_code=404, detail="no app published")
    data = json.loads(lp.read_text(encoding="utf-8"))
    f = APP / data["filename"]
    if not f.is_file():
        raise HTTPException(status_code=404, detail="apk missing")
    return FileResponse(str(f), filename=f.name, media_type="application/vnd.android.package-archive")


# ------------------------------------------------------- обучение действиям

@app.post("/v1/learned")
async def learned_submit(request: Request, device: str = Query(...), x_api_key: Optional[str] = Header(None)):
    _require(x_api_key, config.API_KEY, "api")
    raw = bytearray()
    async for chunk in request.stream():
        raw += chunk
        if len(raw) > MAX_BYTES:
            raise HTTPException(status_code=413, detail="learned file too large")
    try:
        with _LEARNED_LOCK:
            book = LEARNED.submit(device, bytes(raw))
    except BadBook as exc:
        raise HTTPException(status_code=400, detail=f"bad learned file: {exc}")
    return {"ok": True, "firmwareId": book["firmwareId"], "actions": len(book["actions"])}


@app.get("/v1/learned")
def learned_list(x_admin_key: Optional[str] = Header(None)):
    _require(x_admin_key, config.ADMIN_KEY, "admin")
    return {"minDevices": LEARNED.min_devices, "firmwares": LEARNED.firmwares()}


@app.get("/v1/learned/{firmware_id}")
def learned_get(firmware_id: str, x_api_key: Optional[str] = Header(None)):
    _require(x_api_key, config.API_KEY, "api")
    try:
        book = LEARNED.published(firmware_id)
    except BadBook as exc:
        raise HTTPException(status_code=400, detail=str(exc))
    if book is None:
        raise HTTPException(status_code=404, detail="no learned actions")
    return book


@app.post("/v1/learned/{firmware_id}/decide")
def learned_decide(
    firmware_id: str,
    action: str = Body(...),
    approve: bool = Body(...),
    id: Optional[str] = Body(None),
    x_admin_key: Optional[str] = Header(None),
):
    _require(x_admin_key, config.ADMIN_KEY, "admin")
    try:
        with _LEARNED_LOCK:
            return LEARNED.decide(firmware_id, action, approve, id)
    except BadBook as exc:
        raise HTTPException(status_code=400, detail=str(exc))


@app.get("/v1/extras/latest")
def extras_latest(x_api_key: Optional[str] = Header(None)):
    """Каталог дополнительных APK с версиями и sha256."""
    _require(x_api_key, config.API_KEY, "api")
    mp = EXTRAS / "manifest.json"
    if not mp.is_file():
        raise HTTPException(status_code=404, detail="no extras manifest")
    return json.loads(mp.read_text(encoding="utf-8"))


@app.get("/v1/extras/download")
def extras_download(file: str = Query(...), x_api_key: Optional[str] = Header(None)):
    """Скачать APK из extras по относительному пути из манифеста."""
    _require(x_api_key, config.API_KEY, "api")
    rel = (file or "").strip().replace("\\", "/")
    if not rel or rel.startswith("/") or ".." in rel.split("/"):
        raise HTTPException(status_code=400, detail="bad file")
    base = EXTRAS.resolve()
    try:
        path = (EXTRAS / rel).resolve()
    except (OSError, ValueError):  # NUL-байт в file: 404, а не 500
        raise HTTPException(status_code=404, detail="not found")
    if not path.is_relative_to(base) or not path.is_file():
        raise HTTPException(status_code=404, detail="not found")
    return FileResponse(
        str(path), filename=path.name, media_type="application/vnd.android.package-archive"
    )
