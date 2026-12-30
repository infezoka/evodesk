"""
Smoke test for the multi-tenant voice bridge. Run from logsrv/:

  python tests/voice_smoke.py

It uses a temporary data dir and FastAPI's TestClient, so it does not touch
production files.
"""
from __future__ import annotations

import os
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

TMP = Path(tempfile.mkdtemp(prefix="evodeck-voice-"))
os.environ["LOG_ALLOW_NO_AUTH"] = "0"
os.environ["LOG_API_KEY"] = "test-api"
os.environ["LOG_ADMIN_KEY"] = "test-admin"
os.environ["LOG_DATA_DIR"] = str(TMP / "logs")
os.environ["LOG_APP_DIR"] = str(TMP / "app")
os.environ["LOG_VOICE_DIR"] = str(TMP / "voice")
os.environ["LOG_VOICE_INVITE"] = "invite-test"

from fastapi.testclient import TestClient  # noqa: E402
from app.main import app  # noqa: E402

client = TestClient(app)
ADMIN = {"X-Admin-Key": "test-admin"}

# 1. Template catalogue.
r = client.get("/v1/voice/templates")
assert r.status_code == 200, r.text
assert "f515" in r.json()["templates"]

# 2. Create a site (one car + one HA).
r = client.post("/v1/sites", headers=ADMIN, json={
    "name": "test home", "device_id": "TESTVIN", "template": "f515"
})
assert r.status_code == 200, r.text
site = r.json()["site"]
site_id = site["site_id"]
ha = {"X-Ha-Token": site["ha_token"]}
dev = {"X-Device-Token": site["device_token"]}

# 2b. Self-service claim with an invite code.
r = client.post("/v1/sites/claim", headers={"X-Invite-Code": "wrong"}, json={
    "name": "friend", "device_id": "FRIENDVIN", "template": "f515"
})
assert r.status_code == 401, r.text
r = client.post("/v1/sites/claim", headers={"X-Invite-Code": "invite-test"}, json={
    "name": "friend", "device_id": "FRIENDVIN", "template": "f515"
})
assert r.status_code == 200, r.text
site2 = r.json()["site"]
assert site2["site_id"] != site_id
r = client.get("/v1/voice/poll", headers={"X-Device-Token": site2["device_token"]},
               params={"site": site_id})
assert r.status_code == 403, r.text

# 3. Safe command: enqueue, car polls, car reports, HA sees the result.
r = client.post("/v1/voice/command", headers=ha, json={
    "command": "car.windows.close_all", "request_id": "r1", "timeout": 1
})
assert r.status_code == 504, r.text
assert r.json()["state"] == "timeout", r.json()

r = client.get("/v1/voice/poll", headers=dev, params={"site": site_id})
assert r.status_code == 200, r.text
job = r.json()
job_id = job["id"]
assert job_id.startswith("r1-"), job
assert job["command"] == "car.windows.close_all", job

r = client.post("/v1/voice/result", headers=dev, json={
    "id": job_id, "command": "car.windows.close_all", "ok": True, "state": "ok", "message": "closed"
})
assert r.status_code == 200, r.text

r = client.post("/v1/voice/command", headers=ha, json={
    "command": "car.windows.close_all", "request_id": "r1", "timeout": 1
})
assert r.status_code == 200, r.text
assert r.json()["ok"] is True and r.json().get("cached") is True, r.json()

# 4. Confirm gate for opening.
r = client.post("/v1/voice/command", headers=ha, json={
    "command": "car.windows.open_all", "request_id": "r2", "timeout": 1
})
assert r.status_code == 409, r.text

r = client.post("/v1/voice/command", headers=ha, json={
    "command": "car.windows.open_all", "request_id": "r2", "confirm": True, "timeout": 1
})
assert r.status_code == 504, r.text
assert r.json()["state"] == "timeout", r.json()

# 5. Wrong token is rejected.
r = client.get("/v1/voice/poll", headers={"X-Device-Token": "wrong"}, params={"site": site_id})
assert r.status_code == 401, r.text

# 6. HA state is updated.
r = client.get("/v1/voice/state", headers=ha, params={"site": site_id})
assert r.status_code == 200, r.text
assert r.json()["state"]["car.windows.close_all"]["ok"] is True, r.json()

print("voice smoke OK", site_id, TMP)
