#!/usr/bin/env python3
"""Pair every TUNE request in a kernel log with the PDM sample that preceded it.

  pd_request_stats.py klog.txt [...]            one line per TUNE request, then a summary
  pd_request_stats.py --events klog.txt [...]   only the requests that did not return 0

For each "[XMCHG_PDM] tune PDO vbus=R, ibus=I" the last "[XMCHG_PDM] mt6375 vbus=" sample
gives the measured master CP VBUS and total IBUS; the following "[pd_set_cap_xm] type:3"
line gives the raw TCPM return code (tcp_dpm_return_code, see device/pd-softreset.md).
gap = request - master_cp_vbus (mV), the margin the P7 clamp allows.
"""
import argparse
import re
import sys
from collections import Counter
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
TS =r"^\[\s*(\d+\.\d+)\]\s*"
SAMPLE = re.compile(TS + r"\[XMCHG_PDM\] mt6375 vbus= *\d+, master_vbus=(\d+), master_ibus=(-?\d+),"
                    r".*?total_ibus=(-?\d+), master_enable=(\d), slave_enable=(\d)")
TUNE = re.compile(TS + r"\[XMCHG_PDM\] tune PDO vbus=(\d+), ibus=(\d+)")
RESULT = re.compile(TS + r"\[pd_set_cap_xm\] type:(\d) mV:(\d+) mA:(\d+) ret:(-?\d+)")
SRESET = re.compile(TS + r"pd_tcp_notifier_call: tcpc received soft reset")


def requests(path):
    """Yield dicts for TUNE requests (type 3 following a 'tune PDO' line)."""
    sample = None
    pending = None
    sreset_at = None
    for line in open(path, encoding="utf-8", errors="replace"):
        m = SAMPLE.match(line)
        if m:
            sample = dict(t=float(m[1]), vbus=int(m[2]), ibus=int(m[4]),
                          en=(int(m[5]), int(m[6])))
            continue
        m = TUNE.match(line)
        if m:
            pending = dict(t=float(m[1]), req=int(m[2]), ma=int(m[3]), sample=sample)
            sreset_at = None
            continue
        m = SRESET.match(line)
        if m and pending:
            sreset_at = float(m[1])
            continue
        m = RESULT.match(line)
        if m and pending and m[2] == "3" and int(m[3]) == pending["req"]:
            pending.update(ret=int(m[5]), t_ret=float(m[1]), sreset=sreset_at, file=path)
            yield pending
            pending = None


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--events", action="store_true")
    ap.add_argument("logs", nargs="+")
    args = ap.parse_args()
    rets = Counter()
    gaps = {}
    for path in args.logs:
        for r in requests(path):
            s = r["sample"]
            gap = r["req"] - s["vbus"] if s else None
            rets[r["ret"]] += 1
            if gap is not None:
                gaps.setdefault(r["ret"] == 0, []).append(gap)
            if args.events and r["ret"] == 0:
                continue
            sr = f" sreset_notice=+{(r['sreset'] - r['t']) * 1000:.0f}ms" if r["sreset"] else ""
            print(f"{path}:{r['t']:.3f} req={r['req']} cp_vbus={s['vbus'] if s else '-'} "
                  f"ibus={s['ibus'] if s else '-'} gap={gap} ret={r['ret']}{sr}")
    print("returns:", dict(sorted(rets.items())))
    for ok, g in sorted(gaps.items()):
        g.sort()
        print(f"{'accepted' if ok else 'failed  '} n={len(g)} gap min={g[0]} median={g[len(g) // 2]} "
              f"p95={g[int(len(g) * 0.95)]} max={g[-1]}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
