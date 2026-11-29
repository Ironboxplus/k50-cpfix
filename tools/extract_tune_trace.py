#!/usr/bin/env python3
"""Reduce a device kernel log to the PDM/PD events the source-limit tests replay.

  extract_tune_trace.py <klog> [--from T] [--to T] > trace.csv

One row per event, time in ms (integer, from the dmesg stamp):
  M,t,master_vbus_mV,total_ibus_mA      [XMCHG_PDM] mt6375 ... master_vbus=, total_ibus=
  R,t,mV,mA,ret                         [pd_set_cap_xm] type:3 (PDM APDO request, raw TCPM code)
  S,t,from,to                           [XMCHG_PDM] state change (ENTRY/INIT_VBUS/ENABLE_CP/TUNE/EXIT)
  E,t,kind[,arg]                        sreset_recv | hreset | pd_state,N | flag_hold | adapter_error
Lines are taken as they are; nothing is interpolated.
"""
import argparse
import re
import sys

STAMP = re.compile(r"^\[\s*(\d+)\.(\d{6})\]")
MEAS = re.compile(r"\[XMCHG_PDM\] mt6375 vbus=.*master_vbus=(-?\d+),.*total_ibus=(-?\d+),")
REQ = re.compile(r"\[pd_set_cap_xm\] type:3 mV:(-?\d+) mA:(-?\d+) ret:(-?\d+)")
STATE = re.compile(r"\[XMCHG_PDM\] state change:PD_PM_STATE_(\w+) -> PD_PM_STATE_(\w+)")
EVENTS = [
    (re.compile(r"tcpc received soft reset"), "sreset_recv"),
    (re.compile(r"PD Notify HardReset"), "hreset"),
    (re.compile(r"PDM_SM_HOLD state = \d+, pd_soft_reset=1"), "flag_hold"),
    (re.compile(r"\[XMCHG_PDM\] MTK_ADAPTER_ERROR"), "adapter_error"),
]
PDSTATE = re.compile(r"pd_tcp_notifier_call pd state = (\d+)")


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("log")
    ap.add_argument("--from", dest="t0", type=float, default=0)
    ap.add_argument("--to", dest="t1", type=float, default=1e12)
    args = ap.parse_args()
    out = sys.stdout
    with open(args.log, encoding="utf-8", errors="replace") as f:
        for line in f:
            m = STAMP.match(line)
            if not m:
                continue
            t = int(m.group(1)) * 1000 + int(m.group(2)) // 1000
            if not args.t0 * 1000 <= t <= args.t1 * 1000:
                continue
            if (m2 := MEAS.search(line)):
                out.write(f"M,{t},{m2.group(1)},{m2.group(2)}\n")
            elif (m2 := REQ.search(line)):
                out.write(f"R,{t},{m2.group(1)},{m2.group(2)},{m2.group(3)}\n")
            elif (m2 := STATE.search(line)):
                out.write(f"S,{t},{m2.group(1)},{m2.group(2)}\n")
            elif (m2 := PDSTATE.search(line)):
                out.write(f"E,{t},pd_state,{m2.group(1)}\n")
            else:
                for rx, kind in EVENTS:
                    if rx.search(line):
                        out.write(f"E,{t},{kind}\n")
                        break


if __name__ == "__main__":
    main()
