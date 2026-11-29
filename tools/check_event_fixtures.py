#!/usr/bin/env python3
"""Check the facts the P11 / startup-guard design relies on against the saved device logs.

tests/fixtures/logs/event_{a,b,c}.txt are unmodified excerpts of the 2026-11-29 charge log.
The C tests take their numbers from these files; this script checks that the files really
show what device/pd-softreset.md claims, so a later edit of either is caught.

  check_event_fixtures.py [--dir tests/fixtures/logs]
  check_event_fixtures.py --expect-code 11 --expect-fail     # negative control
"""
import argparse
import re
import sys
from pathlib import Path

from pd_request_stats import RESULT, ROOT, SAMPLE, SRESET, TS, requests

SINK = re.compile(TS + r"pd_tcp_notifier_call: sink vbus (\d+)mV (\d+)mA")
SC = re.compile(TS + r"\[XMCHG_SC8551_(MASTER|SLAVE)\], dump converter SC state Reg \[0A\] = 0x([0-9a-f]+)")
STATE = re.compile(TS + r"\[XMCHG_PDM\] state change:(\w+) -> (\w+)")
PDSTATE = re.compile(TS + r"rt-pd-manager .*pd state = (\d+)")
HRESET = re.compile(TS + r"PD Notify HardReset")

passed = failed = 0


def ok(cond, what):
    global passed, failed
    if cond:
        passed += 1
        print(f"ok   {what}")
    else:
        failed += 1
        print(f"FAIL {what}")


def lines(path, rx):
    out = []
    for line in open(path, encoding="utf-8", errors="replace"):
        m = rx.match(line)
        if m:
            out.append(m)
    return out


def after(ms, t):
    return [m for m in ms if float(m[1]) > t]


def event_a(path, code):
    sr = [r for r in requests(path) if r["ret"] != 0]
    ok(len(sr) == 1 and sr[0]["req"] == 9458 and sr[0]["ret"] == code, f"A: one failed TUNE request 9458 mV with raw code {code}")
    if not sr:
        return
    r = sr[0]
    ok(r["sreset"] is not None and 0 < r["t_ret"] - r["sreset"] < 0.001,
       "A: 'tcpc received soft reset' immediately before the result")
    t = r["sreset"] or r["t_ret"]
    sink = after(lines(path, SINK), t)
    ok(bool(sink) and int(sink[0][2]) == 9440 and int(sink[0][3]) == 4500 and float(sink[0][1]) - t < 0.05,
       "A: contract 9440 mV / 4500 mA re-established within 50 ms of the soft reset")
    samples = after(lines(path, SAMPLE), r["t_ret"])
    ok(bool(samples) and int(samples[0][4]) >= 2000 and samples[0][5] == samples[0][6] == "1",
       "A: next sample both pumps enabled, total IBUS >= 2000 mA")
    sc = after(lines(path, SC), r["t_ret"])[:2]
    ok(len(sc) == 2 and all(m[3] == "04" for m in sc), "A: both SC8551 0x0A = 0x04 (switching) after the soft reset")
    st = after(lines(path, STATE), r["t"])
    ok(bool(st) and st[0][2] == "PD_PM_STATE_TUNE" and st[0][3] == "PD_PM_STATE_EXIT",
       "A: vendor then left TUNE for EXIT (the behaviour P11 replaces)")


def event_b(path, code):
    reqs = [r for r in requests(path) if r["ret"] != 0]
    ok(bool(reqs) and reqs[0]["req"] == 10085 and reqs[0]["ret"] == code and reqs[0]["sreset"] is not None,
       f"B: TUNE request 10085 mV failed with raw code {code} after a received soft reset")
    if not reqs:
        return
    t = reqs[0]["t_ret"]
    res = after(lines(path, RESULT), t)
    ok(bool(res) and res[0][2] == "3" and int(res[0][3]) == 5000 and int(res[0][5]) == 13,
       "B: EXIT 5 V request returned 13 (TCP_DPM_RET_DROP_SENT_HRESET)")
    hr = after(lines(path, HRESET), t)
    ok(bool(hr), "B: PD Notify HardReset follows")
    sink = [m for m in after(lines(path, SINK), t) if float(m[1]) < float(hr[0][1])] if hr else []
    ok(not sink, "B: no sink contract between the soft reset and the hard reset")
    pds = after(lines(path, PDSTATE), t)
    ok([m[2] for m in pds][:2] == ["9", "2"], "B: pd state 9 (HARD_RESET) then 2 (TYPEC_ONLY_SNK)")
    later = [int(m[5]) for m in after(lines(path, RESULT), float(res[0][1]))] if res else []
    ok(bool(later) and all(v in (-16, 17, 25) for v in later),
       f"B: every later request fails with -16/17/25 ({len(later)} requests)")


def event_c(path):
    st = lines(path, STATE)
    tune = [m for m in st if m[3] == "PD_PM_STATE_TUNE"]
    ok(len(tune) == 1, "C: one entry into TUNE")
    if not tune:
        return
    t0 = float(tune[0][1])
    leave = [m for m in st if float(m[1]) > t0 and m[2] == "PD_PM_STATE_TUNE"]
    t1 = float(leave[0][1]) if leave else float("inf")
    sc = [m for m in lines(path, SC) if t0 < float(m[1]) < t1]
    ok(len(sc) >= 4 and not any(int(m[3], 16) & 0x04 for m in sc),
       f"C: no switching bit in any of {len(sc)} TUNE converter reads")
    ok(any(int(m[3], 16) & 0x10 for m in sc), "C: ERRORHI present during TUNE")


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--dir", type=Path, default=ROOT / "tests/fixtures/logs")
    ap.add_argument("--expect-code", type=int, default=12)
    ap.add_argument("--expect-fail", action="store_true", help="exit 0 only if some check failed")
    args = ap.parse_args()
    event_a(args.dir / "event_a.txt", args.expect_code)
    event_b(args.dir / "event_b.txt", args.expect_code)
    event_c(args.dir / "event_c.txt")
    print(f"passed {passed} failed {failed} total {passed + failed}")
    if args.expect_fail:
        print("negative control: " + ("rejected as expected" if failed else "accepted unexpectedly"))
        return 0 if failed else 1
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
