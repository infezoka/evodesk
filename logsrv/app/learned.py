"""
Привязки «Обучения действиям» EvoDeck (docs/FIRMWARE-COMPAT.md).

  POST /v1/learned?device=dev-…   — результат обучения одной машины (X-Api-Key)
  GET  /v1/learned/{firmware_id}  — проверенные привязки прошивки (X-Api-Key)
  GET  /v1/learned                — сводка по прошивкам, расхождения (X-Admin-Key)
  POST /v1/learned/{firmware_id}/decide — одобрить/запретить вручную (X-Admin-Key)

Ключ X-Api-Key лежит в каждом APK, поэтому присланному не верим на слово: привязка раздаётся, когда её
одинаково проверили LOG_LEARNED_MIN_DEVICES машин или одобрил администратор. Разные ответы машин — не раздаём.
Клиент использует привязки только для чтения; команд машине сервер этим путём не передаёт.
"""
import hashlib
import json
import math
import re
import time
from pathlib import Path
from typing import Dict, Optional

FORMAT = "evodeck-learned-actions"
VERSION = 1
MAX_BYTES = 512 * 1024
MAX_ACTIONS = 200

_DEVICE = re.compile(r"dev-[0-9a-f]{16}")
_FIRMWARE = re.compile(r"[0-9a-f]{16}")
_ACTION = re.compile(r"[a-z0-9_]+(\.[a-z0-9_]+){1,3}")
_KEY = re.compile(r"0x[0-9a-f]{8}(@-?\d{1,10})?")
_NAME = re.compile(r"[A-Za-z0-9_|]{1,300}")


class BadBook(ValueError):
    pass


def firmware_id(fingerprint: str, packages: Dict[str, str]) -> str:
    """То же, что Firmware.shareId() в приложении."""
    text = f"{fingerprint}|" + "|".join(f"{k}={packages[k]}" for k in sorted(packages))
    return hashlib.sha256(text.encode("utf-8")).hexdigest()[:16]


def _text(v, limit: int) -> str:
    if not isinstance(v, str) or not v.strip() or len(v) > limit:
        raise BadBook("bad text")
    return v


def _num(v):
    if isinstance(v, bool) or not isinstance(v, (int, float)) or not math.isfinite(v):
        raise BadBook("bad number")
    return v


def _name(v) -> Optional[str]:
    return v if isinstance(v, str) and _NAME.fullmatch(v) else None


def _binding(action: str, m: dict) -> dict:
    """Только известные поля: лишнее из присланного файла дальше не уходит."""
    read, values = m["read"], m["values"]
    key = _text(read["id"], 24)
    if not _KEY.fullmatch(key):
        raise BadBook("bad id")
    positions = [{"label": _text(p["label"], 40), "value": _num(p["value"])} for p in values["positions"]]
    if not 1 <= len(positions) <= 32:
        raise BadBook("bad positions")
    out = {
        "title": _text(m.get("title") or action, 80),
        "read": {"id": key, "name": _name(read.get("name")), "type": _text(read["type"], 16),
                 "referenceId": read.get("referenceId") if _KEY.fullmatch(str(read.get("referenceId"))) else None},
        "values": {"before": _num(values["before"]), "positions": positions,
                   "off": None if values.get("off") is None else _num(values["off"])},
        "evidence": _text(m["evidence"], 16),
        "changedAt": _num(m.get("changedAt", 0)), "confirmedAt": _num(m.get("confirmedAt", 0)),
        "verifiedAt": _num(m.get("verifiedAt", 0)), "app": _text(m.get("app") or "?", 40),
        "writeCandidate": None, "related": [],
    }
    w = m.get("writeCandidate")
    if isinstance(w, dict) and w.get("kind") in ("car-property", "adapter") and _NAME.fullmatch(str(w.get("key"))):
        out["writeCandidate"] = {
            "kind": w["kind"], "key": w["key"], "name": _name(w.get("name")), "referenceId": _name(w.get("referenceId")),
            "access": w["access"] if isinstance(w.get("access"), int) else None,
            "observed": w.get("observed") is True, "confirmed": w.get("confirmed") is True,
        }
    for r in (m.get("related") or [])[:10]:
        if isinstance(r, dict) and _KEY.fullmatch(str(r.get("id"))):
            out["related"].append({"id": r["id"], "name": _name(r.get("name")),
                                   "access": r["access"] if isinstance(r.get("access"), int) else None})
    return out


def parse_book(raw: bytes) -> dict:
    if len(raw) > MAX_BYTES:
        raise BadBook("too large")
    try:
        # NaN/Infinity — не JSON: клиент такое не разберёт.
        m = json.loads(raw.decode("utf-8"), parse_constant=lambda c: (_ for _ in ()).throw(BadBook(c)))
        if m.get("format") != FORMAT or m.get("version") != VERSION:
            raise BadBook("unknown format")
        packages = {_text(k, 120): _text(v, 120) for k, v in m["packageVersions"].items()}
        fingerprint = _text(m["fingerprint"], 300)
        if len(packages) > 60 or not isinstance(m["actions"], dict) or len(m["actions"]) > MAX_ACTIONS:
            raise BadBook("too many entries")
        actions = {}
        for action, b in m["actions"].items():
            if len(action) > 60 or not _ACTION.fullmatch(action):
                raise BadBook("bad action")
            actions[action] = _binding(action, b)
        absent = [a for a in m.get("absent") or [] if isinstance(a, str) and len(a) <= 60 and _ACTION.fullmatch(a)]
        return {
            "format": FORMAT, "version": VERSION, "firmwareId": firmware_id(fingerprint, packages),
            "profileKey": _text(m["profileKey"], 40), "fingerprint": fingerprint, "packageVersions": packages,
            "updatedAt": _num(m.get("updatedAt", 0)), "absent": absent[:MAX_ACTIONS], "actions": actions,
        }
    except BadBook:
        raise
    except (ValueError, KeyError, TypeError, AttributeError, RecursionError) as exc:
        raise BadBook(type(exc).__name__) from exc


class LearnedStore:
    """`<root>/<firmware_id>/devices/<device>.json` и `<root>/<firmware_id>/decisions.json`."""

    def __init__(self, root: Path, min_devices: int, write_json):
        self.root = root
        self.min_devices = max(1, min_devices)
        self._write = write_json

    def _dir(self, fid: str) -> Path:
        if not _FIRMWARE.fullmatch(fid or ""):
            raise BadBook("bad firmware id")
        return self.root / fid

    def submit(self, device: str, raw: bytes) -> dict:
        if not _DEVICE.fullmatch(device or ""):
            raise BadBook("bad device")
        book = parse_book(raw)
        # Машина присылает всё, что знает: новый файл заменяет её же прежний.
        self._write(self._dir(book["firmwareId"]) / "devices" / f"{device}.json", {**book, "receivedAt": int(time.time())})
        return book

    def _books(self, fid: str) -> Dict[str, dict]:
        out = {}
        for p in sorted((self._dir(fid) / "devices").glob("dev-*.json")):
            try:
                out[p.stem] = json.loads(p.read_text(encoding="utf-8"))
            except (OSError, ValueError):
                continue
        return out

    def _decisions(self, fid: str) -> Dict[str, dict]:
        try:
            return json.loads((self._dir(fid) / "decisions.json").read_text(encoding="utf-8"))
        except (OSError, ValueError):
            return {}

    def summary(self, fid: str) -> dict:
        """По каждому действию: кто какой номер проверил и раздаётся ли он."""
        books, decisions, actions = self._books(fid), self._decisions(fid), {}
        for device, book in books.items():
            for action, b in book["actions"].items():
                if b["verifiedAt"] <= 0 or b["evidence"] != "TOGGLED":
                    continue
                votes = actions.setdefault(action, {"title": b["title"], "votes": {}})["votes"]
                votes.setdefault(b["read"]["id"], []).append(device)
        for action, a in actions.items():
            d = decisions.get(action)
            if action.startswith("custom."):
                a["state"], a["id"] = "custom", None  # название придумал человек: только для разработчика
            elif d and not d["approve"]:
                a["state"], a["id"] = "rejected", None
            elif d and d["id"] in a["votes"]:
                a["state"], a["id"] = "approved", d["id"]
            elif len(a["votes"]) > 1:
                a["state"], a["id"] = "conflict", None
            else:
                key, who = next(iter(a["votes"].items()))
                ok = len(who) >= self.min_devices
                a["state"], a["id"] = ("confirmed", key) if ok else ("waiting", None)
        # Один номер на два действия: какое из них верно, неизвестно.
        used: Dict[str, list] = {}
        for action, a in actions.items():
            if a["id"]:
                used.setdefault(a["id"], []).append(action)
        for same in used.values():
            if len(same) > 1:
                for action in same:
                    actions[action]["state"], actions[action]["id"] = "conflict", None
        return {"firmwareId": fid, "devices": len(books), "actions": actions,
                "fingerprint": next((b["fingerprint"] for b in books.values()), None)}

    def published(self, fid: str) -> Optional[dict]:
        """Файл для приложения; null — раздавать пока нечего."""
        books = self._books(fid)
        chosen = {}
        for action, a in self.summary(fid)["actions"].items():
            if not a["id"]:
                continue
            chosen[action] = max((books[d]["actions"][action] for d in a["votes"][a["id"]]), key=lambda b: b["verifiedAt"])
        if not chosen:
            return None
        head = max(books.values(), key=lambda b: b["updatedAt"])
        return {k: head[k] for k in ("format", "version", "firmwareId", "profileKey", "fingerprint", "packageVersions", "updatedAt")} | {
            "absent": [], "actions": chosen}

    def decide(self, fid: str, action: str, approve: bool, key: Optional[str]) -> dict:
        votes = self.summary(fid)["actions"].get(action, {}).get("votes", {})
        if approve and key not in votes:
            raise BadBook("this id was not verified by any car")
        decisions = self._decisions(fid)
        decisions[action] = {"approve": approve, "id": key if approve else None, "at": int(time.time())}
        self._write(self._dir(fid) / "decisions.json", decisions)
        return self.summary(fid)

    def firmwares(self) -> list:
        if not self.root.is_dir():
            return []
        return [self.summary(p.name) for p in sorted(self.root.iterdir()) if p.is_dir() and _FIRMWARE.fullmatch(p.name)]
