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
| PD 链路健康 | softreset（limit、in_window、tolerated、exits）、pd_recovery（reattaches、attempts…）、tcpc_rx（fast、works…） | 次要（出问题时变主角） |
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
| pd_recovery | PD 链路 | PD 掉线 10 s 后做一次 Type-C 重新连接（0.2.42 起；之前是 Hard Reset） |
| tcpc_rx_fast | PD 链路 | 快速接收 PD 消息 |

## 采样代价

battery 的 voltage_now/current_now 读电量计（MT6375，与 TCPC 同一颗芯片、同一条 I2C）。抓数时一轮 24 个节点
约 1.7 s。界面轮询要：只在前台（`repeatOnLifecycle(STARTED)`）、一轮一次批量读、不在后台继续。

## 1. 一张页面，四个位置（不再分"实时 / 补丁 / 设置"三页）

真实数据（design/data/session_20261204.json，12-04 01:42，20 W 头）：前 43 s 双泵 8.9 V × 1.2 A，SOC 68→69%，
vbat 到 4439 mV 后厂商 taper 结束退泵（TUNE→EXIT），之后 5 V buck，净充电≈0。原型就用这段：它正好包含
"为什么快充停了"。

### 1.1 主角：功率路径（顶部，约 200 dp）

- 图形：充电器 → 电荷泵（主/副两个小块）→ 电池，从左到右三个节点两条连线；连线粗细 = 功率，流动虚线速度 = 电流，
  线上只标 `8.9 V · 1.24 A` 和功率。泵块里的填充 = 各自 IBUS（主副是否均衡一眼可见）。
- 电池节点是竖电池，填充 = SOC；`entry_high_soc` 是电池上的一条刻线（拖动），刻线以上进不了泵。
- **限制因素**画成连线上的"收窄夹子"＋图标＋两三个字，长在它起作用的那一段：温控、充电器上限（P12 hold）、
  接近满电（vbat 贴近 fv）、手动上限、PD 复位。退泵时泵块变灰、功率改走泵下方一条细的"5 V 直充"旁路——
  路径换了就是"快充停了"，原因夹子留在退泵那一刻的位置。
- `enable` 是顶栏的总开关；补丁点健康是顶栏一个小药丸 `33/33`，点开是底部抽屉（按厂商模块分组的小方格，
  命中次数做深浅，不符的红框+图标；日志在抽屉里）。

### 1.2 因果时间轴（三条共用时间轴的小图 + 事件轨）

- 事件轨：退泵/进泵、软复位（容忍/退出）、硬复位、P12 保持/试探，图标落在时间上。
- 电流道：电池电流面积图；水平线：FCC 生效值（阶梯）、温控放宽上限 `thermal_override_ma`、手动上限
  `fcc_cap_ma`（< 2500 的区域打斜线 = 泵退出）；接近满电的 taper 台阶高度 = `taper_reduce_ma`。线都可拖。
- 电压道：vbat 曲线；`fv_ceiling_mv` 上限线、`fv − entry_vbat_margin_mv` 进泵线、`fv_drop_max_mv` 降压带，可拖；
  曲线碰线的位置就是退泵原因。
- 温度道：温度曲线；`batt_temp_lo`…`batt_temp_hi` 迟滞带（两条边可拖）；背景按 cpfix_thermal_next
  重算出的"放宽/原厂温控"状态着色，拖带子时整条历史立即重算。
- 按住时间轴拖动 = 回放：功率路径显示那一刻的状态。

### 1.3 充电器 ⇄ 手机（PD 链路）

- 图形：V×I 工作点图。PPS APDO 画成矩形（3.3–5.9 V@3 A、3.3–11 V@2 A），固定 PDO 是点，20 W 等功率曲线虚线；
  请求点（空心）和实际点（实心）+ 最近轨迹；请求上界（vbus + ibus×0.35 Ω + headroom）是实际点上方的短横线，
  拖它 = `clamp_headroom_mv`。
- 开关做成贴在图上对应元素旁的小标签：`跟随实际电流`（source_limit）贴请求点，`快速升压`（fast_ramp）贴轨迹，
  `任意 PPS 开 FFC`（ffc_any_pps）贴 APDO 矩形。
- 协议健康：软复位额度画成一排点（`sreset_limit` 个，120 s 内用掉的实心），拖这排点的末端改额度，拖到头 = 原厂；
  `快速接收`（tcpc_rx_fast）、`掉线恢复`（pd_recovery）是连线上的两个小开关；硬复位、恢复次数是小角标。
- `hvchg_icl_ma` 只对 QC 头有意义：只在充电器节点的弹出层里。

### 1.4 交互规则

- 拖动松手即生效（写 sysfs + cpfix.conf），底部提示条"已改为 X · 撤销"；精确值点手柄弹出数字步进。
- 需要重新加载才生效的项（startup_guard）不在界面上。
- 轮询只在前台；回放/拖动时不额外读设备。
- 颜色：充电器、泵、电池各一个固定身份色，功率路径和三条小图一致使用；状态色（正常/限制/异常）只用于夹子和
  事件，并且都配图标。

## 2. 原型说明（design/proto）

- 运行：改动推到 `ui-redesign`，由 `.github/workflows/design.yml` 在 Actions 上编译（本机不编译），产物 `proto-screens`
  （Roborazzi 截图）和 `proto-apk`（调试包 `top.ironbox.cpfix.proto`，可与正式 App 并装，不需要 root）。截图用例在
  `src/test/.../ScreenshotTest.kt`，拖动都走 `performTouchInput`，坐标取自界面自己的几何（`TimelineGeom`）；
  `ProtoApp(state, fullPage = true)` 去掉滚动、按内容高度出整页图。
- 数据：回放 `design/data/session_20261204.json`，"现在" = 最后一个样本。时间轴上横拖或点一下 = 回放那一刻，功率路径和
  V×I 图跟着变；点功率路径左上角的时间标签回到现在。时间轴线性，窗口 = 最近 10 分钟（数据不足则取全部，最短 2 分钟），
  刻度和回放标签都按"距现在多久"（录音是 5 分钟，所以整段铺满）。
- 画法：时间轴压缩段里，一列（6 dp）落了 3 个以上样本就画最小–最大浅带加中位线，不再画逐点折线；三条图的量程都包住录音
  数据（电流含放电，0 A 以下用灰色），不截断。泵没在跑时，V×I 图上的请求点、实际点和 `+0.40 V` 余量手柄是上次泵运行的旧值，
  画成虚线（不画轨迹；手柄仍可拖，作用于下次进泵），当前工作点标在 5 V 固定 PDO 上（`5 V 直充 · 总线电压`）。
- 从内核规则移植（`kernel/cpfix_policy.h` → `Model.kt`），拖动时实时重算：
  - 温控迟滞：`cpfix_thermal_initial` / `cpfix_thermal_next` / `cpfix_band_lo`，整段录音重算后给温度图背景着色。
  - FV：`min(fv_ceiling_mv, 4440 − min(100, fv_drop_max_mv))`（P6 上限、P8 循环降压；100 是本机 diff_fv_val）。
  - 厂商 taper 结束：TUNE 起每秒查一次，vbat ≥ fv − 5 计数、低于清零，连续 4 次退泵（本段 FCC 已在 2600 下限，降流台阶
    不起作用）。对录到的 vbat 重放，fv 4440 得 43 s，与实录 42.9 s 吻合；改上限/降压后标出预测退泵时刻。
  - `fcc_cap_ma` < 2500：泵立即退出；请求上界 = vbus + ibus × 0.35 Ω + `clamp_headroom_mv`。
  - 总开关关：按本机（≥1200 次循环）原厂值画：降压 100、进泵余量 250、进泵电量 70、taper 1500、不放宽温控、软复位额度 0。
- 不模拟：改参数后的电流和请求轨迹（跟随实际电流、快速升压、请求余量、快速接收、掉线恢复只改状态）；进泵条件只画线不重演；
  5 V 直充的输入电流没有读数，充电器节点此时显示总线电压；补丁抽屉里没有日志（录音不含 cpfix.log）。

## 3. 落地（app/ 里的真实界面）

- 界面在 `app/src/main/kotlin/top/ironbox/cpfix/ui/`，内核规则移植在 `Rules.kt`，数据模型在 `Session.kt`
  （静态信息 + 样本列表），内核历史节点解析在 `History.kt`，现场轮询在 `Repository.kt`。界面只吃 `Session`，不碰 JSON/sysfs。
- `design/proto` 把 app 的这些源文件（除 Root/Repository/MainActivity）用 `syncShared` 同步进来编译，再用
  `SessionJson`（`app/src/test/.../SessionJson.kt`）把录音读成同一个 `Session`，所以截图跑的就是 app 的界面代码。
- 数据：`/sys/kernel/cpfix/history`（0.2.41，过去）+ 前台每秒一次的批量读（现在），同一时钟（elapsedRealtime）。
  历史里 `ibat` 的符号/量纲未在机上核实，集中在 `historyIbatMa()` 一处；历史行没有 charge_control_limit，
  所以过去的"温控"限制段只能来自现场样本。
- 模块没加载：顶栏药丸变红"未加载"，改动只写 cpfix.conf，被改的开关下方、弹出层和撤销条标"下次加载生效"。
