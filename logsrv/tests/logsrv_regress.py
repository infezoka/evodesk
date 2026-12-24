"""
Регрессии logsrv (логи, обновления, голосовой мост). Запуск из logsrv/:

  python tests/logsrv_regress.py

Временный каталог данных и TestClient: прод-файлы не трогает.
"""
from __future__ import annotations

import asyncio
import json
import os
import sys
import tempfile
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

TMP = Path(tempfile.mkdtemp(prefix="evodeck-logsrv-"))
os.environ.update({
    "LOG_ALLOW_NO_AUTH": "0",
    "LOG_API_KEY": "test-api",
    "LOG_UPDATE_KEY": "",
    "LOG_ADMIN_KEY": "test-admin",
    "LOG_MAX_UPLOAD_MB": "1",
    "LOG_DATA_DIR": str(TMP / "logs"),
    "LOG_APP_DIR": str(TMP / "app"),
    "LOG_VOICE_DIR": str(TMP / "voice"),
    "LOG_LEARNED_DIR": str(TMP / "learned"),
    "LOG_LEARNED_MIN_DEVICES": "2",
})

import starlette.formparsers as formparsers  # noqa: E402
from fastapi.testclient import TestClient  # noqa: E402

from app import config as config_mod  # noqa: E402
from app import voice  # noqa: E402
from app.main import app  # noqa: E402

client = TestClient(app, raise_server_exceptions=False)
API = {"X-Api-Key": "test-api"}
ADMIN = {"X-Admin-Key": "test-admin"}
NON_ASCII = b"\xc3\xa9"  # Starlette отдаёт заголовок как latin-1 -> не-ASCII str

# 1. Не-ASCII ключ: 401, а не 500 (compare_digest по str).
for method, path, header in (
    ("get", "/v1/app/latest", "X-Api-Key"),
    ("get", "/v1/logs", "X-Admin-Key"),
    ("get", "/v1/sites", "X-Admin-Key"),
):
    kwargs = {"headers": {header: NON_ASCII}}
    if method == "post":
        kwargs["json"] = {"device": "D", "cmd": "id"}
    r = getattr(client, method)(path, **kwargs)
    assert r.status_code == 401, (path, r.status_code, r.text)

# 2. Чужой ключ отбивается до разбора multipart (тело не уходит во временный каталог).
parsed = []
_orig_parse = formparsers.MultiPartParser.parse


async def _spy_parse(self):
    parsed.append(1)
    return await _orig_parse(self)


formparsers.MultiPartParser.parse = _spy_parse
try:
    for headers in ({}, {"X-Api-Key": "wrong"}, {"X-Api-Key": NON_ASCII}):
        r = client.post("/v1/logs", headers=headers, data={"device": "D"},
                        files=[("files", ("x.bin", b"Z" * 300_000))])
        assert r.status_code == 401, r.text
        assert r.json()["detail"] == "api key mismatch", r.text
    r = client.post("/v1/app/publish", headers={"X-Admin-Key": "wrong"},
                    data={"versionCode": "1"}, files={"file": ("a.apk", b"PK")})
    assert r.status_code == 401, r.text
    assert not parsed, "multipart parsed before auth"
    r = client.post("/v1/logs", headers=API, data={"device": "D", "kind": "k"},
                    files=[("files", ("one.txt", b"1"))])
    assert r.status_code == 200 and parsed, r.text
finally:
    formparsers.MultiPartParser.parse = _orig_parse

# 3. Одинаковые имена (в одном запросе и в ту же секунду) не затирают друг друга.
r = client.post("/v1/logs", headers=API, data={"device": "D2", "kind": "k", "note": "n1"},
                files=[("files", ("log.txt", b"AAA")), ("files", ("log.txt", b"BBB"))])
assert r.status_code == 200, r.text
r2 = client.post("/v1/logs", headers=API, data={"device": "D2", "kind": "k", "note": "n2"},
                 files=[("files", ("log.txt", b"CCC"))])
assert r2.status_code == 200, r2.text
paths = [s["path"] for s in r.json()["saved"] + r2.json()["saved"]]
assert len(set(paths)) == 3, paths
kdir = TMP / "logs" / "D2" / "k"
assert sorted(p.read_bytes() for p in kdir.iterdir() if "note" not in p.name) == [b"AAA", b"BBB", b"CCC"]
assert sorted(p.read_text(encoding="utf-8") for p in kdir.iterdir() if "note" in p.name) == ["n1", "n2"]

# 4. 413 на втором файле: первый не остаётся на диске (запрос не принят целиком).
r = client.post("/v1/logs", headers=API, data={"device": "D3", "kind": "k", "note": "x"},
                files=[("files", ("ok.txt", b"ok")),
                       ("files", ("big.bin", b"Z" * (1024 * 1024 + 1)))])
assert r.status_code == 413, r.text
assert not any((TMP / "logs" / "D3" / "k").iterdir())

# 5. NUL-байт в пути: 400/404, а не 500.
r = client.get("/v1/logs/download", headers=ADMIN, params={"path": "a\x00b"})
assert r.status_code == 400, r.text
r = client.get("/v1/logs/download", headers=ADMIN, params={"path": "../../etc/passwd"})
assert r.status_code == 400, r.text
r = client.get("/v1/extras/download", headers=API, params={"file": "a\x00b.apk"})
assert r.status_code == 404, r.text

# 6. Публикация/обновление с верными ключами работает через раннюю проверку.
r = client.post("/v1/app/publish", headers=ADMIN, data={"versionCode": "7", "channel": "test"},
                files={"file": ("a.apk", b"PK\x03\x04")})
assert r.status_code == 200, r.text
r = client.get("/v1/app/latest", headers=API, params={"channel": "test"})
assert r.status_code == 200 and r.json()["versionCode"] == 7, r.text
r = client.get("/v1/app/download", headers=API, params={"channel": "test"})
assert r.status_code == 200 and r.content == b"PK\x03\x04", r.status_code

# 7. Голос: огромный целый timeout -> 400, а не 500.
r = client.post("/v1/sites", headers=ADMIN, json={"name": "t", "template": "f515"})
assert r.status_code == 200, r.text
site = r.json()["site"]
site_id = site["site_id"]
ha = {"X-Ha-Token": site["ha_token"]}
dev = {"X-Device-Token": site["device_token"]}
r = client.post("/v1/voice/command", headers={**ha, "Content-Type": "application/json"},
                content=b'{"command":"car.windows.close_all","timeout":1' + b"0" * 400 + b"}")
assert r.status_code == 400, r.text


# 9. CONFIRM живёт в очереди не дольше ожидания HA: умерший без очистки запрос
#    (kill/рестарт сервера) не оставляет «открыть окна» на 2 минуты. SAFE — 120 с.
async def _enqueue_and_die(command: str, confirm: bool, request_id: str) -> dict:
    task = asyncio.ensure_future(voice.voice_command(
        {"command": command, "confirm": confirm, "timeout": 5, "request_id": request_id},
        x_ha_token=site["ha_token"]))
    await asyncio.sleep(0.3)
    path = voice.QUEUE / site_id / f"{voice._job_id(command, request_id)}.json"
    item = json.loads(path.read_text(encoding="utf-8"))
    task.cancel()
    try:
        await task
    except asyncio.CancelledError:
        pass
    return item


open_item = asyncio.run(_enqueue_and_die("car.windows.open_all", True, "dead-open"))
assert open_item["expires"] - open_item["ts"] <= 6, open_item
time.sleep(0.05)  # разный mtime: open раньше close
close_item = asyncio.run(_enqueue_and_die("car.windows.close_all", False, "dead-close"))
assert close_item["expires"] - close_item["ts"] == 120, close_item
_real_time = time.time
time.time = lambda: _real_time() + 10
try:
    r = client.get("/v1/voice/poll", headers=dev, params={"site": site_id})
finally:
    time.time = _real_time
assert r.status_code == 200 and r.json().get("command") == "car.windows.close_all", r.text
r = client.get("/v1/voice/poll", headers=dev, params={"site": site_id})
assert r.json().get("id") is None, r.text  # протухший CONFIRM не выдан

# 10. Результат пришёл между чтением кэша и постановкой: второй раз не ставим.
race_job = voice._job_id("car.sunroof.close", "race")
race_result = voice._result_path(site_id, race_job)
voice._write_json(race_result, {"ok": True, "state": "ok", "message": "done", "ts": int(time.time())})
_real_read = voice._read_json
_first = []


def _late_result(path, default):
    if path == race_result and not _first:
        _first.append(1)
        return default  # «ещё нет» на проверке кэша
    return _real_read(path, default)


voice._read_json = _late_result
try:
    r = client.post("/v1/voice/command", headers=ha,
                    json={"command": "car.sunroof.close", "request_id": "race", "timeout": 1})
finally:
    voice._read_json = _real_read
assert r.status_code == 200 and r.json()["ok"] is True, r.text
assert not (voice.QUEUE / site_id / f"{race_job}.json").exists()

# 11. Чистка очереди и без опросов машины (сайт без машины не копит файлы).
stale = voice.QUEUE / site_id / "stale-job.json"
stale.write_text("{}", encoding="utf-8")
two_hours_ago = time.time() - 7200
os.utime(stale, (two_hours_ago, two_hours_ago))
voice._LAST_PRUNE.clear()
r = client.post("/v1/voice/command", headers=ha, json={"command": "car.sunshade.close", "timeout": 1})
assert r.status_code == 504, r.text
assert not stale.exists(), "stale queue file survived prune"

# 12. Пустое/кривое число в .env не роняет конфиг на старте.
for raw in ("", "abc", " 12 "):
    os.environ["LOG_MAX_UPLOAD_MB"] = raw
    assert config_mod._int("LOG_MAX_UPLOAD_MB", 64) == (12 if raw.strip() == "12" else 64), raw
os.environ["LOG_MAX_UPLOAD_MB"] = "1"

# 13. Обучение действиям: раздаётся только то, что одинаково проверили две машины или одобрил администратор.
from app.learned import firmware_id  # noqa: E402

FW = {"fingerprint": "SW:2.29.C_260717_1452_00", "packageVersions": {"com.seres.hvac": "2.0 (20)", "com.seres.adapter": "1.0 (10)"}}
FID = firmware_id(FW["fingerprint"], FW["packageVersions"])
# То же число проверяет LearnedActionsTest.shareIdMatchesServer.
assert FID == "933497660618022d", FID


def _bind(key, verified=5, evidence="TOGGLED", **extra):
    return {"title": "Т", "read": {"id": key, "name": "BCM_X", "type": "INT32", "referenceId": None},
            "values": {"before": 0, "positions": [{"label": "включено", "value": 1}], "off": 0},
            "evidence": evidence, "changedAt": 1, "confirmedAt": 2, "verifiedAt": verified, "app": "1.118", **extra}


def _send(n, actions, **over):
    body = {"format": "evodeck-learned-actions", "version": 1, "profileKey": "abc", "updatedAt": n, "absent": [],
            **FW, "actions": actions, **over}
    return client.post("/v1/learned", params={"device": f"dev-{n:016x}"}, headers=API, content=json.dumps(body).encode())


def _get():
    return client.get(f"/v1/learned/{FID}", headers=API)


assert client.post("/v1/learned", params={"device": "dev-" + "0" * 16}, content=b"{}").status_code == 401
assert client.get(f"/v1/learned/{FID}").status_code == 401
assert client.get("/v1/learned", headers=API).status_code == 401
assert _get().status_code == 404 and _get().json()["detail"] == "no learned actions"
fog, heat = "light.rear_fog", "glass.rear_heat"
r = _send(1, {fog: _bind("0x21400451", evil="x"), heat: _bind("0x214004b6"), "custom.aabbccdd": _bind("0x21400777")})
assert r.status_code == 200 and r.json()["firmwareId"] == FID, r.text
assert _get().status_code == 404, "одной машины мало"
_send(1, {fog: _bind("0x21400451", evil="x"), heat: _bind("0x214004b6"), "custom.aabbccdd": _bind("0x21400777")})
assert _get().status_code == 404, "повтор той же машины — не второй голос"
_send(2, {fog: _bind("0x21400451"), heat: _bind("0x214004b7"), "custom.aabbccdd": _bind("0x21400777")})
book = _get().json()
assert list(book["actions"]) == [fog] and book["fingerprint"] == FW["fingerprint"], book
assert "evil" not in json.dumps(book)
_send(3, {fog: _bind("0x21400451", verified=0), "seat.heat.fl": _bind("0x2140024f", evidence="CHANGED")})
_send(4, {"seat.heat.fl": _bind("0x2140024f", evidence="CHANGED")})
assert list(_get().json()["actions"]) == [fog], "непроверенное не считается"
# Другая прошивка голосов не добавляет и ответа не получает.
other = {**FW["packageVersions"], "com.seres.hvac": "2.1 (21)"}
assert client.get(f"/v1/learned/{firmware_id(FW['fingerprint'], other)}", headers=API).status_code == 404
state = {a: v["state"] for a, v in client.get("/v1/learned", headers=ADMIN).json()["firmwares"][0]["actions"].items()}
assert state == {fog: "confirmed", heat: "conflict", "custom.aabbccdd": "custom"}, state


def _decide(**body):
    return client.post(f"/v1/learned/{FID}/decide", headers=ADMIN, json=body)


assert _decide(action=heat, approve=True, id="0x21400999").status_code == 400
assert _decide(action=heat, approve=True, id="0x214004b6").status_code == 200
assert sorted(_get().json()["actions"]) == [heat, fog]
assert _decide(action=fog, approve=False).status_code == 200
assert list(_get().json()["actions"]) == [heat]
for bad in (b"", b"[]", b"{", b'{"a":NaN}', b"[" * 5000):
    assert client.post("/v1/learned", params={"device": "dev-" + "0" * 16}, headers=API, content=bad).status_code == 400, bad[:20]
assert _send(5, {"../x": _bind("0x21400451")}).status_code == 400
assert _send(5, {fog: _bind("0x21400451; rm")}).status_code == 400
assert _send(5, {}, version=2).status_code == 400
assert client.post("/v1/learned", params={"device": "../../x"}, headers=API, content=b"{}").status_code == 400
assert client.get("/v1/learned/..%2f..", headers=API).status_code in (400, 404)
assert client.post("/v1/learned", params={"device": "dev-" + "0" * 16}, headers=API, content=b" " * (600 * 1024)).status_code == 413

print("logsrv regress OK", TMP)
