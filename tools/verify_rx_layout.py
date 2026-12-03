#!/usr/bin/env python3
"""Check cpfix_rx_layout (kernel/cpfix_rxfast.h) against the vendor fixture.

The fast receive path reads struct offsets that the vendor mt6375_irq_work_handler encodes in
its instructions; cpfix_rx_layout lists those words relative to R1. Every listed word must
equal the fixture word at mt6375_irq_work_handler+off and carry no relocation.

  verify_rx_layout.py [--header kernel/cpfix_rxfast.h] [--fixtures tests/fixtures/vendor]
"""
import argparse
import re
import struct
import sys
from pathlib import Path

from elftools.elf.elffile import ELFFile
from elftools.elf.relocation import RelocationSection

ROOT = Path(__file__).resolve().parent.parent
ROW = re.compile(r'^\s*\{\s*(0x[0-9a-fA-F]+)\s*,\s*(0x[0-9a-fA-F]{8})\s*,\s*"([^"]*)"\s*\},?\s*$')
MODULE, SYMBOL = "tcpc_mt6375", "mt6375_irq_work_handler"


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--header", type=Path, default=ROOT / "kernel" / "cpfix_rxfast.h")
    ap.add_argument("--fixtures", type=Path, default=ROOT / "tests" / "fixtures" / "vendor")
    a = ap.parse_args()

    text = a.header.read_text()
    body = text.split("cpfix_rx_layout[] = {", 1)[1].split("};", 1)[0]
    rows = [ROW.match(l) for l in body.splitlines() if l.strip()]
    if not rows or not all(rows):
        raise SystemExit(f"{a.header}: cannot parse cpfix_rx_layout")

    elf = ELFFile(open(a.fixtures / f"{MODULE}.ko", "rb"))
    sym = [s for s in elf.get_section_by_name(".symtab").iter_symbols()
           if s.name == SYMBOL and s["st_info"]["type"] == "STT_FUNC"]
    if len(sym) != 1:
        raise SystemExit(f"{MODULE}.ko: {SYMBOL} found {len(sym)} times")
    sym = sym[0]
    sec = elf.get_section(sym["st_shndx"])
    data = sec.data()
    relocs = set()
    for rs in elf.iter_sections():
        if isinstance(rs, RelocationSection) and elf.get_section(rs["sh_info"]).name == sec.name:
            relocs.update(r["r_offset"] for r in rs.iter_relocations())

    bad = 0
    for m in rows:
        off, want, what = int(m.group(1), 16), int(m.group(2), 16), m.group(3)
        if off % 4 or off + 4 > sym["st_size"]:
            print(f"FAIL +{off:#x} outside {SYMBOL} (size {sym['st_size']:#x})")
            bad += 1
            continue
        at = sym["st_value"] + off
        got = struct.unpack_from("<I", data, at)[0]
        ok = got == want and at not in relocs
        bad += not ok
        print(f"{'ok  ' if ok else 'FAIL'} {SYMBOL}+{off:#x} {got:#010x} (want {want:#010x}"
              f"{', relocated' if at in relocs else ''}) {what}")
    print(f"{'passed' if not bad else 'failed'}: {len(rows) - bad}/{len(rows)}")
    sys.exit(1 if bad else 0)


main()
