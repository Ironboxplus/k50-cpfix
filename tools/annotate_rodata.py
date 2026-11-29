#!/usr/bin/env python3
"""Append the referenced string to every `.rodata+0xNN` relocation in llvm-objdump -dr output.

  llvm-objdump -dr --disassemble-symbols=pdm_main_sm X.ko | annotate_rodata.py X.ko

Used to produce the disassembly excerpts quoted in device/*.md; not part of the CI gate.
"""
import re
import sys

from elftools.elf.elffile import ELFFile

REF = re.compile(r"R_AARCH64_\w+\s+\.rodata\+0x([0-9a-f]+)")


def main():
    elf = ELFFile(open(sys.argv[1], "rb"))
    ro = elf.get_section_by_name(".rodata").data()
    for line in sys.stdin:
        line = line.rstrip("\n")
        m = REF.search(line)
        if m:
            off = int(m.group(1), 16)
            end = ro.find(b"\0", off)
            text = ro[off:end if end >= 0 else off + 80].decode("latin-1")
            if text[:1] == "\x01":		# KERN_<level> prefix
                text = text[2:]
            text = text.replace("\n", "\\n")
            line += f"    ; \"{text[:90]}\""
        print(line)


if __name__ == "__main__":
    main()
