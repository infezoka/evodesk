#!/usr/bin/env python3
"""Собирает компактную базу профилей USB-модемов EvoDeck из правил ModemManager.

Читает только декларативные правила `src/plugins/<family>/*.rules` из снимка
`third_party/modemmanager/rules` (ModemManager 2c0ecd7): VID:PID, номера
USB-интерфейсов AT/AT_PPP/IGNORE и флаги ID_MM_*. Код ModemManager не
копируется и не исполняется.

Правила Huawei без VID:PID (роли по bInterfaceClass/SubClass/Protocol)
в таблицу не переносятся: для них остаётся обычный fallback-поиск AT-порта,
а 12d1:1001 дополнительно закреплён локальным наблюдением.
"""
import argparse
import collections
import glob
import os
import re

FAMILIES = (
    "huawei", "zte", "quectel", "simtech", "fibocom", "sierra", "telit",
    "ublox", "longcheer", "linktop", "foxconn", "broadmobi",
)

VID_RE = re.compile(r'ATTRS\{idVendor\}=="([0-9a-fA-F]{4})"')
PID_RE = re.compile(r'ATTRS\{idProduct\}=="([0-9a-fA-F]{4})"')
IF_RE = re.compile(r'(?:ENV\{\.MM_USBIFNUM\}|ATTRS\{bInterfaceNumber\})=="([0-9a-fA-F]{2})"')
# В udev-правилах ENV-присваивание использует один знак '=', а сравнение — '=='.
PORT_ROLE_RE = re.compile(r'ENV\{ID_MM_PORT_TYPE_([A-Z0-9_]+)\}="1"')
PORT_IGNORE_RE = re.compile(r'ENV\{ID_MM_PORT_IGNORE\}="1"')
QUIRK_RE = re.compile(r'ENV\{ID_MM_([A-Z0-9_]+)\}="([^"]*)"')

COLUMNS = ("vid", "pid", "family", "at_if", "ppp_if", "ignore_if", "quirks", "source")
# 05c6 — общий Qualcomm VID, 8087 встречается у Fibocom и Telit: семейный
# профиль по одному VID для них неоднозначен.
AMBIGUOUS_VIDS = {"05c6", "8087"}

# Наблюдение на реальном Huawei E1550 (12d1:1001): модемный/PPP-порт — if #0
# (ttyUSB0); if #2 отвечает на AT, но PPP по нему не поднимается (LCP timeout).
LOCAL_OBSERVED = (
    ("12d1", "1001", "huawei", "00", "", "", "strict-at-if,soft-reset-on-dial-fail", "local-observed"),
    # ZXIC MF833R (19d2:1405) на ГУ: RNDIS-модем (eth1), AT/PPP-портов по профилю нет.
    ("19d2", "1405", "zte", "", "", "", "", "local-observed"),
)


def new_row():
    return {
        "family": set(), "at": set(), "sec": set(), "ppp": set(),
        "ignore": set(), "quirks": set(), "src": set(),
    }


def parse_rules(rules_dir):
    rows = collections.defaultdict(new_row)
    for family in FAMILIES:
        files = sorted(glob.glob(os.path.join(rules_dir, family, "*.rules")))
        if not files:
            raise SystemExit("нет правил ModemManager для семейства %s в %s" % (family, rules_dir))
        for path in files:
            src = "%s/%s" % (family, os.path.basename(path))
            with open(path, encoding="utf-8") as f:
                for raw in f:
                    line = raw.strip()
                    if not line or line.startswith("#"):
                        continue
                    mv, mp = VID_RE.search(line), PID_RE.search(line)
                    if not mv or not mp:
                        continue
                    vid, pid = mv.group(1).lower(), mp.group(1).lower()
                    row = rows[(vid, pid)]
                    row["family"].add(family)
                    row["src"].add(src)
                    mi = IF_RE.search(line)
                    ifn = mi.group(1).lower() if mi else None
                    mr = PORT_ROLE_RE.search(line)
                    if mr and ifn:
                        role = mr.group(1)
                        if role == "AT_PRIMARY":
                            row["at"].add(ifn)
                        elif role == "AT_SECONDARY":
                            row["sec"].add(ifn)
                        elif role == "AT_PPP":
                            row["ppp"].add(ifn)
                    if PORT_IGNORE_RE.search(line):
                        if ifn:
                            row["ignore"].add(ifn)
                        elif 'KERNEL=="cdc-wdm*"' in line:
                            row["quirks"].add("ignore-cdc-wdm")
                        elif 'SUBSYSTEM=="net"' in line:
                            row["quirks"].add("ignore-net")
                        else:
                            row["quirks"].add("port-ignore")
                    for key, value in QUIRK_RE.findall(line):
                        if key == "PORT_IGNORE" or key.startswith("PORT_TYPE_"):
                            continue
                        quirk = key.lower().replace("_", "-")
                        if value != "1":
                            quirk += "=" + value
                        row["quirks"].add(quirk)
    return rows


def add_observed(rows):
    for vid, pid, family, at_if, ppp_if, ignore_if, quirks, src in LOCAL_OBSERVED:
        row = rows[(vid, pid)]
        row["family"].add(family)
        row["src"].add(src)
        if at_if:
            row["at"].add(at_if)
        if ppp_if:
            row["ppp"].add(ppp_if)
        if ignore_if:
            row["ignore"].update(ignore_if.split(","))
        if quirks:
            row["quirks"].update(quirks.split(","))


def first(values):
    return sorted(values)[0] if values else ""


def dash(value):
    return value if value else "-"


def render(rows):
    lines = [
        "# EvoDeck modem profiles; generated by scripts/gen-modem-profiles.py.",
        "# Source: ModemManager src/plugins/<family>/*.rules (GPL-2.0-or-later), data only.",
        "# Columns: " + "\t".join(COLUMNS) + ".",
        "# Empty fields are written as '-' (shell read collapses empty tab fields).",
        "# at_if/ppp_if/ignore_if are USB interface numbers in hex (bInterfaceNumber).",
        "# quirks: normalized ID_MM_* flags; device-ignore also excludes the device.",
        "# Row 12d1:1001 is local-observed (Huawei E1550, if #0 is modem/PPP; PPP on #2 fails LCP).",
        "# Row 19d2:1405 is local-observed (ZXIC MF833R: RNDIS net modem, no AT/PPP ports).",
        "# Huawei class-based AT roles (no VID:PID) are not imported; fallback AT scan covers them.",
    ]
    vendors = collections.defaultdict(set)
    for (vid, pid), row in sorted(rows.items()):
        families = sorted(row["family"])
        if len(families) != 1:
            raise SystemExit("конфликт семейств для %s:%s: %s" % (vid, pid, ",".join(families)))
        family = families[0]
        for v in {vid}:
            vendors[v].add(family)
        at_if = first(row["at"] or row["sec"])
        ppp_if = first(row["ppp"])
        fields = (
            vid, pid, family, at_if, ppp_if,
            ",".join(sorted(row["ignore"])),
            ",".join(sorted(row["quirks"])),
            ";".join(sorted(row["src"])),
        )
        lines.append("\t".join(dash(f) for f in fields))
    # Семейные профили для VID без точного совпадения; при неоднозначном VID
    # (8087, 05c6) не добавляем, чтобы не приписать чужое семейство.
    for vid, families in sorted(vendors.items()):
        if vid in AMBIGUOUS_VIDS or len(families) != 1:
            continue
        family = next(iter(families))
        if any(pid == "*" for (v, pid) in rows if v == vid):
            continue
        lines.append("\t".join((vid, "*", family, "-", "-", "-", "-", family + "/*.rules (family)")))
    return "\n".join(lines) + "\n"


def main():
    here = os.path.dirname(os.path.abspath(__file__))
    repo = os.path.dirname(here)
    ap = argparse.ArgumentParser()
    ap.add_argument("--rules", default=os.path.join(repo, "third_party/modemmanager/rules"),
                    help="снимок правил ModemManager (src/plugins/<family>/*.rules)")
    ap.add_argument("--out", default=os.path.join(repo, "client/app/src/main/assets/evodeck/evo-modem-profiles.tsv"))
    args = ap.parse_args()
    rows = parse_rules(args.rules)
    add_observed(rows)
    text = render(rows)
    with open(args.out, "w", encoding="utf-8", newline="\n") as f:
        f.write(text)
    exact = sum(1 for (v, p) in rows if p != "*")
    family = len(text.splitlines()) - sum(1 for l in text.splitlines() if l.startswith("#")) - exact
    print("OK %s: exact=%d family=%d" % (args.out, exact, family))


if __name__ == "__main__":
    main()
