# cpfix App 界面重做：设计说明

流程按 Arc-s-Skills `ui-design`（本地 229886a）；安卓上的落地方式：原型是独立 Compose 工程 `design/proto`
（包名 `top.ironbox.cpfix.proto`，不进发布包），回放 `design/data/` 里从手机抓的真实数据；截图在 Actions 上用
Roborazzi 渲染（本机不编译）。

## 0. 这块界面要帮用户做什么

1. **一眼看清现在快充是否正常、功率多少、被什么卡住**（每次打开都看）。
2. **出问题时看因果**：掉快充、功率上不去时，是温控、充电器给不出、接近满电降流、手动上限，还是 PD 软复位/硬复位。
3. **偶尔调一个参数**，并在同一处看到它对当前充电的影响。
4. 很少：确认 cpfix 补丁点全部就位、看日志。

## 数据与分量（规则以 kernel/cpfix_policy.h、cpfix.c 为准）

| 数据 | 来源 | 分量 |
|---|---|---|
| 输入功率（两泵 VBUS×IBUS 之和）、电池功率、SOC | cp_master/cp_slave cp_vbus/cp_ibus；battery voltage_now/current_now/capacity | 主角 |
| 当前限制因素 | 推导：thermal_active + charge_control_limit（温控）、source_limit hold/track（充电器给不出）、vbat 接近 fv（降流）、fcc_cap（手动）、softreset/pd_recovery（PD 复位） | 主角 |
| 充电器能力 vs 实际工作点 | pd_adapter pdo1..7（PPS 矩形、固定点）；request_vbus/ibus；clamp（vbus ibus req bound） | 次主角 |
| 电池温度与温控迟滞带 | cpfix batt_temp；参数 batt_temp_lo/hi；thermal_active | 次主角 |
| 电流随时间、各上限线 | ibat 时间序列；fcc_effective；thermal_override_ma；fcc_cap_ma | 次主角 |
| 电池电压与电压上限 | vbat；fv_effective；fv_ceiling_mv、fv_drop_max_mv；进泵线 fv − entry_vbat_margin_mv | 次要 |
| PD 链路健康 | softreset（limit、in_window、tolerated、exits）、pd_recovery（hard_resets、attempts…）、tcpc_rx（fast、works…） | 次要（出问题时变主角） |
| 两泵均衡 | cp_master/slave IBUS | 次要 |
| 补丁点、版本、日志 | /sys/kernel/cpfix/patches、version；cpfix.log | 很少 |

参数（19 个在界面上，startup_guard 只保留不显示）按它们作用的对象归位，不再单独成"设置页"：

| 参数 | 作用对象 | 规则 |
|---|---|---|
| enable | 整个修复 | 关 = 原厂行为 |
| batt_temp_lo / batt_temp_hi | 温度轴上的迟滞带 | temp ≥ hi 恢复原厂温控；temp ≤ lo（至少比 hi 低 1.0 °C）放宽；中间保持原状态 |
| thermal_override / thermal_override_ma | 电流图上的温控上限线 | 放宽时 THERMAL_VOTER 的 FCC 票抬到 override_ma（只抬不降） |
| fcc_cap_ma | 电流图上的手动上限线 | 0 = 不限；< 2500 mA 电荷泵退出改 buck |
| fv_ceiling_mv / fv_drop_max_mv | 电压图上的上限线、循环次数降压带 | 任何 FV 票不高于 ceiling；循环降压最多 drop_max |
| entry_vbat_margin_mv | 电压图上的进泵线 | vbat 低于 fv − margin 才进电荷泵 |
| entry_high_soc | 电量条上的进泵线 | SOC 低于它才进电荷泵；0 = DT 值 88 |
| taper_reduce_ma | 电流图接近满电的降流台阶 | 每次降多少 |
| fast_ramp | 请求轨迹 | 关 = 原厂 ≥800 循环锁 20 mV 步长 |
| clamp_headroom_mv | V×I 图上的请求上界 | 请求 ≤ vbus + ibus×0.35 Ω + headroom |
| source_limit | V×I 图：请求跟随实际 | 请求电流 = 本次实际给出的最大电流 + 300 mA；不跟随时按实际点保持，60 s 试探 |
| ffc_any_pps | 充电器节点 | 任意 PPS 头开 FFC |
| hvchg_icl_ma | 充电器节点（只在 QC 头时有意义） | QC2 9 V 输入电流 |
| sreset_limit | PD 链路：120 s 内的软复位额度 | 第 N 次才按原厂退出；0 = 原厂 |
| pd_recovery | PD 链路 | PD 掉线 10 s 后发一次 Hard Reset |
| tcpc_rx_fast | PD 链路 | 快速接收 PD 消息 |

## 采样代价

battery 的 voltage_now/current_now 读电量计（MT6375，与 TCPC 同一颗芯片、同一条 I2C）。抓数时一轮 24 个节点
约 1.7 s。界面轮询要：只在前台（`repeatOnLifecycle(STARTED)`）、一轮一次批量读、不在后台继续。
