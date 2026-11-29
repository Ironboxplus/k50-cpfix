# Device facts

Target: Redmi K50 (rubens), HyperOS OS2.0.10.0.ULNCNXM, kernel `5.10.209-android12-9-00019-g4ea09a298bb4-ab12292661`.

| File | Source | sha256 |
|---|---|---|
| `vmlinux-12292661.symvers` | GKI build 12292661 (`ci.android.com/builds/submitted/12292661/kernel_aarch64/latest/raw/vmlinux.symvers`), the build id in the running kernel's release string. All 40 vmlinux CRCs imported by the vendor `pd_cp_manager.ko` match it. | e0807cb013c1d114eaee90bab331de8dedca85204ae3bd09a698e7079521eef4 |
| `mtk_charger_framework.symvers` | CRCs of the votable API and `set_soft_reset_status` (P11c), read from the `__versions` section of the vendor `pd_cp_manager.ko` (which loads on this kernel, so they match the exporting module); equal to the `__crc_` symbols and export type of `../tests/fixtures/vendor/mtk_charger_framework.ko` (CI: `check_modversions.py --exports`). | - |
| `tcpc_class.symvers` | CRCs of the six tcpc_class exports cpfix calls (backstop and P11c), from the `__crc_` symbols of `../tests/fixtures/vendor/tcpc_class.ko` (same srcversion as the running module); five also appear with the same CRC in the vendor `mtk_pd_adapter.ko` `__versions`. CI: `check_modversions.py --exports`. | - |
| `../tests/fixtures/vendor/pd_cp_manager.ko` | `lib/modules/` of the device's `vendor_boot_b` ramdisk; `license=GPL`, `scmversion=gc3a32237c779`. | 729ba1248607b331e25430d47eb1ff9679efcfce4ca7f872c4bafca06dfc43f7 |
| `../tests/fixtures/vendor/mtk_charger_framework.ko` | same ramdisk, same scmversion. | e5e8bb6d46e40ad739f005efa6dd87ae5847b4694a9b69a5b8bcb90666ef5973 |
| `../tests/fixtures/vendor/mtk_pd_adapter.ko` | same ramdisk (2026-11-29 extraction of `output/cpfix/vendor_boot_b.img`), same scmversion; no srcversion in its modinfo. | 832d544cc822761533869cbe6d75c5cdb4c40367046fcb1c4e4fcefccc9acdf4 |
| `../tests/fixtures/vendor/tcpc_class.ko` | same ramdisk, same scmversion; `srcversion=F425EFB0F08512D72606E21`, equal to the running module on 2026-11-29. | adafaac259f86faf7e21734499c8820557009e0af195c0e8aa5511fd967f8a5b |
| `../tests/fixtures/logs/event_{a,b,c}.txt` | unmodified line ranges of the 2026-11-29 charge log (header line names the range); see `pd-softreset.md`. Scanned for MAC/serial/token patterns: 0 matches. | - |
| `../tests/fixtures/traces/*.csv` | numbers only (time, VBUS, IBUS, request, raw code, PDM state, PD events), made by `tools/extract_tune_trace.py` from klog_1130.txt (2026-11-30), cpfix-observe-135w-klog.txt, klog_live.txt (2026-11-29) and the two event fixtures above. | - |

The kernel has `CONFIG_MODVERSIONS=y`, `CONFIG_MODULE_SIG` unset, `CONFIG_CFI_CLANG=y`, `CONFIG_LTO_CLANG_FULL=y`, `CONFIG_SHADOW_CALL_STACK=y`, `CONFIG_TRIM_UNUSED_KSYMS=y`, `CONFIG_KPROBES=y`, `CONFIG_MODULE_UNLOAD=y`.
With modversions the loader compares vermagic only after the release string, so a module built from another android12-5.10 tree loads if every imported CRC matches.
