#!/usr/bin/env python3
"""Verify the surrounding vendor ARM64 contracts for P13..P20.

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
  P16  tcpc_class:pd_process_event_com+0x31c
       cmp w8, #8 (+0x2f0) -> ldrb w9, [x19, #0x3e] (+0x300)
       -> ldrb w8, [x19, #0x6e] (+0x31c) -> tbnz w8, #5 (+0x324),
       redirect tail +0x98c = strb w8, [x19, #0x3d], +0x990 = mov w0, #1,
       plus pd_hw_msg_name[7/8] and pe_state_name enum indices.
  P17  pd_cp_manager:pdm_check_condition+0x29c
       TUNE single-master SC8551 continuation when slave drops out at low current.
  P18  pd_cp_manager:pdm_main_sm+0x1018
       INIT_VBUS request current cap before adapter_dev_set_cap_xm.
  P19  pd_cp_manager:pdm_main_sm+0xf7c
       vbatt_step ramp thresholds (cmp w9, #0x190 / #0xc8) feeding str w9, [x19, #0x284].
  P20  pd_cp_manager:pdm_main_sm+0xd8c
       ibatt_step headroom thresholds (cmp w8, w9 / #0xfa0) feeding str w8, [x19, #0x280],
       plus cp_work_mode (+0x2d0) and bypass_enable (+0x22a) guards.
"""
import argparse
import struct
import sys
from pathlib import Path

from elftools.elf.relocation import RelocationSection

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


def read_str_array(mod: Module, sym_name: str) -> dict[int, str]:
    syms = [s for s in mod.symtab.iter_symbols()
            if s.name == sym_name and isinstance(s["st_shndx"], int)]
    if len(syms) != 1:
        raise SystemExit(f"{mod.path.name}: expected 1 symbol {sym_name}, got {len(syms)}")
    s = syms[0]
    ro_idx = s["st_shndx"]
    base = s["st_value"]
    out: dict[int, str] = {}
    for sec in mod.elf.iter_sections():
        if isinstance(sec, RelocationSection) and sec["sh_info"] == ro_idx:
            link = mod.elf.get_section(sec["sh_link"])
            for r in sec.iter_relocations():
                if base <= r["r_offset"] < base + s["st_size"]:
                    tsym = link.get_symbol(r["r_info_sym"])
                    tsec = mod.elf.get_section(tsym["st_shndx"])
                    toff = tsym["st_value"] + r["r_addend"]
                    raw = tsec.data()
                    end = raw.index(b"\x00", toff)
                    out[(r["r_offset"] - base) // 8] = raw[toff:end].decode("ascii", "replace")
    return out


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--fixtures", type=Path, default=ROOT / "tests/fixtures/vendor")
    ap.add_argument("--def", dest="def_path", type=Path, default=ROOT / "kernel/patchpoints.def")
    ap.add_argument("--p13-bias", type=int, default=0)
    ap.add_argument("--p14-bias", type=int, default=0)
    ap.add_argument("--p15-bias", type=int, default=0)
    ap.add_argument("--p16-bias", type=int, default=0)
    ap.add_argument("--p17-bias", type=int, default=0)
    ap.add_argument("--p18-bias", type=int, default=0)
    ap.add_argument("--p19-bias", type=int, default=0)
    ap.add_argument("--p20-bias", type=int, default=0)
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

    # P16: TX_DISCARD rescue during Soft_Reset -> SNK_WAIT_CAP (+0x98c = p16_off + 0x670)
    tcpc = Module(args.fixtures / "tcpc_class.ko")
    pe = tcpc.functions("pd_process_event_com")[0]
    p16_off = pts["P16"]["offset"] + args.p16_bias
    require(tcpc, pe, p16_off - 0x2c, 0x7100211f, "P16 cmp w8, #8")
    require(tcpc, pe, p16_off - 0x1c, 0x3940fa69, "P16 ldrb w9, [x19, #0x3e]")
    require(tcpc, pe, p16_off, 0x3941ba68, "P16 ldrb w8, [x19, #0x6e]")
    require(tcpc, pe, p16_off + 0x8, 0x372814e8, "P16 tbnz w8, #5 (HRESET)")
    require(tcpc, pe, p16_off + 0x670, 0x3900f668, "P16 tail strb w8, [x19, #0x3d]")
    require(tcpc, pe, p16_off + 0x674, 0x52800020, "P16 tail mov w0, #1")

    hw_names = read_str_array(tcpc, "pd_hw_msg_name")
    for idx, want in ((7, "tx_err"), (8, "discard")):
        if hw_names.get(idx) != want:
            raise SystemExit(f"FAIL pd_hw_msg_name[{idx}]={hw_names.get(idx)!r}, want {want!r}")

    pe_names = read_str_array(tcpc, "pe_state_name")
    want_pe = {
        29: "SNK_DISC",
        30: "SNK_WAIT_CAP",
        31: "SNK_EVA_CAP",
        32: "SNK_SEL_CAP",
        33: "SNK_TRANS_SINK",
        34: "SNK_READY",
        35: "SNK_HRESET",
        39: "SNK_SEND_SRESET",
        40: "SNK_SRESET",
        145: "SEND_SRESET_TX",
        146: "RECV_SRESET_TX",
        147: "SEND_SRESET_STANDBY",
    }
    for idx, want in want_pe.items():
        if pe_names.get(idx) != want:
            raise SystemExit(f"FAIL pe_state_name[{idx}]={pe_names.get(idx)!r}, want {want!r}")

    # P17: TUNE single-master continuation when slave pump drops out at low current
    p17_off = pts["P17"]["offset"] + args.p17_bias
    require(pdm, cc, p17_off - 0x18, 0xb9421a61, "P17 ldr w1, [x19, #0x218]")
    require(pdm, cc, p17_off - 0x14, 0x71000c3f, "P17 cmp w1, #3 (TUNE)")
    require(pdm, cc, p17_off - 0x0c, 0x39489a62, "P17 ldrb w2, [x19, #0x226] (master_en)")
    require(pdm, cc, p17_off - 0x08, 0x34000622, "P17 cbz w2, hold")
    require(pdm, cc, p17_off - 0x04, 0x3948a268, "P17 ldrb w8, [x19, #0x228] (slave_en)")
    require(pdm, cc, p17_off, 0x340005e8, "P17 cbz w8, hold")
    require(pdm, cc, p17_off + 0x04, 0xb9400368, "P17 next insn overwrites w8")

    # P18: INIT_VBUS step request current cap before adapter_dev_set_cap_xm
    p18_off = pts["P18"]["offset"] + args.p18_bias
    require(pdm, sm, p18_off - 0x08, 0x1a8bb103, "P18 csel w3, w8, w11, lt")
    require(pdm, sm, p18_off - 0x04, 0x7100119f, "P18 cmp w12, #4 (APDO)")
    require(pdm, sm, p18_off, 0xb9029263, "P18 str w3, [x19, #0x290]")
    require(pdm, sm, p18_off + 0x04, 0x540003a1, "P18 b.ne skip")
    require(pdm, sm, p18_off + 0x10, 0x52800061, "P18 mov w1, #3")

    # P19: high-voltage vbatt_step ramp thresholds before P13
    p19_off = pts["P19"]["offset"] + args.p19_bias
    require(pdm, sm, p19_off - 0x0c, 0xb9426269, "P19 ldr w9, [x19, #0x260] (vbatt)")
    require(pdm, sm, p19_off - 0x04, 0x4b090329, "P19 sub w9, w25, w9")
    require(pdm, sm, p19_off, 0x7106413f, "P19 cmp w9, #0x190 (400 mV)")
    require(pdm, sm, p19_off + 0x04, 0x5400006d, "P19 b.le +0xf8c")
    require(pdm, sm, p19_off + 0x08, 0x528000a9, "P19 mov w9, #5")
    require(pdm, sm, p19_off + 0x0c, 0x14000070, "P19 b +0x1148 (store vbatt_step)")
    require(pdm, sm, p19_off + 0x10, 0x7103213f, "P19 cmp w9, #0xc8 (200 mV)")
    require(pdm, sm, p19_off + 0x14, 0x5400006d, "P19 b.le +0xf9c")
    require(pdm, sm, p19_off + 0x18, 0x52800049, "P19 mov w9, #2")
    require(pdm, sm, p19_off + 0x1c, 0x1400006c, "P19 b +0x1148 (store vbatt_step)")
    require(pdm, sm, p19_off + 0x20, 0x7100153f, "P19 -> P13 cmp w9, #5")
    require(pdm, sm, p19_off + 0x1cc, 0xb9028669, "P19 str w9, [x19, #0x284] (vbatt_step)")

    # P20: low-FCC ibatt_step ramp thresholds (+0x22a bypass_enable & +0x2d0 cp_work_mode)
    p20_off = pts["P20"]["offset"] + args.p20_bias
    require(pdm, sm, p20_off - 0x144, 0xb942d268, "P20 ldr w8, [x19, #0x2d0] (cp_work_mode)")
    require(pdm, sm, p20_off - 0x134, 0x7100051f, "P20 cmp w8, #1 (2:1 mode)")
    require(pdm, sm, p20_off - 0x12c, 0x7100011f, "P20 cmp w8, #0 (4:1 mode)")
    require(pdm, sm, p20_off - 0xb4, 0x3948aa69, "P20 ldrb w9, [x19, #0x22a] (bypass_enable)")
    require(pdm, sm, p20_off - 0x18, 0x4b0a03e8, "P20 neg w8, w10 (-ibatt)")
    require(pdm, sm, p20_off - 0x14, 0x4b0b012b, "P20 sub w11, w9, w11 (fcc - gap)")
    require(pdm, sm, p20_off - 0x10, 0x6b08017f, "P20 cmp w11, w8")
    require(pdm, sm, p20_off - 0x0c, 0x540003ad, "P20 b.le +0xdf4 (excludes <=0)")
    require(pdm, sm, p20_off - 0x08, 0x0b0a0168, "P20 add w8, w11, w10 (ibatt headroom)")
    require(pdm, sm, p20_off - 0x04, 0x5282ee09, "P20 mov w9, #0x1770 (6000 mA)")
    require(pdm, sm, p20_off, 0x6b09011f, "P20 cmp w8, w9")
    require(pdm, sm, p20_off + 0x04, 0x54000c0d, "P20 b.le +0xf10")
    require(pdm, sm, p20_off + 0x08, 0x528000a8, "P20 mov w8, #5")
    require(pdm, sm, p20_off + 0x0c, 0x14000076, "P20 b +0xf70 (store ibatt_step)")
    require(pdm, sm, p20_off + 0x184, 0x713e811f, "P20 cmp w8, #0xfa0 (4000 mA)")
    require(pdm, sm, p20_off + 0x188, 0x52800028, "P20 mov w8, #1")
    require(pdm, sm, p20_off + 0x18c, 0x1a88d508, "P20 cinc w8, w8, gt")
    require(pdm, sm, p20_off + 0x190, 0x14000015, "P20 b +0xf70 (store ibatt_step)")
    require(pdm, sm, p20_off + 0x1e8, 0xb9028268, "P20 str w8, [x19, #0x280] (ibatt_step)")

    print("stability contract verified (P13, P14, P15, P16, P17, P18, P19, P20)")


if __name__ == "__main__":
    main()
