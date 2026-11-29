#!/usr/bin/env python3
"""Check the vendor code on which P11 (soft reset during TUNE) relies. No hash comparison.

  tcpc_class      a received Soft_Reset completes the pending blocking request with code 12
                  ("SReset1"), a sent one with 11 ("SReset0"); neither is retried inside TCPM
  mtk_pd_adapter  P11a sees that code and the request arguments; both fold into 4
  pd_cp_manager   P11b sits on the TUNE failure branch; a nonzero result other than 4
                  rejoins the success tail without storing the setpoint.
                  P11c sits on the pd_soft_reset test that pdm_check_condition makes
                  before every other HOLD reason; the flag is cached from
                  get_soft_reset_status each cycle and cleared by set_soft_reset_status(0)

  verify_sreset_contract.py
  verify_sreset_contract.py --sreset-code 11      # negative control: must fail
  verify_sreset_contract.py --p11b-bias -4        # negative control: must fail
  verify_sreset_contract.py --p11c-bias -4        # negative control: must fail
  verify_sreset_contract.py --p12-bias -4         # negative control: must fail
"""
import argparse
import struct

from elftools.elf.relocation import RelocationSection
from verify_patchpoints import Module, ROOT, parse_def
from verify_startup_contract import call, words


def branch_target(mod, symbol, offset):
    """Offset (from the symbol) targeted by B / B.cond / CBZ / TBZ at symbol+offset."""
    sym = mod.functions(symbol)[0]
    insn, = struct.unpack_from("<I", mod.elf.get_section(sym["st_shndx"]).data(), sym["st_value"] + offset)
    if insn >> 26 == 0b000101:                       # B
        imm, bits = insn & 0x3ffffff, 26
    elif insn >> 24 in (0x54, 0x34, 0x35, 0xb4, 0xb5):  # B.cond, CBZ/CBNZ
        imm, bits = (insn >> 5) & 0x7ffff, 19
    elif (insn >> 24) & 0x7e == 0x36:                # TBZ/TBNZ
        imm, bits = (insn >> 5) & 0x3fff, 14
    else:
        raise AssertionError(f"{symbol}+{offset:#x}: {insn:#010x} is not a branch")
    if imm & (1 << (bits - 1)):
        imm -= 1 << bits
    return offset + 4 * imm


def rodata_ref(mod, symbol, offset):
    """Addend of the .rodata relocation at symbol+offset."""
    sym = mod.functions(symbol)[0]
    addr = sym["st_value"] + offset
    for sec in mod.elf.iter_sections():
        if isinstance(sec, RelocationSection) and sec["sh_info"] == sym["st_shndx"]:
            table = mod.elf.get_section(sec["sh_link"])
            for r in sec.iter_relocations():
                if r["r_offset"] == addr:
                    target = table.get_symbol(r["r_info_sym"])
                    sec_name = mod.elf.get_section(target["st_shndx"]).name if isinstance(target["st_shndx"], int) else ""
                    assert sec_name == ".rodata", (symbol, hex(offset), sec_name)
                    return r["r_addend"]
    raise AssertionError(f"{symbol}+{offset:#x}: no relocation")


def ro_string(mod, addend):
    data = mod.elf.get_section_by_name(".rodata").data()
    return data[addend:data.index(b"\0", addend)].decode()


def string_table(mod, name):
    """Strings of a local `const char * const name[]` in .rodata."""
    sym = next(s for s in mod.symtab.iter_symbols() if s.name == name)
    lo, hi = sym["st_value"], sym["st_value"] + sym["st_size"]
    out = {}
    for sec in mod.elf.iter_sections():
        if isinstance(sec, RelocationSection) and sec["sh_info"] == sym["st_shndx"]:
            table = mod.elf.get_section(sec["sh_link"])
            for r in sec.iter_relocations():
                if lo <= r["r_offset"] < hi:
                    t = table.get_symbol(r["r_info_sym"])
                    data = mod.elf.get_section(t["st_shndx"]).data()
                    a = t["st_value"] + r["r_addend"]
                    out[(r["r_offset"] - lo) // 8] = data[a:data.index(b"\0", a)].decode()
    return [out[i] for i in range(len(out))]


def local_call(mod, symbol, offset, target):
    """symbol+offset is a CALL26 to the local function target (section-relative)."""
    sym = mod.functions(symbol)[0]
    tgt = mod.functions(target)[0]
    addr = sym["st_value"] + offset
    for sec in mod.elf.iter_sections():
        if isinstance(sec, RelocationSection) and sec["sh_info"] == sym["st_shndx"]:
            table = mod.elf.get_section(sec["sh_link"])
            for r in sec.iter_relocations():
                if r["r_offset"] == addr:
                    t = table.get_symbol(r["r_info_sym"])
                    assert r["r_info_type"] == 283 and t["st_shndx"] == tgt["st_shndx"] and \
                        t["st_value"] + r["r_addend"] == tgt["st_value"], (symbol, hex(offset))
                    print(f"ok {symbol}+{offset:#x} calls {target}")
                    return
    raise AssertionError(f"{symbol}+{offset:#x}: no relocation")


def untouched(mod, symbol, lo, hi, reg):
    """No instruction in [lo, hi) names reg in its Rd/Rt field (conservative: no write)."""
    sym = mod.functions(symbol)[0]
    data = mod.elf.get_section(sym["st_shndx"]).data()
    for off in range(lo, hi, 4):
        insn, = struct.unpack_from("<I", data, sym["st_value"] + off)
        assert insn & 0x1f != reg, f"{symbol}+{off:#x}: {insn:#010x} may write x{reg}"
    print(f"ok {symbol}+{lo:#x}..{hi:#x} does not write x{reg}")


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--sreset-code", type=int, default=12)
    ap.add_argument("--p11b-bias", type=int, default=0)
    ap.add_argument("--p11c-bias", type=int, default=0)
    ap.add_argument("--p12-bias", type=int, default=0)
    args = ap.parse_args()
    fx = ROOT / "tests/fixtures/vendor"
    tcpc = Module(fx / "tcpc_class.ko")
    pda = Module(fx / "mtk_pd_adapter.ko")
    pdm = Module(fx / "pd_cp_manager.ko")
    code = args.sreset_code

    # tcpc_class: the code and its name.
    names = string_table(tcpc, "bk_event_ret_name")
    assert len(names) == 27 and names[code] == "SReset1", (code, names[code])
    assert names[11] == "SReset0" and names[13] == "HReset0" and names[17] == "PEBusy" \
        and names[25] == "BKTOUT", names
    print(f"ok bk_event_ret_name[{code}] = SReset1 (TCP_DPM_RET_DROP_RECV_SRESET); 13 HReset0, 17 PEBusy, 25 BKTOUT")
    words(tcpc, "pd_handle_soft_reset", 0x104, [0x52800000 | (code << 5) | 1, 0xaa1303e0])
    call(tcpc, "pd_handle_soft_reset", 0x10c, "pd_notify_tcp_event_buf_reset")
    # Blocking requests retry only TIMEOUT(22), DISCARD(18), UNEXPECTED(19): mask 0x4c0000.
    words(tcpc, "tcpm_put_tcp_dpm_event_bk", 0x7c, [0x52a00997])
    words(tcpc, "tcpm_put_tcp_dpm_event_bk", 0xc0, [0x71005b5f, 0x540000c8, 0x1ada2308, 0x6a17011f])
    assert not (0x4c0000 >> code) & 1, "soft reset retried inside TCPM"
    print("ok received soft reset is returned to the caller, not retried")
    # 11 comes only from pd_send_soft_reset (the phone sent Soft_Reset); not retried either.
    words(tcpc, "pd_send_soft_reset", 0x104, [0x52800161, 0xaa1303e0])
    call(tcpc, "pd_send_soft_reset", 0x10c, "pd_notify_tcp_event_buf_reset")
    assert not (0x4c0000 >> 11) & 1
    print("ok sent soft reset: code 11 from pd_send_soft_reset only, not retried")

    # mtk_pd_adapter: arguments kept in W19-W21, three TCPM calls joining at P11a.
    fn = "pd_set_cap_xm"
    words(pda, fn, 0x78, [0x2a0303f3, 0x2a0203f4, 0x2a0103f5, 0x71000c3f])
    assert rodata_ref(pda, fn, 0x8c) == 0x2a
    ro = pda.elf.get_section_by_name(".rodata").data()
    table = list(ro[0x2a:0x2e])
    assert [0xa8 + 4 * b for b in table] == [0xe0, 0xfc, 0xa8, 0xa8], table
    words(pda, fn, 0xac, [0x2a1403e1, 0x2a1303e2, 0xaa1f03e3])
    call(pda, fn, 0xb8, "tcpm_dpm_pd_request")
    call(pda, fn, 0xf4, "tcpm_set_apdo_charging_policy")
    call(pda, fn, 0x108, "tcpm_set_pd_charging_policy")
    assert branch_target(pda, fn, 0xbc) == 0x10c and branch_target(pda, fn, 0xf8) == 0x10c
    p11a = next(p for p in parse_def(ROOT / "kernel/patchpoints.def") if p["id"] == "P11a")
    assert (p11a["module"], p11a["symbol"], p11a["offset"]) == ("mtk_pd_adapter", fn, 0x10c)
    words(pda, fn, 0x10c, [0x2a0003f6])
    # 0 -> 0, 21 -> REJECT 3, 6 -> ADJUST 5, anything else -> ERROR 4.
    words(pda, fn, 0x11c, [0x340002b6, 0x710056df, 0x540000a0, 0x71001adf, 0x540000a1,
                           0x528000a0, 0x17ffffcb, 0x52800060, 0x17ffffc9, 0x52800080])
    print("ok pd_set_cap_xm: type 2/3 -> tcpm_dpm_pd_request, raw code at +0x10c, 12 -> MTK_ADAPTER_ERROR")

    # pd_cp_manager: the TUNE request and its failure branch.
    sm = "pdm_main_sm"
    p11b = next(p for p in parse_def(ROOT / "kernel/patchpoints.def") if p["id"] == "P11b")
    off = p11b["offset"] + args.p11b_bias
    assert (p11b["module"], p11b["symbol"]) == ("pd_cp_manager", sm)
    # request = min(0x28c + final_step * 20, vbus_limit) in W20, current in W21
    words(pdm, sm, 0x124c, [0xb9428e69, 0xb940034a, 0x5280028b, 0x1b0b2508, 0x6b16011f, 0x1a96b114])
    words(pdm, sm, 0x1270, [0x52800061, 0x2a1403e2, 0x2a1503e3, 0xf9425500])
    call(pdm, sm, 0x1280, "adapter_dev_set_cap_xm")
    words(pdm, sm, 0x1284, [0x34000200, 0xb9400348])
    words(pdm, sm, off, [0x2a0003f6])                       # P11b: W0 -> W22
    assert off == 0x128c, "P11b must be the instruction that copies the result"
    # quiet path: cmp w22,#4; b.ne tail; else HOLD + EXIT
    words(pdm, sm, 0x1290, [0x36f80be8, 0x710012df, 0x54ffefc1, 0x52800034, 0xb9021e74])
    words(pdm, sm, 0x12ac, [0x52800088, 0xb9021a68])          # state = EXIT (4)
    tail = branch_target(pdm, sm, 0x1298)
    # logging path: "failed to tune PDO", then the same comparison
    assert branch_target(pdm, sm, 0x1290) == 0x140c
    assert rodata_ref(pdm, sm, 0x140c) == 0x264             # "[XMCHG_PDM] failed to tune PDO\n"
    words(pdm, sm, 0x1418, [0x710012df, 0x54ffe3a1, 0x17ffff9f])
    assert branch_target(pdm, sm, 0x141c) == tail and branch_target(pdm, sm, 0x1420) == 0x129c
    # success: msleep(200), store request voltage/current, same tail
    assert branch_target(pdm, sm, 0x1284) == 0x12c4
    words(pdm, sm, 0x12c4, [0x52801900])
    call(pdm, sm, 0x12c8, "msleep")
    words(pdm, sm, 0x12cc, [0xb9028e74, 0xb9029275])
    assert branch_target(pdm, sm, 0x12d4) == tail == 0x1090
    # the tail redefines W0 on every path before using it; W22 is callee-saved
    words(pdm, sm, 0x1090, [0x39489268, 0x34000308, 0x3948c668, 0x34000088, 0x2a1f03e0,
                           0x3908c67f, 0x1400000b, 0xb9821a68, 0x7100151f, 0x540000a2])
    words(pdm, sm, 0x10c0, [0xb8687920, 0x14000004, 0xb9400348, 0x36f80328, 0x52803e80])

    # P11c: pdm_main_sm caches get_soft_reset_status() in work+0x1fa = pdm+0x232 each cycle.
    words(pdm, sm, 0x30, [0xaa0003fa])                      # X26 = work
    words(pdm, sm, 0x4c, [0xd100e353])                      # X19 = work - 0x38 (pdm)
    untouched(pdm, sm, 0x34, 0x258, 26)
    call(pdm, sm, 0x24c, "get_soft_reset_status")
    words(pdm, sm, 0x250, [0x7100001f, 0x1a9f07e8, 0x3907eb48])   # strb (w0 != 0), [x26,#0x1fa]
    # TUNE calls pdm_check_condition; 1 is stored as sm_status (HOLD)
    local_call(pdm, sm, 0x814, "pdm_check_condition")
    words(pdm, sm, 0x818, [0x7100041f, 0xb9021e60])
    # the vendor's only clear in pdm_main_sm: EXIT with sm_status HOLD
    words(pdm, sm, 0xb1c, [0x3948ca68, 0x340000a8, 0x2a1f03e0])
    call(pdm, sm, 0xb28, "set_soft_reset_status")
    words(pdm, sm, 0xb2c, [0x52803e80])
    call(pdm, sm, 0xb30, "msleep")
    cc = "pdm_check_condition"
    p11c = next(p for p in parse_def(ROOT / "kernel/patchpoints.def") if p["id"] == "P11c")
    assert (p11c["module"], p11c["symbol"]) == ("pd_cp_manager", cc)
    off = p11c["offset"] + args.p11c_bias
    words(pdm, cc, 0x3c, [0xaa0003f3])                      # X19 = pdm
    untouched(pdm, cc, 0x40, 0xb8, 19)
    words(pdm, cc, 0xb4, [0x3948ca69])                      # ldrb w9, [x19,#0x232]
    words(pdm, cc, off, [0x340001c9])                       # P11c: cbz w9
    assert off == 0xb8, "P11c must be the CBZ on the flag"
    assert branch_target(pdm, cc, off) == 0xf0              # zero: the remaining checks
    words(pdm, cc, 0xf0, [0xb9421a61, 0x71000c3f])          # state = pdm+0x218, cmp TUNE
    # nonzero: return 1 (HOLD), with or without "PDM_SM_HOLD state = %d, pd_soft_reset=%d"
    words(pdm, cc, 0xbc, [0xb9400328])
    assert branch_target(pdm, cc, 0xc0) == 0x140
    words(pdm, cc, 0xc4, [0x52800034, 0x2a1403e0])
    assert rodata_ref(pdm, cc, 0x144) == 0xcb9
    assert ro_string(pdm, 0xcb9).endswith("PDM_SM_HOLD state = %d, pd_soft_reset=%d\n")
    words(pdm, cc, 0x150, [0x52800034])
    assert branch_target(pdm, cc, 0x158) == 0xc8
    print("ok pdm_check_condition: pd_soft_reset HOLD before every other check, P11c on its CBZ")

    # P12: both TUNE request paths (quiet, and logging via +0x1374) reach +0x1270 with
    # W20 = mV, W21 = mA, copied into the call arguments right after.
    p12 = next(p for p in parse_def(ROOT / "kernel/patchpoints.def") if p["id"] == "P12")
    assert (p12["module"], p12["symbol"]) == ("pd_cp_manager", sm)
    off = p12["offset"] + args.p12_bias
    words(pdm, sm, off, [0x52800061, 0x2a1403e2, 0x2a1503e3])   # P12, mov w2,w20, mov w3,w21
    assert off == 0x1270, "P12 must be the MOV W1,#3 both paths share"
    assert branch_target(pdm, sm, 0x1264) == 0x1374
    words(pdm, sm, 0x137c, [0x2a1403e1, 0x2a1503e2])          # printk(fmt, w20, w21)
    assert branch_target(pdm, sm, 0x1388) == 0x1268
    untouched(pdm, sm, 0x1374, 0x1388, 20)
    untouched(pdm, sm, 0x1374, 0x1388, 21)
    # the measurements P12 reads are the operands of the P7 clamp in the same cycle
    words(pdm, sm, 0xc9c, [0xb9425268])                       # ldr w8, [x19,#0x250] total_ibus
    words(pdm, sm, 0xca8, [0xb9423e6a])                       # ldr w10, [x19,#0x23c] master_cp_vbus
    print("ok P12: TUNE request W20/W21 at pdm_main_sm+0x1270 on both paths")
    print("soft-reset binary contract verified")


if __name__ == "__main__":
    main()
