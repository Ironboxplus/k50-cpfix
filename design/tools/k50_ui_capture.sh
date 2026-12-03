#!/system/bin/sh
# SPDX-License-Identifier: GPL-2.0
# Record what the app shows, for the UI prototype: the nodes the app polls plus cpfix's own
# status nodes, one known file at a time (no globbing over sysfs). Runs detached; needs root.
# Usage: sh k50_ui_capture.sh SECONDS OUT
#   OUT: "#<epoch ms>" line per sample, then path=value lines; static files once at the start.
SECS=${1:-180}
OUT=${2:-/data/local/tmp/ui_capture.txt}
if [ -z "$UI_CAPTURE_DETACHED" ]; then
  UI_CAPTURE_DETACHED=1 setsid nohup sh "$0" "$SECS" "$OUT" > /dev/null 2>&1 < /dev/null &
  echo "detached, $SECS s -> $OUT"
  exit 0
fi
B=/sys/class/power_supply/battery
CPM=/sys/class/power_supply/cp_master
CPS=/sys/class/power_supply/cp_slave
PDM=/sys/devices/platform/pd_cp_manager
AD=/sys/class/Charging_Adapter/pd_adapter
C=/sys/kernel/cpfix
P=/sys/module/cpfix/parameters
POLL="$B/voltage_now $B/current_now $B/temp $B/capacity $B/constant_charge_voltage
$B/constant_charge_current $B/charge_control_limit $CPM/cp_vbus $CPM/cp_ibus $CPS/cp_vbus
$CPS/cp_ibus $PDM/request_vbus $PDM/request_ibus $C/fcc_effective $C/thermal_active $C/batt_temp
$C/clamp $C/fv_effective $C/softreset $C/pd_recovery $C/source_limit $C/startup $C/tcpc_rx
/sys/class/power_supply/usb/online"
PARAMS="enable startup_guard entry_vbat_margin_mv entry_high_soc fast_ramp taper_reduce_ma
ffc_any_pps thermal_override thermal_override_ma batt_temp_hi batt_temp_lo fcc_cap_ma
clamp_headroom_mv fv_drop_max_mv fv_ceiling_mv hvchg_icl_ma sreset_limit pd_recovery
source_limit tcpc_rx_fast"
dump() { for f in "$@"; do echo "$f=$(head -c 512 "$f" 2>/dev/null | head -n 1)"; done; }
{
  echo "#static"
  dump "$C/version" "$AD/pdo1" "$AD/pdo2" "$AD/pdo3" "$AD/pdo4" "$AD/pdo5" "$AD/pdo6" "$AD/pdo7"
  for k in $PARAMS; do dump "$P/$k"; done
  echo "#patches"
  cat "$C/patches"
} > "$OUT"
end=$(( $(date +%s) + SECS ))
while [ "$(date +%s)" -lt "$end" ]; do
  # shellcheck disable=SC2086 # POLL is a list of fixed paths
  { echo "#$(date +%s%3N)"; dump $POLL; } >> "$OUT"
  sleep 1
done
echo "#end" >> "$OUT"
