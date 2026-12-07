#!/usr/bin/env python3
"""Verify the surrounding vendor AArch64 contracts for P13, P14, and P15.

  P13  pd_cp_manager:pdm_main_sm+0xf9c
       sub w9, w25, w9 (+0xf78) -> cmp w9, #5 (+0xf9c) -> cmn w9, #2 (+0xfac)
       -> tbz w9, #31 (+0x1140) leaving vbatt_step = 0 when w9 is set to 0.
  P14  pd_cp_manager:pdm_vbat_monitor_workfunc+0x60
       ldr w12, [x19, #0x328] (+0x50) -> cmp w12, #0x321 (+0x60)
       -> mov w11, #1 (+0x64) -> cinc w23, w11, lt (+0x68).
  P15  pd_cp_manager:pdm_check_condition+0x43c
       cbnz w1 (+0x430, ENTRY only) -> ldr w2, [x19, #0x260] (+0x434)
       -> add w3, w26, w20 (+0x438) -> cmp w2, w3 (+0x43c) -> b.le (+0x440),
       redirect target +0xc4 = mov w20, #1 (PDM_SM_HOLD).
"""
import argparse
import struct
import sys
from pathlib import Path

from elftools.elf.elffile import ELFFile

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "tools"))
from verify_patchpoints import Module, parse_def  # noqa: E402


def insn_at(mod: Module, sym, off: int) -> int:
    if off < 0 or off + 4 > sym["st_size"] or off % 4 != 0:
        raise SystemExit(f"{mod.path.name}:{sym.name}+{off:#x}: out of bounds / unaligned")
    sec = mod.elf.get_section(sym["st_shndx"])
    return struct.unpack_from("<I", sec.data(), sym["st_value"] + off)[0]


def require(mod: Module, sym, off: int, want: int, label: str) -> None:
    got = insn_at(mod, sym, off)
    if got != want:
        raise SystemExit(
            f"FAIL {label}: {mod.path.name}:{sym.name}+{off:#x} = {got:#010x}, expected {want:#010x}"
        )


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--fixtures", type=Path, default=ROOT / "tests/fixtures/vendor")
    ap.add_argument("--def", dest="def_path", type=Path, default=ROOT / "kernel/patchpoints.def")
    ap.add_argument("--p13-bias", type=int, default=0)
    ap.add_argument("--p14-bias", type=int, default=0)
    ap.add_argument("--p15-bias", type=int, default=0)
    args = ap.parse_args()

    pts = {p["id"]: p for p in parse_def(args.def_path)}
    pdm = Module(args.fixtures / "pd_cp_manager.ko")

    # P13: CV-knee hold band
    sm = pdm.functions("pdm_main_sm")[0]
    p13_off = pts["P13"]["offset"] + args.p13_bias
    require(pdm, sm, p13_off - 0x24, 0x4b090329, "P13 sub w9, w25, w9")
    require(pdm, sm, p13_off, 0x7100153f, "P13 cmp w9, #5")
    require(pdm, sm, p13_off + 0x10, 0x3100093f, "P13 cmn w9, #2")
    require(pdm, sm, p13_off + 0x1a4, 0x36f80069, "P13 tbz w9, #31")

    # P14: cycle_count soft-OVP retry penalty
    vm = pdm.functions("pdm_vbat_monitor_workfunc")[0]
    p14_off = pts["P14"]["offset"] + args.p14_bias
    require(pdm, vm, p14_off - 0x10, 0xb9432a6c, "P14 ldr w12, [x19, #0x328]")
    require(pdm, vm, p14_off, 0x710c859f, "P14 cmp w12, #0x321")
    require(pdm, vm, p14_off + 0x4, 0x5280002b, "P14 mov w11, #1")
    require(pdm, vm, p14_off + 0x8, 0x1a8ba577, "P14 cinc w23, w11, lt")

    # P15: stale-gauge ENTRY guard + HOLD target (+0xc4 = p15_off - 0x378)
    cc = pdm.functions("pdm_check_condition")[0]
    p15_off = pts["P15"]["offset"] + args.p15_bias
    require(pdm, cc, p15_off - 0xc, 0x35000241, "P15 cbnz w1 (ENTRY only)")
    require(pdm, cc, p15_off - 0x8, 0xb9426262, "P15 ldr w2, [x19, #0x260]")
    require(pdm, cc, p15_off - 0x4, 0x0b140343, "P15 add w3, w26, w20")
    require(pdm, cc, p15_off, 0x6b03005f, "P15 cmp w2, w3")
    require(pdm, cc, p15_off + 0x4, 0x540001cd, "P15 b.le")
    require(pdm, cc, p15_off - 0x378, 0x52800034, "P15 redirect mov w20, #1")

    print("stability contract verified (P13, P14, P15)")


if __name__ == "__main__":
    main()
