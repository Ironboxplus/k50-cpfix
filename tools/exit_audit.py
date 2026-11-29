#!/usr/bin/env python3
"""List every way the charge pump left TUNE in saved kernel logs, and who handles it.

  exit_audit.py <log> [<log> ...]

A TUNE session starts at "state change:... -> PD_PM_STATE_TUNE" and ends at the next
PDM state change: "TUNE -> X" (printed by the vendor) or any other change (silent:
the state was written without the vendor's print, e.g. the startup guard's RECOVER).
The lines of the 2.5 s before the end classify it, first match wins (see RULES).
An exit seen with the same time stamp in an earlier log is counted once.
"""
import re
import sys
from collections import Counter, OrderedDict

STAMP = re.compile(r"^\[\s*(\d+\.\d{6})\]")
STATE = re.compile(r"state change:PD_PM_STATE_(\w+) -> PD_PM_STATE_(\w+)")
REQ = re.compile(r"\[pd_set_cap_xm\] type:3 mV:(\d+) mA:(\d+) ret:(-?\d+)")
IBUS = re.compile(r"total_ibus=(-?\d+)")

# (reason, handled-by, test on the window text and the last TUNE request code)
RULES = [
    ("unplug (pd state 0)", "vendor, correct", lambda w, c: "pd state = 0" in w),
    ("taper charge done (CV, end of CP charging)", "vendor, correct", lambda w, c: "taper charge done" in w),
    ("soft reset + TCPM hard reset", "not fixable in PDM (TCPM resets VBUS); PD backstop after",
     lambda w, c: "HardReset" in w),
    ("pd_soft_reset flag HOLD", "P11c (0.2.36)", lambda w, c: "pd_soft_reset=1" in w),
    ("request ret 12 (received soft reset)", "P11b + P11c for the flag HOLD next cycle (0.2.36)",
     lambda w, c: "MTK_ADAPTER_ERROR" in w and c == 12),
    ("request ret 11 (sent soft reset)", "P11b (+ P11c if the flag is set) (0.2.36)",
     lambda w, c: "MTK_ADAPTER_ERROR" in w and c == 11),
    ("request failed, other code", "not handled (vendor EXIT)", lambda w, c: "MTK_ADAPTER_ERROR" in w),
    ("pumps enabled but not switching (HOLD cp_enable)",
     "vendor HOLD; startup guard (default on since 0.2.35) RECOVERs it earlier",
     lambda w, c: "cp_enable=" in w),
    ("target FCC below CP threshold (HOLD for fcc)", "vendor, correct (taper/thermal/cap)",
     lambda w, c: "PDM_SM_HOLD for fcc" in w),
    ("SOC/JEITA/input_suspend/other HOLD", "vendor, correct", lambda w, c: "PDM_SM_HOLD" in w),
    ("failed to tune VBUS", "vendor INIT ramp limit", lambda w, c: "failed to tune VBUS" in w),
]


def audit(path):
    lines = []
    with open(path, encoding="utf-8", errors="replace") as f:
        for line in f:
            m = STAMP.match(line)
            if m:
                lines.append((float(m.group(1)), line.rstrip("\n")))
    exits = []
    in_tune = False
    code = None
    ibus = None
    for i, (t, line) in enumerate(lines):
        if (m := REQ.search(line)) and in_tune:
            code = int(m.group(3))
        if (m := IBUS.search(line)):
            ibus = int(m.group(1))
        m = STATE.search(line)
        if not m:
            continue
        if m.group(2) == "TUNE" and m.group(1) != "TUNE":
            in_tune, code = True, None
            continue
        printed = m.group(1) == "TUNE"
        if not in_tune and not printed:     # a log may start inside TUNE
            continue
        in_tune = False
        # a silent exit is only seen at the next printed change: look further back
        back = 2.5 if printed else 5.0
        j = i
        window = []
        while j >= 0 and lines[j][0] >= t - back and lines[j][0] <= t + 0.05:
            window.append(lines[j][1])
            j -= 1
        # a soft reset / hard reset may be logged just after the request line
        k = i + 1
        while k < len(lines) and lines[k][0] <= t + 0.05:
            window.append(lines[k][1])
            k += 1
        w = "\n".join(window)
        reason, by = ("silent exit, no cause logged", "unknown")
        for r, h, test in RULES:
            if test(w, code):
                reason, by = r, h
                break
        if not printed:
            reason += " [no TUNE->X print]"
        # a request ended by a soft reset may still be followed by the TCPM's own hard reset
        after = "\n".join(l for tt, l in lines[i + 1:i + 400] if tt <= t + 1.0)
        if reason.startswith("request ret 1") and "HardReset" in after:
            reason += ", then TCPM hard reset"
            by = "P11b keeps TUNE, but PE is lost: pumps off next cycle; PD backstop"
        exits.append((t, reason, by, code, ibus, line.split("] ", 1)[-1][:60]))
    return exits


def main():
    seen = set()
    total = OrderedDict()
    for path in sys.argv[1:]:
        rows = audit(path)
        print(f"== {path}: {len(rows)} TUNE exits")
        for t, reason, by, code, ibus, txt in rows:
            key = (round(t, 3), reason)
            dup = key in seen
            seen.add(key)
            print(f"  {t:14.6f} {'(dup) ' if dup else ''}{reason:45} code={code} ibus={ibus} | {by}")
            if not dup:
                total.setdefault((reason, by), 0)
                total[(reason, by)] += 1
    print("\n| exit reason | count | handled by |\n|---|---|---|")
    for (reason, by), n in sorted(total.items(), key=lambda kv: -kv[1]):
        print(f"| {reason} | {n} | {by} |")


if __name__ == "__main__":
    main()
