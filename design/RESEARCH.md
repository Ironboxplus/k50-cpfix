# 快充监控/调参 App 界面参考调研

所有图片位于 `refs/`，均已下载后用 Read 打开确认过内容；PNG，宽度不超过 1100。下表「好在哪 / 不适合」只描述实际看到的画面。

| 产品 | 页面 | 文件 | 用什么图形表达什么 | 好在哪 | 不适合我们的地方 | 借 / 不借 |
|---|---|---|---|---|---|---|
| Home Assistant | docs 能源仪表盘 Energy distribution 卡 | homeassistant-energy-distribution-card.png | 圆形节点（Grid/Solar/Home/Non-fossil）+ 曲线连线，连线上有移动的圆点，颜色区分方向，节点环显示占比 | 节点=部件、连线=功率路径，线上圆点直接表达"流动与方向" | 节点只显示 kWh 累计，不是瞬时 V/A/W；连线上没有数值 | 借拓扑与流动圆点；连线上要补 W/A 数值 |
| Home Assistant | Companion App Play 商店截图 | homeassistant-energy-distribution.png | 手机上同一张分布卡（Solar/Gas/Grid/Home）+ 柱状图 | 确认手机端可行，节点放大后仍可读 | 营销图，被放大镜遮挡；节点超过 4 个会拥挤 | 参考，不单独借 |
| Home Assistant | docs 能源 Sankey 卡 | homeassistant-energy-sankey.png | 桑基图：线宽=能量，多级分流（Grid→Home→房间→设备） | 一眼看出"谁吃掉多少"，损耗/未追踪也画成一块 | 表示累计量，不是实时；多级分流对我们（单链）偏重 | 可借"线宽∝功率"；整体不借 |
| Home Assistant | docs Power sources 堆叠面积图 | homeassistant-energy-power-sources.png | 时间轴堆叠面积（Solar/Grid/Battery）+ 黑色虚线=总消耗 | 来源叠加、总量用虚线压在上面，可对照"供给 vs 实际" | 堆叠不适合电压/电流这种不可叠加量 | 借"虚线=总量/上限"画法 |
| Tesla | Play 商店 Tesla Home 首页 | tesla-home-powerflow.png | 3D 房屋模型 + 引线标注 Solar/Model S/Home/Powerwall/Grid 的 kW 与电池 %，▲ 表示充电方向 | 数值紧贴部件，部件位置即拓扑，数字大而少 | 并不是带数值的"连线流动图"，只是引线标签；3D 模型对我们没有对应物 | 借"标签贴部件、方向用小箭头"；3D 不借 |
| Tesla | Play 商店 Solar 页 | tesla-energy-flow-chart.png | 日曲线（总发电灰色 + 各去向彩色填充）+ "Used By" 占比列表 | 曲线+占比列表组合，图例即列表 | 主图是日发电曲线，与路径关系不大 | 参考，不借 |
| Anker | Anker app Play 商店：250W Prime Charger | anker-charging-power-curve.png | 各口 C1–C4/A1–A2 小卡：功率 W 大字 + 电压/电流小字；下方"总输出"功率曲线（有网格） | 每个端口"W 大、V/A 小"的层级最贴近我们；曲线可见爬升和降档 | 无充电器能力（PDO）上限线；无温度/限流概念 | 借 W 大 V/A 小的卡片层级；曲线加上限线 |
| Anker | Anker app：SOLIX S2000 | anker-solix-inout.png | 电池图形填充 88% + 温度；Input 611 W / Output 311 W 两栏，下拆 AC/DC/USB；开关按钮在"Output AC"行内 | 输入/输出分栏；开关（By Pass、电源按钮）放在具体的输出行里，符合"功能开关属于路径某一段" | 无连线、无时间维度 | 借"开关挂在对应行/部件上" |
| EcoFlow | Play 商店截图（Monitor 页倾斜展示） | ecoflow-app-overview.png | 剩余时间 + 电量条；一条 Input→Output 的细线（蓝色已填充）；下方 AC/Solar/USB-C 各一块 0 W 磁贴 | 输入/输出两端数值与中间一条线，磁贴按口分 | 营销合成图，倾斜、被裁切，细节看不清；演示数据全为 0 W | 仅参考布局；没拿到清晰的功率流页面 |
| EcoFlow | Play 商店截图（设备列表） | ecoflow-app-devices.png | 设备网格 + 右侧详情页局部 | 同上 | 与路径关系弱 | 不借（保留为布局参考） |
| ChargerLAB POWER-Z（设备屏） | chargerlab 教程页配图：PD3.1 140W 充电器能力页 | powerz-device-pd-capabilities.png | 文本列表：Fixed 5V3A / 9V3A / 12V3A / 15V3A / 20V5A，PPS 5.00–21.00V 5.00A，EPR Fixed 28V5A，AVS 15–28V 140W | 标准 PDO/APDO 表达：固定档一行一个，PPS 写成"电压范围+最大电流" | 是 POWER-Z 设备屏幕的照片，不是 PC 软件；纯文字，没有图形化 | 借数据结构（PPS 范围+Imax）；图形要自己做 |
| ChargerLAB POWER-Z（设备屏） | Power Delivery 实时页 | powerz-device-pd-live.png | 绿底读数 4.991 V 0.077 A 0.4 W；下面一排档位按钮 5V/9V/12V/15V/20V/PPS，选中档位高亮，上方显示该档 5.00V 3.00A | "当前请求档位"在档位序列中高亮，读数与档位同屏 | 设备屏照片；档位按钮只有电压，没有电流轴 | 借"档位序列里高亮当前档" |
| ChargerLAB POWER-Z（设备屏） | 协议自动检测页 | powerz-device-protocol-detect.png | 彩色标签条：UFCS1.0 63W、QC3.0 5/9/12V、PD3.1 240W EPR,PPS,QC5、DCP | 一行一种协议，颜色区分，括号内写能力摘要 | 设备屏照片；没有"当前使用哪个协议" | 借协议能力标签；需另加"当前生效"标记 |
| ChargerLAB POWER-Z | PC 软件"快充协议测试"面板 | powerz-pc-software-protocol-test.png | 左侧 POWER/VBUS/IBUS 三个彩色大数字卡；右侧 PD/UFCS/QC/FCP/SCP/AFC 等协议触发按钮 | 三个量（W、V、A）各自一块、颜色固定；协议是一组按钮 | 视频截图，模糊；只有读数没有曲线；没找到 PC 端 PDO 列表/V-A-W 曲线页 | 借"W/V/A 三卡固定颜色" |
| open-powerz（POWER-Z 第三方桌面软件，GitHub） | README 桌面版：Apple 140W 充电器 5/9/15/20V 阶梯录制 | openpowerz-desktop-vaw-plot.png | 时间轴折线（VBUS 可切换 IBUS/Power/D+/D-/CC1/CC2 显示）+ 下方概览条（可拖选范围）+ Min/Max/Avg 统计表 | 序列开关作为图例 chip；概览条+缩放；电压阶梯清楚显示 PD 档位切换 | 单轴单曲线；没有把 PDO 档位画成参考线；桌面端密度偏高 | 借"图例 chip 开关序列、概览条选范围、Min/Max/Avg"；叠加 PDO 参考线是我们自己的增量 |
| USB-C Tester（Play） | Play 商店首屏 | usbctester-live-power.png | 绿色大卡：Charging + GOOD 徽标，31.7 W 大字，Volts 8.92 V / Amps 3.55 A；小字提示"手机只取所需，可能低于充电器额定" | 与我们场景最像（手机侧读数）；用一句话解释"读数低于额定不等于故障" | 无曲线；只有电池侧读数 | 借 W 大字 + V/A 副字 + 状态徽标 + 一句话解释 |
| VoltLab（Play） | Play 商店首屏 | voltlab-live-power.png | 半环仪表 8.0 W + 54%；下方 Current/Voltage/Temp 三项；Charging 与 USB 来源 chip | 仪表+三项副读数，来源 chip 表明"插的是什么" | 仪表环没有刻度上限对应充电器能力；示例数据 | 借来源 chip；半环不一定借 |
| AccuBattery（Play） | 平板图：Check your charge speed（Charge status） | accubattery-chargespeed-tablet.png | 4 行细条：电流、平均速度、温度、电压，每行一条进度条 + 右侧数值 | 同一屏多个量用统一细条，易扫读；条长暗示在量程中的位置 | 条没有标出"限值"位置；暗色小字密 | 借"细条+量程位置"，并在条上加限值刻度 |
| AccuBattery（Play） | Observe your charging patterns | accubattery-charging.png | 磨损周期卡 + 累计折线（拖动选点显示详情浮窗） | 拖动取点的详情浮窗 | 与充电路径无关；**没有找到"充电提醒电量线"画面** | 借拖动取点浮窗 |
| AccuBattery（Play） | Analyze battery session logs | accubattery-sessions.png | 会话卡：70%→28%、+8%、mAh、效率叶子评分，卡底一条区间条（起止百分比） | 一次会话=一张卡，区间条直观 | 与实时无关 | 可借会话摘要卡（日志页） |
| Battery Guru（Play） | How fast is it charging | batteryguru-charging-power.png | 17.4 W 大字；Super fast / Charging 标签；电量环+逐段彩色柱（红=慢）；当前会话卡；电流 4331 mA、17.4 W、4007 mV | "速度等级"标签（Super fast）；柱状按电量段着色 | 营销图叠加浮窗；没有充电器能力对比 | 借速度等级标签 |
| Battery Guru（Play） | Battery temperature 页 | batteryguru-temp-alarm.png | 温度折线 + 虚线网格；"Temperature alarm"开关；**双把手范围滑块 15.0°C ─ 35.0°C，三段（低/正常/高）着色** | 双阈值直接做成一条带的两个把手；开关与滑块在同一卡片，关了就灰 | 没有滞回；滑块没连动图上虚线 | **重点借**：双把手 + 三段着色 |
| Battery Guru（Play） | Estimated time left | batteryguru-time-left.png | 电量-时间折线（100%/50%/0 水平虚线）+ 预测虚线延伸 | 预测段用虚线与实测区分 | 与路径无关 | 可借"预测用虚线" |
| Ampere（Play） | 主界面 | ampere-current.png | 巨大 mA 数字 + 5 段小横条 + min/max；下面纯文本列表（电压、温度、状态） | 数字极大，min/max 同行 | 极简到没有曲线；样式陈旧（Android 5） | 反例为主；min/max 同行可借 |
| ACCA（F-Droid 截图） | 仪表盘 Status | acca-status.png | 绿色横幅 "ACC Daemon is Running" + STOP/RESTART；电池环 + Status/Current/Temp/Health 文本 | 守护进程状态独立成大块，一眼知道"管控是否在运行" | 无曲线 | 借"控制是否生效"的独立状态块 |
| ACCA | Profiles 列表 | acca-profiles.png | 档案卡：Shutdown 5% – Resume 70% – Stop 80%；Temperature 40°C – Max 45°C – Pause 90s；当前档案左侧绿条 | 一句话摘要把"阈值+滞回（Resume/Stop，Cool down/Max）"写清楚 | 纯文字摘要，没有图 | 借摘要句式 + 当前档绿条 |
| ACCA | Config editor：Capacity / Voltage Control | acca-capacity-voltage.png | 三列滚轮数值：Shutdown / Resume / Stop；Voltage Control 卡显示"不支持"并给 EDIT VOLTAGE LIMIT 按钮 | 每个功能一张卡，带 reset 与 info 图标；不支持的功能明确写出 | 滚轮输入慢；没有与电量图联动 | 借"一功能一卡 + 不支持就明说" |
| ACCA | Config editor：Temperature Control | acca-temperature-control.png | 开关 Enable temperature check；三列滚轮 Cool down temp 40 / Max temp 45 / Pause 90 s | 滞回两个温度（降温恢复、最高）与暂停时间同卡，开关在卡标题下 | 数值不可视化，只有滚轮 | 借"两个温度+暂停时间"的参数集合；改为图上拖 |
| FanControl (Rem0o) | README 主界面 | fancontrol-mainui.png | 上排 Controls 卡（风扇、曲线选择、开关、Step up/down、Start/Stop %），下排 Curves 卡（温度源、迷你曲线、Edit），曲线卡展开有 Min/Max temp、Hysteresis 行 | 控制→曲线→温度源的"链"以卡片排成两层；曲线卡内有迷你预览 | 卡片多，信息密；蓝色主题与我们无关 | 借"迷你曲线预览+展开参数" |
| FanControl | 滞回设置面板 | fancontrol-hysteresis.png | 面板：Hysteresis Up 3 °C / Down 10 °C；Response time Up 3 sec / Down 7 sec；Symmetric 勾选；Ignore hysteresis at min/max | **上升和下降分开设**，并带响应时间；折叠态一行摘要 "↑3°C·3sec ↓10°C·7sec" | 数值输入，没有画在曲线上；该图源文件仅 14 KB（小于 15 KB 门槛，因是该主题唯一的直接画面而保留） | **重点借**：上/下独立 + 一行摘要 |
| FanControl | Avoid 表 | fancontrol-avoid-table.png | 表格：Command % / Speed RPM / Avoid 勾选 / Delete，背景叠曲线 | 在表里勾选"避开区间" | 与我们关系不大 | 不借 |
| Home Assistant | docs 恒温器卡（Thermostat card） | homeassistant-thermostat-card.png | 环形拖动设定温度，当前温度在中心下方，加减按钮 | 弧形滑块 + 当前值/目标值同心显示 | **只有单设定点，没有高低双设定点的画面**（未找到真实截图） | 借弧形拖动；双设定点另参考 Battery Guru |
| Grafana | docs 阈值：lines + regions | grafana-thresholds-lines-regions.png | 折线图上水平阈值线 30/35，上下区域分三色底 | 阈值线+色带直接叠在时间序列上，读数一眼看出所处区间 | 阈值固定，非拖动；无滞回带 | **重点借**：色带 + 实线 |
| Grafana | docs 阈值：dashed + regions | grafana-thresholds-dashed-lines-regions.png | 同上，虚线版 | 虚线更轻，不压数据 | 同上 | 借（虚线=软限制） |
| Grafana | docs 阈值：state timeline | grafana-thresholds-state-timeline.png | 状态时间线：按阈值着色的区间条（<30 / 30+ / 40+） | 把"处于哪个区间"压缩成一条带，适合并排多个限制 | 看不到具体数值 | 借来画"各限制起作用的时间段" |
| iOS 18 | Apple 支持页：设置 > 电池 > 充电 | ios18-battery-charging-settings.png | CHARGE LIMIT 离散滑块 80/85/90/95/100%；下方两个开关（优化充电、清洁能源充电）各带一段说明 | 离散刻度滑块，只给有意义的几档；开关下直接写效果 | 只有电量上限一个维度 | 借离散档滑块 + 开关下说明 |
| iOS 18 | 锁屏优化充电通知 | ios18-optimized-charging-notification.png | 锁屏通知："Scheduled to finish charging by 4:00 PM" | 限制生效时用一句话告知预计时间 | 与实时监控无关 | 借"限制生效时的说明句" |
| Pixel（Android Central 转载） | 设置 > 电池 > 电池健康 > 充电优化 四连图 | pixel-charging-optimization-settings.png | 总开关 "Use charging optimization" + 单选 Adaptive Charging / Limit to 80%；上方大电池图 | 开关与单选互斥项一屏说明；路径面包屑用红框标出 | 来源是第三方文章，不是 Google 官方页面（官方页面无图）；仅电量上限 | 借开关+互斥单选 |
| Samsung | 官方支持页：Protect battery | samsung-protect-battery-switch.png | 电池页中一行开关 Protect battery，副文"限制最大充电到 85%"；下方图表有 85 上限线 | 开关所在行就在电池区域，下面图上画出 85 线 | 单一开关，无档位 | 借"限制线画在图上" |
| Samsung | 官方支持页：充电暂停通知 | samsung-protect-battery-notification.png | 锁屏文字 "Charging paused / Protect battery limits you to 85%" | 说明"为什么没在充" | 同上 | 借"暂停原因"文案 |

## 没找到 / 注意

- 没找到：POWER-Z PC 软件（KM003C）里的 PDO/APDO 列表页和 V/A/W 曲线页的官方截图（官网 power-z.com 超时，power-z.cn 教程只有设备屏照片）；已用设备屏照片 + open-powerz 曲线代替。
- 没找到：Home Assistant 双设定点（低/高）恒温器卡的真实截图；docs 里的恒温器卡只有单设定点。
- 没找到：AccuBattery 的"充电提醒电量线"画面（商店截图中没有）。
- EcoFlow 只有 Play 商店营销合成图，没有清晰的功率流页面；Tesla 的 "power flow" 只是 3D 房屋加引线标签，不是连线流动图。
- Pixel 官方帮助页没有配图，用的是 Android Central 转载图。
- Anker SOLIX/EcoFlow 的 Play 包名靠站内搜索拿到（com.anker.charging、com.ecoflow）。

## 结论（可借鉴的形式）

**(a) 充电器 → 双电荷泵 → 电池 的功率路径**
- 用 Home Assistant 能源分布卡的"节点 + 曲线连线 + 连线上移动圆点"：节点=充电器/泵 1/泵 2/电池，连线上标瞬时 W（或 V·A），圆点方向与速度随功率变化。
- 泵 1/泵 2 是并联还是串联要在拓扑里直接画出来；Anker 的"W 大、V/A 小"卡片可放在每个节点下。
- Tesla 的做法是"数值贴着部件、小箭头标方向"，节点少时比连线更干净，可作为窄屏的退化形态。
- Sankey 的"线宽∝功率"可用来表示损耗（输入 W 与进电池 W 之差），但只借线宽，不做多级分流。

**(b) 充电器能力 vs 实际工作点（电压 × 电流，PPS 范围）**
- POWER-Z 的数据结构值得照搬：固定档 "5V 3A…"，PPS 写成 "5.00–21.00V 5.00A"，当前请求档在档位序列里高亮。
- 图形化我们要自己补：二维 V–I 平面上画能力包络（固定档为点，PPS 为一条横带到 Imax），当前工作点为一个移动圆点；这是本次调研里没有现成参考的部分。
- open-powerz 的"序列 chip 开关 + 概览条 + Min/Max/Avg"适合做回放；同时可叠加 PDO 电压参考线，让阶梯一眼对应到档位。
- USB-C Tester 的一句话解释（"读数低于充电器额定不等于故障"）值得保留，避免误读。

**(c) 带滞回带的温度阈值**
- Battery Guru 的双把手范围滑块（低/正常/高三段着色）是最贴近的交互；ACCA 的两个温度（Cool down / Max）+ Pause 对应降档/恢复。
- FanControl 的滞回是"上升/下降分开设 + 响应时间 + 一行摘要"，我们应该照搬分开设置，并把折叠态做成 "↑3°C ↓10°C" 一行摘要。
- 画法借 Grafana 的实线/虚线 + 色带：触发线实线、恢复线虚线，两线之间画半透明"滞回带"，温度曲线在带里来回时能看出为何没有切换。三个参考都没有直接把滞回画成带，这是我们的增量。

**(d) 电流上限/限制随时间变化**
- Grafana 状态时间线（按阈值着色的区间条）适合画"各限制何时生效"，并排多条（热限、电流上限、电压上限、协议）。
- Home Assistant Power sources 的"黑色虚线压在面积图上=总量"可借为"实际电流曲线 + 虚线上限"。
- 预测或将来的限制用虚线（Battery Guru 预测段）。
- 限制生效时给原因文案（iOS 的 "Scheduled to finish…"、Samsung 的 "Charging paused / Protect battery limits you to 85%"）。

**(e) 属于路径某一段的功能开关**
- Anker SOLIX 把开关放在具体输出行里（Output AC 旁的电源按钮），符合"开关挂在对应部件上"：开关应出现在路径图的对应节点/连线旁，而不是集中在设置页。
- ACCA 的"一功能一卡 + info + 重置 + 不支持就明说 + 当前生效状态独立大块"，适合处理本机不支持某个节点的开关（灰显并说明原因）。
- iOS/Pixel/Samsung 都是"开关/互斥选项 + 下方一句效果说明"，保持这种文案结构。
- 离散档位（iOS 80/85/90/95/100）比连续滑块更适合"有意义的几档"。

文件说明：下载原件与脚本分别在 `_dl/`、`_tools/`，可删除；成品只在 `refs/`。
