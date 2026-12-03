#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-2.0
"""Convert a k50_ui_capture.sh recording into the JSON the UI prototype replays.

Usage: python -I capture_to_json.py CAPTURE.txt OUT.json
"""
import json
import re
import sys

B = "/sys/class/power_supply/battery/"
CPM = "/sys/class/power_supply/cp_master/"
CPS = "/sys/class/power_supply/cp_slave/"
PDM = "/sys/devices/platform/pd_cp_manager/"
C = "/sys/kernel/cpfix/"
P = "/sys/module/cpfix/parameters/"
AD = "/sys/class/Charging_Adapter/pd_adapter/"

# sample field -> (path, scale): integer nodes
INTS = {
    "vbatMv": (B + "voltage_now", 1 / 1000),
    "ibatMa": (B + "current_now", -1 / 1000),  # positive while charging
    "tempDc": (B + "temp", 1),
    "soc": (B + "capacity", 1),
    "ccvMv": (B + "constant_charge_voltage", 1),
    "cccMa": (B + "constant_charge_current", 1),
    "thermalLevel": (B + "charge_control_limit", 1),
    "cpmVbusMv": (CPM + "cp_vbus", 1),
    "cpmIbusMa": (CPM + "cp_ibus", 1),
    "cpsVbusMv": (CPS + "cp_vbus", 1),
    "cpsIbusMa": (CPS + "cp_ibus", 1),
    "reqVbusMv": (PDM + "request_vbus", 1),
    "reqIbusMa": (PDM + "request_ibus", 1),
    "fccEffMa": (C + "fcc_effective", 1),
    "thermalActive": (C + "thermal_active", 1),
    "cpfixTempDc": (C + "batt_temp", 1),
    "fvEffMv": (C + "fv_effective", 1),
    "online": ("/sys/class/power_supply/usb/online", 1),
}
# key=value status nodes
KV = {"softreset": C + "softreset", "pdRecovery": C + "pd_recovery",
      "sourceLimit": C + "source_limit", "startup": C + "startup", "tcpcRx": C + "tcpc_rx"}
KV_RE = re.compile(r"(\w+)=(\S+)")


def num(s):
    try:
        return int(s, 0)
    except ValueError:
        return s


def parse(path):
    static, patches, samples = {}, [], []
    cur, section = None, None
    with open(path, encoding="utf-8", errors="replace") as f:
        for line in f:
            line = line.rstrip("\n")
            if line.startswith("#"):
                tag = line[1:]
                if tag in ("static", "patches"):
                    section = tag
                elif tag == "end":
                    section = None
                else:
                    section = "sample"
                    cur = {"_t": int(tag)}
                    samples.append(cur)
                continue
            if section == "patches":
                if line.strip():
                    patches.append(line.split())
                continue
            k, sep, v = line.partition("=")
            if not sep:
                continue
            (static if section == "static" else cur)[k] = v.strip()
    return static, patches, samples


def convert(static, patches, samples):
    t0 = samples[0]["_t"] if samples else 0
    out_samples = []
    for s in samples:
        o = {"t": (s["_t"] - t0) / 1000}
        for name, (p, scale) in INTS.items():
            v = s.get(p, "")
            o[name] = round(int(v) * scale) if re.fullmatch(r"-?\d+", v) else None
        clamp = s.get(C + "clamp", "").split()
        o["clamp"] = dict(zip(("vbusMv", "ibusMa", "reqMv", "boundMv"), map(int, clamp))) if len(clamp) == 4 else None
        for name, p in KV.items():
            o[name] = {k: num(v) for k, v in KV_RE.findall(s.get(p, ""))}
        out_samples.append(o)
    params = {k[len(P):]: int(v) for k, v in static.items() if k.startswith(P) and re.fullmatch(r"\d+", v)}
    def pdo_set(v):
        return re.fullmatch(r"(0x)?[0-9a-fA-F]+", v) is not None and int(v, 16) != 0

    pdos = [v for v in (static.get(AD + f"pdo{n}", "") for n in range(1, 8)) if pdo_set(v)]
    return {
        "version": static.get(C + "version", ""),
        "pdos": pdos,
        "params": params,
        "patches": [dict(zip(("id", "target", "addr", "expected", "actual", "state", "hits"), p))
                    for p in patches if len(p) == 7],
        "samples": out_samples,
    }


def main():
    if len(sys.argv) != 3:
        sys.exit(__doc__)
    data = convert(*parse(sys.argv[1]))
    with open(sys.argv[2], "w", encoding="utf-8", newline="\n") as f:
        json.dump(data, f, ensure_ascii=False, indent=1)
    s = data["samples"]
    print(f"{len(s)} samples, {s[-1]['t'] if s else 0:.0f} s, {len(data['pdos'])} pdos, "
          f"{len(data['params'])} params, {len(data['patches'])} patches")


if __name__ == "__main__":
    main()
