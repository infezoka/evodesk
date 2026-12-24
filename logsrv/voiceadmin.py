#!/usr/bin/env python3
"""Create and manage voice-bridge sites on a logsrv installation.

Run from the logsrv directory (or with PYTHONPATH pointing to it):

  python voiceadmin.py create --name "Мой HA" --device "EDAE..."
  python voiceadmin.py list
  python voiceadmin.py rotate site_ab12cd34

The output contains the HA token and the device token. Store them:
  - HA token  -> Home Assistant secret / rest_command
  - device token -> EvoDeck voice bridge settings
"""
from __future__ import annotations

import argparse
import json
import secrets
import sys
import time
from pathlib import Path

# Allow running both as `python voiceadmin.py` and `python -m logsrv.voiceadmin`.
sys.path.insert(0, str(Path(__file__).resolve().parent))

from app import voice  # noqa: E402


def cmd_create(args) -> int:
    if args.template not in voice.TEMPLATES:
        print(f"unknown template: {args.template}", file=sys.stderr)
        return 2
    site_id = "site_" + secrets.token_hex(4)
    record = {
        "site_id": site_id,
        "name": args.name.strip()[:80] or site_id,
        "device_id": (args.device or "").strip()[:80],
        "template": args.template,
        "device_token": secrets.token_urlsafe(32),
        "ha_token": secrets.token_urlsafe(32),
        "enabled": True,
        "created": int(time.time()),
    }
    voice._write_json(voice._site_file(site_id), record)
    print(json.dumps(record, ensure_ascii=False, indent=2))
    return 0


def cmd_list(_args) -> int:
    items = []
    for p in sorted(voice.SITES.glob("*.json")):
        record = voice._read_json(p, None)
        if isinstance(record, dict):
            items.append(record)
    print(json.dumps({"count": len(items), "items": items}, ensure_ascii=False, indent=2))
    return 0


def cmd_rotate(args) -> int:
    record = voice._read_json(voice._site_file(args.site_id), None)
    if not isinstance(record, dict):
        print(f"site not found: {args.site_id}", file=sys.stderr)
        return 1
    if args.field in ("device", "both"):
        record["device_token"] = secrets.token_urlsafe(32)
    if args.field in ("ha", "both"):
        record["ha_token"] = secrets.token_urlsafe(32)
    voice._write_json(voice._site_file(args.site_id), record)
    print(json.dumps(record, ensure_ascii=False, indent=2))
    return 0


def cmd_secrets(args) -> int:
    record = voice._read_json(voice._site_file(args.site_id), None)
    if not isinstance(record, dict):
        print(f"site not found: {args.site_id}", file=sys.stderr)
        return 1
    url = (args.url or "").rstrip("/")
    print("# secrets.yaml")
    print(f"evodeck_voice_url: \"{url}\"")
    print(f"evodeck_site_id: \"{record['site_id']}\"")
    print(f"evodeck_ha_token: \"{record['ha_token']}\"")
    print()
    print("# EvoDeck -> Sound & Voice -> Voice bridge")
    print(f"# server: {url}")
    print(f"# site:   {record['site_id']}")
    print(f"# token:  {record['device_token']}")
    return 0


def cmd_enabled(args) -> int:
    record = voice._read_json(voice._site_file(args.site_id), None)
    if not isinstance(record, dict):
        print(f"site not found: {args.site_id}", file=sys.stderr)
        return 1
    record["enabled"] = bool(args.value)
    voice._write_json(voice._site_file(args.site_id), record)
    print(json.dumps(record, ensure_ascii=False, indent=2))
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description="EvoDeck voice bridge sites")
    sub = parser.add_subparsers(dest="cmd", required=True)

    p = sub.add_parser("create", help="create a site")
    p.add_argument("--name", required=True)
    p.add_argument("--device", default="", help="VIN or any device label")
    p.add_argument("--template", default="f515")
    p.set_defaults(func=cmd_create)

    p = sub.add_parser("list", help="list sites with tokens")
    p.set_defaults(func=cmd_list)

    p = sub.add_parser("rotate", help="rotate a token")
    p.add_argument("site_id")
    p.add_argument("--field", choices=["device", "ha", "both"], default="device")
    p.set_defaults(func=cmd_rotate)

    p = sub.add_parser("secrets", help="print HA + EvoDeck setup values")
    p.add_argument("site_id")
    p.add_argument("--url", default="", help="public relay URL")
    p.set_defaults(func=cmd_secrets)

    p = sub.add_parser("enabled", help="enable or disable a site")
    p.add_argument("site_id")
    p.add_argument("--value", choices=["on", "off"], default="on")
    p.set_defaults(func=cmd_enabled)

    args = parser.parse_args()
    if args.cmd == "enabled":
        args.value = args.value == "on"
    return args.func(args)


if __name__ == "__main__":
    raise SystemExit(main())
