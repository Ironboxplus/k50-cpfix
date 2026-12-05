# TUNE 中收到 PD 软复位：证据、P11 设计与剩余问题

2026-11-29 根据设备日志和 `vendor_boot_b` 中实际加载的厂商模块整理。本文件只引用已核对的
二进制和日志；推测一律标注为“假设”。

## 1. 结论

已证实：

* 事件 A（180.15 s）和事件 B（359.21 s）的 TUNE 请求失败，原始 TCPM 返回码都是 12，
  即 `TCP_DPM_RET_DROP_RECV_SRESET`（收到了充电器发来的 Soft_Reset）。`mtk_pd_adapter`
  把 12 归入 `MTK_ADAPTER_ERROR`(4)，厂商 TUNE 因此关两颗泵、请求 5 V，充电断开。
* 厂商 TUNE 对其他非零结果（REJECT=3、ADJUST=5）本来就留在 TUNE、不保存这一步的设定值、
  下一周期重试。P11 只把“与本次请求对应的返回码 12”改成这一条现成路径。
* 事件 A 中软复位后 34 ms 合同已重新建立（9440 mV / 4500 mA），软复位后 17 ms 的采样两泵
  仍在开关（0x0A = 0x04）、总 IBUS 2286 mA。断开是厂商 EXIT 造成的，不是软复位造成的。
* 事件 B 中软复位之后没有重新建立合同；约 385 ms 后 TCPM 自己发出 Hard Reset（EXIT 的 5 V
  请求返回 13），之后 TCPM 报告 `PD_CONNECT_TYPEC_ONLY_SNK`，PE 不再就绪，直到重新插拔。
* 事件 C（开机）：`startup_guard` 编译默认值为 0，`cpfix.conf` 里没有这一项，于是开机后
  守护只观察；TUNE 中两泵都不开关（0x10 / 0x00）持续约 80 s，直到厂商 HOLD。

未证实：

* 充电器为什么发 Soft_Reset。6 次软复位都发生在请求升高时（+20/+40/+100 mV），但请求
  比测得 VBUS 高出的幅度（302–1202 mV）落在 635 次成功请求的分布内（中位 394 mV，
  最大 1224 mV），统计上不能区分（见第 6 节）。
* 事件 B 中充电器在软复位后为什么不发 Source_Capabilities。
* 开启 `startup_guard=1` 后用户看到的 474 次 recoveries 中有多少是误判。

## 2. 返回码核实

运行中模块的 srcversion 与 `vendor_boot_b` 中的文件一致：tcpc_class F425EFB0F08512D72606E21、
rt_pd_manager 4D5AD8FFC0B3F9A5F2ACAA0、tcpc_mt6375 6B5A8181142AC7EC37DE8FA；
`pd_cp_manager.ko` 与 `tests/fixtures/vendor/pd_cp_manager.ko` 字节相同。新增夹具
`tests/fixtures/vendor/tcpc_class.ko`、`mtk_pd_adapter.ko` 取自同一 ramdisk（见 README）。

| 日志中的值 | 来源函数 | 含义 | 二进制证据 |
|---|---|---|---|
| 12 | `tcpm_dpm_pd_request`（阻塞） | `TCP_DPM_RET_DROP_RECV_SRESET` | `tcpc_class` 的 `bk_event_ret_name[12] = "SReset1"`；`pd_handle_soft_reset+0x104` `mov w1,#0xc` 后调用 `pd_notify_tcp_event_buf_reset` |
| 13 | 同上 | `TCP_DPM_RET_DROP_SENT_HRESET` | `bk_event_ret_name[13] = "HReset0"` |
| 17 | 同上 | `TCP_DPM_RET_DROP_PE_BUSY` | `bk_event_ret_name[17] = "PEBusy"` |
| 25 | 同上 | `TCP_DPM_RET_BK_TIMEOUT`（阻塞等待超时） | `bk_event_ret_name[25] = "BKTOUT"`；**主会话假设的 TOUT_PS_RDY 不成立** |
| -16 | `tcpm_set_apdo_charging_policy` | `TCPM_ERROR_INVALID_POLICY`：`pd_connect_state != PD_CONNECT_PE_READY_SNK_APDO(8)` | `+0xdc` 比较 `tcpc+0x28ba` 与 8，不等则 `+0x124` `mov w0,#-0x10` |
| -19 | `tcpm_inquire_pd_source_cap` | `TCPM_ERROR_PE_NOT_READY` | `+0x3c`：pd_inited 位或 `pe_ready` 为 0 时 `mov w20,#-0x13` |
| pd state 9 / 2 | rt_pd_manager 通知 | `PD_CONNECT_HARD_RESET` / `PD_CONNECT_TYPEC_ONLY_SNK` | 参考源码 `tcpm.h` enum pd_connect_result；-16 分支比较的 8 与该枚举一致 |

`mtk_pd_adapter:pd_set_cap_xm`（.text 0x1b00）：type 2/3 走 `tcpm_dpm_pd_request`、type 0 走
`tcpm_set_apdo_charging_policy(…, 4, …)`、type 1 走 `tcpm_set_pd_charging_policy`，三条路径在
`+0x10c` `mov w22,w0` 汇合；打印 `[pd_set_cap_xm] type:%d mV:%d mA:%d ret:%d` 的是原始码；之后
`0→0、21→3(REJECT)、6→5(ADJUST)、其他→4(ERROR)`（`+0x11c..+0x140`）。

`tcpm_put_tcp_dpm_event_bk`（.text 0xcb48）只对掩码 0x4c0000（TIMEOUT 22、DISCARD 18、
UNEXPECTED 19）重试，12 不重试，直接返回调用者（`+0x7c`、`+0xc0..+0xcc`）。

参考源码（结构与上述二进制一致，作为命名依据，不作为装机代码的替代）：
Rohail33/Realking_xiaomi_xaga @ 267394110efabd659eda20183a41f386fbb552c0

* `drivers/misc/mediatek/typec/tcpc/inc/tcpm.h` L541–577 `enum tcp_dpm_return_code`，
  L347–372 `enum tcpm_error_list`（-16 INVALID_POLICY、-19 PE_NOT_READY），L38–53
  `enum pd_connect_result`
  https://github.com/Rohail33/Realking_xiaomi_xaga/blob/267394110efabd659eda20183a41f386fbb552c0/drivers/misc/mediatek/typec/tcpc/inc/tcpm.h#L541-L577
* `drivers/misc/mediatek/typec/tcpc/tcpm.c` L1954 `bk_event_ret_name`、L1585–1620
  `tcpm_set_apdo_charging_policy`、L2104–2127 重试条件、L30–62 `tcpm_check_pd_attached`
  https://github.com/Rohail33/Realking_xiaomi_xaga/blob/267394110efabd659eda20183a41f386fbb552c0/drivers/misc/mediatek/typec/tcpc/tcpm.c#L1954
* `drivers/misc/mediatek/typec/tcpc/pd_core.c` L1004–1011 `pd_handle_soft_reset`
  https://github.com/Rohail33/Realking_xiaomi_xaga/blob/267394110efabd659eda20183a41f386fbb552c0/drivers/misc/mediatek/typec/tcpc/pd_core.c#L1004-L1011
* `drivers/power/supply/mtk_pd_adapter.c` L328–366 `pd_set_cap_xm`；`adapter_class.h` L69–85
  https://github.com/Rohail33/Realking_xiaomi_xaga/blob/267394110efabd659eda20183a41f386fbb552c0/drivers/power/supply/mtk_pd_adapter.c#L328-L366
* `drivers/misc/mediatek/typec/tcpc/pd_process_evt_snk.c` L402–416（SinkWaitCap /
  PSTransition 超时：硬复位计数未满则 Hard Reset，否则请求电压为 5 V 时报告 Type-C only）、
  `tcpci_timer.c` L254 `PD_TIMER_SINK_WAIT_CAP 310–620 ms`

上述结论由 `tools/verify_sreset_contract.py` 在 CI 中逐条检查（负对照：`--sreset-code 11`、
`--p11b-bias -4` 必须失败）。

## 3. P11 补丁点

厂商 TUNE 请求（`pd_cp_manager:pdm_main_sm`，函数 .text 0x103c）：

```
+0x124c 2288: ldr  w9, [x19,#0x28c]        ; 上次被接受的 request_voltage
+0x1258 2294: madd w8, w8, w11, w9          ; + final_step * 20
+0x1260 229c: csel w20, w8, w22, lt         ; min(…, vbus_limit) -> W20
+0x1270 22ac: mov  w1, #0x3                 ; MTK_PD_APDO
+0x1274 22b0: mov  w2, w20 / mov w3, w21
+0x1280 22bc: bl   adapter_dev_set_cap_xm
+0x1284 22c0: cbz  w0, 2300                 ; S12；成功 -> msleep(200)，保存 0x28c/0x290
+0x128c 22c8: mov  w22, w0                  ; <- P11b，期望指令 0x2a0003f6
+0x1290 22cc: tbz  w8, #31, 2448            ; 日志路径："failed to tune PDO"，再比较 w22
+0x1294 22d0: cmp  w22, #0x4
+0x1298 22d4: b.ne 20cc                     ; 非 4：回到与成功路径相同的尾部
+0x129c 22d8: mov  w20,#1; str w20,[x19,#0x21c]   ; sm_status = HOLD
+0x12ac 22e8: mov  w8,#4;  str w8,[x19,#0x218]    ; state = EXIT
```

尾部 0x20cc..0x2110 在每条路径上先重新给 W0 赋值再使用，W22 是被调用者保存寄存器，
所以改 W0 只影响紧接着的那次比较。

* **P11a** `mtk_pd_adapter:pd_set_cap_xm+0x10c`，期望 `0x2a0003f6`（`mov w22,w0`）：只记录
  当前任务、时间、type(W21)、mV(W20)、mA(W19) 和原始码(W0)，不改寄存器。
* **P11b** `pd_cp_manager:pdm_main_sm+0x128c`，期望 `0x2a0003f6`：仅当
  `enable=1`、`sreset_limit>0`、W0 = 4、捕获来自同一任务且不超过 1 s 未被消费、
  type = 3、mV/mA 与本次 W20/W21 相同、原始码 = 12，且 120 s 内这是第 1、2 次（默认
  `sreset_limit=3`）时，把 W0 改成 3。厂商随后按 REJECT 的现成路径留在 TUNE：不关泵、
  不发 5 V、不保存这一步（0x28c/0x290 仍是上次被接受的值），下一周期重新计算并请求。
  第 3 次起以及所有其他失败照旧走厂商 EXIT。
* 两点都在 `/sys/kernel/cpfix/patches` 中带期望指令和命中数；P11a 显示 `observe`，
  P11b 在 `sreset_limit=0` 时显示 `observe`。`/sys/kernel/cpfix/softreset` 显示预算、
  窗口内次数、容忍次数、退出次数、最近一次原始码。拔出（S14）清空预算。

## 4. 为什么软复位期间保持泵工作是安全的

* USB PD 规范对 Soft_Reset 的定义是复位协议层、重新协商显式合同，不进入 Hard Reset 的
  vSafe0V/vSafe5V 过程（PD 3.x “Soft Reset and Protocol Error” 一节；本仓库没有存规范
  原文，引用以规范文本为准）。设备日志与之一致：事件 A 软复位后 17 ms 两泵 0x04、
  IBUS 2286 mA，34 ms 后新合同 9440 mV。
* 软复位后 TCPM 重新发出的请求就是 PDM 刚请求的值（9458 mV 按 20 mV 取整为 9440 mV），
  比 PDM 记录的“上次被接受”值高一个步进以内；下一周期 P7 夹限重新按实测 VBUS/IBUS
  约束请求，源端输出不会超出 PDM 自己请求过的值。
* 重新协商失败时，TCPM 自己的 SinkWaitCap 计时器会发 Hard Reset（事件 B），与 P11 无关；
  之后下一周期仍有这些检查：
  * TUNE 请求返回 13/14/17/25 等，归入 4，P11 不处理，厂商 EXIT；
  * `pdm_check_condition` 在任一泵 CHG_EN 读回 0、温度/JEITA、input_suspend、typec_burn、
    热限流时 HOLD/EXIT；
  * `startup_guard=1` 时，转换器不开关、ERRORHI/ERRORLO、读失败、`pd_type` 变化都会 RECOVER；
  * SC8551 自身的 OVP/OCP/UCP/温度保护不受 cpfix 影响。
  VBUS 消失时泵仍处于使能，与带载拔线相同；厂商软件在那种情况下同样只在下一周期才处理。
* 软复位反复出现时，预算让第 3 次（120 s 内）回到厂商 EXIT，不会无限停留。

所有过压、过流、温度、ERRORHI/ERRORLO 判断都没有被修改。

## 5. 启动守护

* (a) `startup_guard` 默认改为 1；`service.sh` 的 KEYS 与 `CPFIX_PARAMS` 由
  `tests/ksu_flag_test.sh` 比对。App 仍不在设置页显示该项（576e91a 的意图），但
  `cpfix.conf` 中用户写的 `startup_guard=0` 不会在 App 保存其他参数时被丢弃
  （此前 `parseConf` 只认 UI 参数，会把它删掉）。
* (b) P11 容忍的软复位不算失败设定值：P11b 在 S12 之后清除 `request_failed`
  （`cpfix_start_pd_failed(ret, 1)`）。同一样本中的 ERRORHI、停止开关、`pd_type` 变化
  照样 RECOVER（`tests/startup_test.c` 回归保护）。
* (c) 健康 TUNE 中的误判来源逐项核对：
  * CP_SC_FAULT 0xcb 的瞬态标志：全部已保存日志中 0x0A 只出现 0x04、0x10、0x20、0x00、
    0x18，故障位（bit0/1/6/7）从未出现，bit3 只出现在启动 ERRORHI 0x18 中。没有误判证据，
    不改。
  * 有效位缺口、样本跨度 > 1 s：已保存日志里 S1→S6 之间的读取约 10–20 ms；没有可证的误判，
    不改。
  * `request_failed`：每次请求都会被下一次请求结果覆盖，不是跨请求粘滞；但任何非零结果都让
    下一周期 RECOVER。对 12，这正是与 P11 冲突的误判，已修复。REJECT/ADJUST（厂商留在
    TUNE）在全部日志中没有出现过，未改。
  * 单泵：厂商 `pdm_check_condition` 在 TUNE 中任一泵未使能即 HOLD，守护要求两泵开关与
    厂商一致。
  474 次 recoveries 的日志没有保存，无法判定；事件 B 那种 PE 不再就绪的循环（INIT_VBUS
  每次请求返回 -16/17/25）在守护开启时每轮都会 RECOVER，并按 2/5/15 s 退避重试，是一个
  能产生大量 recoveries 的已知来源（假设，未与 474 对应）。

## 6. 事件 B 之后 PE 不再就绪（只分析）

* 机制（代码已证实，事件顺序与日志一致）：软复位后充电器没有发 Source_Capabilities；
  SinkWaitCap（310–620 ms，实测约 385 ms）超时发 Hard Reset；之后充电器仍不响应，硬复位
  次数用完，`request_v` 为 5 V，于是 `pd_report_typec_only_charger`，PE 进入空闲，只保留
  Type-C 5 V/3 A。`tcpm_inquire_pd_source_cap` 返回 -19（pe_ready=0），`pd_prev_connected`
  仍为真（否则是 -6）。只有拔出或 Error Recovery 才会重新开始 PD。
* 厂商 PDM 的独立缺陷（二进制与参考源码一致）：
  1. 收到 `pd state = 2`（TYPEC_ONLY_SNK）后，PDM 仍按缓存的 `pd_type = 4` 和旧源能力进入
     INIT_VBUS；
  2. INIT_VBUS 在调用前就把 `request_voltage += 40`，只对 REJECT 计数，-16/17/25 都忽略，
     于是请求电压在没有任何请求被接受的情况下一路递增（8266→9786 mV，40 次），VBUS 一直
     5.2 V；
  3. 因 “failed to tune VBUS” 进入 EXIT 时没有设置 `sm_status`，EXIT 既不结束也不回 ENTRY，
     每 2.6 s 重复关泵和 5 V 请求，直到重新插拔（日志 429–630 s）。
  这些不影响安全（源端不跟随），但白白占用约 70 s，并让守护反复 RECOVER。
* 0.2.35 起由 PD 恢复后备处理（第 9 节）。上面三个 PDM 缺陷不另打补丁，理由见 9.4。

### 源端不跟随时停止升压（只分析）

* 数据（`tools/pd_request_stats.py`，klog_live / klog_nofast / dmesg_cpnoup /
  135w / klog_now 共 642 次 TUNE 请求）：6 次软复位全部在升压步（+20×2、+40×2、+100×2），
  0 次在降压步；但升压步共约 490 次、降压约 130 次，若与方向无关，6 次全落在升压的概率约
  0.79^6 ≈ 0.24，不显著。软复位时 request−VBUS 为 302–1202 mV，成功请求为 −246–1224 mV
  （中位 394）。现有数据不能证明“源端不跟随”是软复位的诱因。
* 设计草案：在 `pdm_main_sm+0x1244`（`str w8,[x19,#0x288]`，final_step 写回前；W8 为
  final_step）加观察点，若最近 N 次被接受的升压步之后 master_cp_vbus 的上升量 < 请求上升量
  的一定比例且 IBUS 未增加，则把正的 W8 改为 0（本周期不请求）。W8 = 0 时厂商在 +0x1248
  `cbz w8` 直接跳到尾部，不发请求。降压步不受影响。
* 建议先收集带原始码的更多软复位样本，再决定是否实现。

## 7. 测试

* `tests/policy_test.c` `test_sreset`：事件 A/B、预算（第 3 次退出、窗口边界、计时回绕、
  历史上限）、负对照（enable=0、limit=0、返回 0/3/5/-1、原始码 0/10/11/13/14/17/21/22/25/-4/-16、
  无捕获、type 0、电压/电流不匹配，且负对照不记入预算）。
* `tests/startup_test.c` `test_events_20261129`：事件 A 软复位后样本（容忍时 KEEP、不容忍时
  RECOVER）、事件 A 健康基线、软复位后仍出现 ERRORHI/停开关/pd_type 丢失时 RECOVER、
  事件 C RECOVER、事件 B INIT_VBUS RECOVER。
* `tools/check_event_fixtures.py`：从 `tests/fixtures/logs/event_{a,b,c}.txt` 重新确认第 1、4、
  6 节依赖的日志事实（负对照 `--expect-code 13`）。
* `tools/verify_patchpoints.py`（P11a/P11b 自动加入，+4 偏移负对照）、
  `tools/verify_sreset_contract.py`。
* `tests/policy_test.c` `test_pdr`、`tests/startup_test.c` `test_guard_backstop`：见 9.5。
* `tools/check_modversions.py --exports`：`device/tcpc_class.symvers` 与 tcpc_class 夹具导出一致
  （负对照：改 hard_reset 的 CRC 必须失败）；mtk_pd_adapter 夹具对同一表正对照。
* App：`ParamsTest` 与内核参数表 18 项完全一致；`ParseTest` 检查 `startup_guard=0`
  在保存其他参数后保留。

## 8. 未解决的风险

* P11c（0.2.36）未上机；清标志在工作队列里，与厂商新置 1 之间有毫秒级窗口，窗口内新的软复位会被一并清掉（它同样已重协商）。
* P11 未上机。需要在真实软复位时确认：日志只出现 “failed to tune PDO” 而没有
  “MTK_ADAPTER_ERROR / TUNE -> EXIT”，泵保持 0x04，下一次请求被接受。
* 事件 B 型（软复位后充电器不再响应）P11 不能避免断开：Hard Reset 由 TCPM 发出；P11 只让
  关泵推迟到下一周期（≤ 约 1 s 内由请求失败或守护处理）。
* `startup_guard=1` 作为默认值重新引入了用户此前遇到的“正常充电也被切断”的风险，原因
  尚未查明（第 5 节）。
* PD 恢复后备未上机。硬复位对 TYPEC_ONLY 有效只有 11-23 一次手动证据；硬复位期间源端按规范
  可能短暂掉到 vSafe0V。若充电器从插入起 PD 就没建立（klog_live 中 359848、369557、378736 三次
  插入均 0.6 s 后 Hard Reset → TYPE-C only，最长 46 min），后备按设计不动作。
* PDM 停止调度（sm_status=2）而最后一个 S6 样本显示泵开时，后备不动作（偏保守）。
* P11a 依赖 `mtk_pd_adapter` 在 cpfix 之前加载（modules.load 中第 128/295 行，早于
  pd_cp_manager）；若未加载，cpfix 整体拒绝加载（全有或全无）。

## 9. PE 卡住后备恢复（0.2.35，`pd_recovery`，默认开）

### 9.1 依据

* 事件 B 之后 TCPM 报 `pd state = 2`，`tcpm_inquire_pd_source_cap` 一直返回 -19；-19 来自
  `tcpm_check_pd_attached`：已连接为 sink、`pd_prev_connected=1`、`pe_ready`（tcpc+0x28cd）为 0。
  `pd_core` 的 hard reset 处理把 `pe_ready`、`pd_connected` 清 0，只有新合同才置回。
* 2026-11-23 同一充电器、同一特征（软复位→硬复位→pe_ready=no，请求 25/-16）时，手动
  `echo 5 > pd_test` 约 30 s 后 PD 恢复、重新进入 TUNE。`pd_test` 5 在 tcpc_store_property 中
  （跳转表 .rodata+0x3a2c → +0x26ec）就是事件 39（hard_reset）、3500 ms、
  `tcpm_put_tcp_dpm_event_bk`，与 `tcpm_dpm_pd_hard_reset(tcpc, NULL)` 完全相同；
  厂商 `mtk_pd_adapter:pd_send_hardreset` 也是先判 attach==1 再这样调用。
* 反例（不触发的理由）：11-22 联想 A 口头 PD 从未建立，pd_test=5 无效；11-18 在合同正常时
  手动硬复位反而掉到 5 V。所以只在“本次连接有过 PPS 合同、现在丢失”时动作。

### 9.2 设计

* 每 2 s 的 cpfix 轮询（system_wq，进程上下文）读 `tcpm_inquire_typec_attach_state` 与
  `tcpm_inquire_pd_pe_ready`：attach=1（SINK）且 pe_ready=0 记为 LOST。
* 触发条件全部满足：`enable=1 && pd_recovery=1`；本次连接 S6 样本出现过 pd_type 4；最近一次
  S6 样本两泵都未使能；LOST 连续 ≥10 s；没有正在等待结果的硬复位；距上次硬复位 ≥5 min
  （本连接前 3 次），之后 ≥30 min（不会永久停用）。
* 动作：`queue_work(system_long_wq)` 里调用 `tcpm_dpm_pd_hard_reset(tcpc, NULL)`（阻塞 ≤3.5 s，
  不在 kprobe 里）。60 s 内 pe_ready 回到 1 记 restored，否则 not_restored。
* 连接边界：S14（PDM 真正拔出才走的路径）计数 `cp_start.detaches`，轮询看到变化即清
  本连接次数与“见过 PPS”；上次硬复位时间不清，5 min 间隔跨拔插保持。
* 第二级动作 `tcpm_dpm_pd_error_recovery` 不使用：它是 Type-C 级断开（撤 Rd，源端关 VBUS，
  等同拔插，触发 PDM/cpfix 的拔出路径），没有本机证据，而且比硬复位断电更彻底。硬复位失败时
  按上述节奏重试。
* 导入（全部 `[tcpc_class]` EXPORT_SYMBOL，`device/tcpc_class.symvers`）：
  tcpc_dev_get_by_name 0xb81d8997、tcpm_inquire_typec_attach_state 0x08e9f4e2、
  tcpm_inquire_pd_pe_ready 0xca1b1bc1、tcpm_inquire_pd_state_curr 0xdb25ed86、
  tcpm_dpm_pd_hard_reset 0xd03d23f9 —— 这 5 个与装机 mtk_pd_adapter 的 __versions 相同；
  tcpm_inquire_pd_connected 0x636879b6 已在运行内核上核对。`depends=` 增加 tcpc_class，
  另有 `softdep=pre: tcpc_class`。`tcpc_dev_get_by_name` 取得的设备引用与 mtk_pd_adapter 一样
  不释放。
* `tcpm_inquire_pd_state_curr` 返回 `pd_port->pe_state_curr`（tcpc+0x28be，pd_port 在 tcpc+0x2880），
  取值 0–149，名字是 tcpc_class 的 `pe_state_name[]`：28 SNK_START、29 SNK_DISC、30 SNK_WAIT_CAP、
  32 SNK_SEL_CAP、33 SNK_TRANS_SINK、34 SNK_READY、35 SNK_HRESET、36 SNK_TRANS_DFT、
  140 ERR_RECOVERY、148 IDLE1、149 IDLE2。只用于显示和日志，不参与判断。

### 9.3 状态

`/sys/kernel/cpfix/pd_recovery` 一行：`on tcpc attach pe_ready pd_connected pe_state apdo_seen
pumps_off lost_ms attempts hard_resets restored not_restored pending ret_valid last_ret last_age_ms
last_restore_ms sample_age_ms`。dmesg 前缀 `cpfix: pd_recovery:`。

### 9.4 与启动守护、PDM 缺陷的关系

* 守护（startup_guard=1）在 INIT_VBUS 第一次请求失败后就 RECOVER → 厂商 HOLD；EXIT 在
  sm_status=1 时重读源能力回到 ENTRY（pdm_main_sm+0xb08 起），ENTRY 清 init_count 并重算
  sm_status（+0x720）。所以缺陷 2（盲目升压 40 次）每轮只发 1 次请求，缺陷 3（init_count≥40
  时不设 sm_status 的 EXIT 循环，+0x7c4）到不了。PD 恢复后下一个 ENTRY 用新的源能力，正常启动。
* 两者不打架：后备只看 TCPM 状态和“泵已关”，不写 PDM 任何字段；守护的判断不读后备状态；
  硬复位期间 PDM 的请求在 TCPM 的 tcpm_bk_lock 上排队，失败一次，守护按 2/5/15 s 退避。
* startup_guard=0（应急）时：硬复位在 ramp 结束前（事件 B 约 68 s）恢复 PD 则 ramp 请求直接
  成功；若晚于 ramp 结束，PDM 停在缺陷 3 的 EXIT 循环（buck 5 V 充电）直到重新插拔。
  不为此打补丁：把这个 EXIT 改成 HOLD 会让 PD 未恢复时反复进入不充电的 INIT_VBUS，比现状差。

### 9.5 测试

* `test_pdr`：事件 B 时间线（372.0 s 首次硬复位、30 s 后恢复、之后 2 h 不再动作）、10 s 持续性
  与中途恢复重新计时、源端永不应答 3 h（前 3 次间隔 5 min，之后 30 min，从不停止）、拔出后
  次数重置但间隔保持、计时回绕、负对照（关、本连接无 PPS、泵开、未连接、PE 就绪）各 2 h 0 次。
* `test_guard_backstop`：事件 B 20 min，守护开/关各跑一次：硬复位都只 1 次、都在两泵关闭时、
  时间相同（守护不影响后备）；守护开时有 RECOVER、恢复后不再 RECOVER、TUNE 样本 KEEP；
  之后 TUNE 中 4 s 的 PE 未就绪（软复位）不触发。旧代码（桩）上这两组共 17 项失败。

## 10. 部署与验收清单（0.2.35，未执行）

部署前：确认装机版本 `cat /sys/kernel/cpfix/version` 为 0.2.34-ab925042671e；`cat
/sys/module/tcpc_class/srcversion` 为 F425EFB0F08512D72606E21（与夹具一致，否则不装）。

1. 先 `rmmod cpfix`，`insmod cpfix.ko enable=0`：dmesg 每个点 `verified`，`pd_recovery: type_c_port0 found`；
   `/sys/kernel/cpfix/pd_recovery` 中 `tcpc=1`，充电器插着时 `attach=1 pe_ready=1 pe_state=34`。
2. `echo 1 > /sys/module/cpfix/parameters/enable`；KSU 模块用 0.2.35 zip 更新，重启后再查一遍。
3. 正常 PPS 充电：`apdo_seen=1`，`hard_resets=0`，`lost_ms=-1`。
4. 真实软复位（P11）：dmesg 有 “tcpc received soft reset” 和 “failed to tune PDO”，没有
   “MTK_ADAPTER_ERROR”；`/sys/kernel/cpfix/softreset` 的 tolerated +1；泵保持 0x04；
   `pd_recovery` 的 lost_ms 若出现应在数百 ms 内回到 -1，`hard_resets` 不变。
5. 真实 TYPEC_ONLY（事件 B 型）：`pd state = 2` 后约 10–12 s 出现
   `pd_recovery: PE not ready for … hard reset 1 of this connection` 与 `hard reset returned N`；
   之后 60 s 内 `PE ready … after the hard reset`、`pd state = 8`、PDM 重新 INIT_VBUS→TUNE；
   `pd_recovery` 中 restored=1。若 not_restored 增加，记录 last_ret 和 pe_state，5 min 后应有第 2 次。
6. 任何时候 `hard_resets` 增长都只能在 `pumps_off=1` 时；同一连接两次间隔 ≥5 min。

回退（任选，由轻到重）：`echo 0 > /sys/module/cpfix/parameters/pd_recovery`（只关后备，
写入 cpfix.conf 可开机保持）；`sreset_limit=0` / `startup_guard=0` 分别关 P11 / 守护；
`echo 0 > …/enable` 全部原厂行为；KSU 管理器停用模块并重启，或装回 0.2.34 zip。

## 11. 0.2.36：发出的软复位、pd_soft_reset HOLD、按插入调度轮询

### 11.1 2026-11-30 日志（0.2.35 装机，同一 20 W PPS 充电器，约 2.26 A / 8.7 V，两泵 0x04）

* (A) 42685.6 s、42742.5 s：`[pd_set_cap_xm] type:3 mV:9074 mA:4500 ret:11` → MTK_ADAPTER_ERROR →
  TUNE→EXIT；45 ms 后 `sink vbus 9060mV 4500mA type(0x84)`，合同已重建。
* (B) 42840.239 请求返回 0；42840.852 “tcpc received soft reset.”；42840.885 新合同 9560 mV；
  下一 PDM 周期 42841.4928 `PDM_SM_HOLD state = 3, pd_soft_reset=1` → TUNE→EXIT。
* (C) 42612.09 收到软复位，7 ms 后 TCPM 自己 Hard Reset，VBUS 0 → TYPEC_ONLY（pd state 2）。
  后备 42623.1 发硬复位（第 1 次，返回 25 = BKTOUT），PE 一直未就绪，42643 重新插拔才恢复。

### 11.2 改动与为什么正确

* **P11b 增加原始码 11**。`bk_event_ret_name[11] = "SReset0"`（TCP_DPM_RET_DROP_SENT_SRESET），
  只来自 `pd_send_soft_reset+0x104`（`mov w1,#0xb` → `pd_notify_tcp_event_buf_reset`），TCPM 不重试，
  `pd_set_cap_xm` 归入 4。和 12 一样是“本次请求被软复位打断、合同随后重协商”，(A) 中 45 ms 后合同
  就回来了。处理与 12 完全相同（改成 REJECT、留在 TUNE、不保存这一步），共用预算。
* **P11c** `pd_cp_manager:pdm_check_condition+0xb8`，期望 `0x340001c9`（`cbz w9`）：
  * 二进制事实：`pdm_main_sm+0x24c` 每周期调用 `get_soft_reset_status()`，存到 pdm+0x232；
    `pdm_check_condition+0xb4` 读它，非 0 时在**所有其他条件之前**返回 1（HOLD，可选打印
    “pd_soft_reset=%d”），TUNE 随即 HOLD→EXIT。厂商只在 EXIT 且 sm_status=HOLD 时
    `set_soft_reset_status(0)` + `msleep(500)`（`pdm_main_sm+0xb1c..+0xb30`），以及拔出时清标志。
  * 动作：仅当 enable=1、sreset_limit>0、PDM 状态 = 3（TUNE）、pdm pd_type = 4、tcpc 显示
    attach=SINK 且 pe_ready=1 且 pe_state = 34（SNK_READY）、预算允许时，把 W9 置 0。`cbz` 跳到
    +0xf0，即厂商原有的其余检查（温度、JEITA、使能读回、input_suspend、typec_burn、电量、FCC 等），
    这些一项都不改；任何一项成立照样 HOLD。
  * 清标志：在工作队列里调用同一个导出函数 `set_soft_reset_status(0)`（不在 kprobe 里调用）；
    清除完成前再次命中不再计数。P11b 刚容忍过的同一次软复位（5 s 内）引起的标志 HOLD 也不重复计数。
  * 为什么安全：pe_state = SNK_READY 说明软复位之后已经收到新的 PS_RDY，合同就在此刻；厂商自己对
    这个标志的反应也只是 EXIT→5 V→重新 ENTRY，并不认为源端不可信，标志本身不带别的信息。若软复位
    后接着 Hard Reset（(C)），PE 不在 SNK_READY，P11c 不动作，照旧厂商 EXIT。
  * kprobe 里只读 tcpc 的三个字节（三个 inquire 函数都是单条 `ldrb`），无锁、无睡眠。
* **启动守护**：守护在 S6（状态分发前）判定，早于 TUNE 中的 `pdm_check_condition`；P11c 不改守护读的
  任何量。P11b 对 11 与对 12 一样清 `request_failed`。`tests/startup_test.c test_events_20261130`。
* **(C) 不在 PDM 层处理**，只记录：本连接内 TCPM 自己的硬复位和后备的硬复位，充电器都没有响应
  （后备返回 BKTOUT）。这台充电器在这种状态下硬复位没有帮助，但也没有坏处（两泵早已关，VBUS
  已是 0/5 V）；11-23 有一次手动硬复位有效的记录，所以后备保持不变。
* **轮询调度**（2 s 工作：温度、FCC 上限、PD 恢复后备）：deferrable、`system_power_efficient_wq`。
  每次先读电池温度，最后读 `usb` / `mtk_charger_type` / `mtk-master-charger`（厂商模块按名字查的
  三个 supply）的 ONLINE：任一为 1 就 2 s 后再排队，全为 0 就停止。不依赖 PDM，QC/HVCHG/DCP
  充电时同样轮询（P6 和 FCC 上限需要温度）。`power_supply_reg_notifier` 的回调只对这三个 supply 的
  变化 `queue_delayed_work(…, 0)`（原子链：不读属性、不加锁；已排队则不提前，避免充电时每次 supply
  变化都多跑一次），电池等周期性变化不唤醒。模块加载时注册通知后先跑一次。三个 supply 都读不到或
  通知注册失败时照旧一直轮询。重新插入时温度样本已超过 10 s，按“过期 = 热”不放宽，直到这一次立即
  读到新样本。PD 恢复后备只在 attach=SINK 且本连接出现过 pd_type 4 时读 PE。

### 11.3 验收（未执行）

部署前 `cat /sys/kernel/cpfix/version` 为 0.2.35-65fbe90…；tcpc_class srcversion 同第 10 节。

1. `insmod cpfix.ko enable=0`：dmesg 中 P11c `verified 0x340001c9`；`patches` 中 P11c 命中数在
   充电时每个 PDM 周期增长（每次 `pdm_check_condition` 都经过）；`pd_recovery` 末尾 `psy_notifier=1`；
   P12 `verified 0x52800061`。
2. 拔掉充电器 10 s 后 `pd_recovery` 显示 `polling=0 online=0 online_known=1`；插入（PD 和 QC 各一次）后
   立即 `polling=1 online=1`，`batt_temp_age_ms` < 2000。若拔掉后仍 `online=1`，说明三个 supply 中有一个
   不反映插拔，需改名单（未上机核实）。
3. (A) 型：dmesg 有 `ret:11` 和 “failed to tune PDO”，没有 “MTK_ADAPTER_ERROR / TUNE -> EXIT”；
   `softreset` 的 tolerated +1，`last_pd_code=11`；泵保持 0x04。
4. (B) 型：有 “tcpc received soft reset”，下一周期**没有** `PDM_SM_HOLD … pd_soft_reset=1`；
   `softreset` 的 `flag_tolerated` +1、`flag_clears` +1；随后出现
   `set_soft_reset_status:pd_soft_reset = 0`；泵保持 0x04，TUNE 继续请求。
5. (C) 型：`flag_exits` 可增长（PE 未就绪 → 厂商 HOLD），后备行为同第 10 节。

### 11.4 回退

`echo 0 > /sys/module/cpfix/parameters/sreset_limit`（同时关 P11b/P11c，标志 HOLD 恢复厂商行为）；
`echo 0 > /sys/module/cpfix/parameters/source_limit`（关 P12）；两者都可写进 cpfix.conf；
其余同第 10 节；或装回 0.2.35 zip。

### 11.5 klog_1130 全部 TUNE 退出（及 11-29 的软复位）

“0.2.36” 列为该退出在 0.2.36 下的去向；“P12”列为软复位那一刻 P12 是否处于 HOLD（`tests/source_limit_test.c`
重放，见 12.3；11-29 B 为反事实重放）。

| 时间 (s) | 起因 | 原始码 / 标志 | IBUS (mA) | 0.2.36 | P12 |
|---|---|---|---|---|---|
| 37341.9 | 拔出（pd state 0） | - | - | 不变（正常拔出） | - |
| 42513.9 | 拔出 | - | - | 不变 | - |
| 42612.1 | 收到软复位，7 ms 后 TCPM Hard Reset，VBUS 0，TYPEC_ONLY | - | 1584（爬升中） | 不能处理（C）；后备硬复位无效（BKTOUT），重插恢复 | 否 |
| 42685.6 | 发出软复位，请求失败 | ret 11 | 2262 | P11b 留在 TUNE | 否（源仍在跟随） |
| 42742.5 | 发出软复位，请求失败 | ret 11 | 2318 | P11b 留在 TUNE | 是（3.6 s） |
| 42841.5 | 42840.85 收到软复位，下一周期标志 HOLD | pd_soft_reset=1 | 2335 | P11c 留在 TUNE | 是（21 s） |
| 43168.9 | 拔出 | - | - | 不变 | - |
| 11-29 180.2 | 收到软复位，请求失败（事件 A） | ret 12 | 2253 | P11b（0.2.35 起） | 否 |
| 11-29 359.2 | 收到软复位，385 ms 后 Hard Reset（事件 B） | ret 12 | 2267 | P11b 延后关泵；PE 丢失由后备处理 | 是 |

### 11.6 全部已存日志的 TUNE 退出（`tools/exit_audit.py`，同一时间戳只计一次）

日志：output/cpfix 下 klog_nofast、dmesg_cpnoup、dmesg_cpstuck、klog_now、cpfix-observe-135w-klog、
cpfix-observe-d678ed8-klog；panic-20261129 下 klog_after_boot、klog_live、dmesg_after_boot；klog_1130。

| 退出原因 | 次数 | 处理 |
|---|---|---|
| 拔出（pd state 0） | 6 | 厂商，正常 |
| 请求 ret 12（收到软复位） | 3 | P11b；下一周期的标志 HOLD 由 P11c（0.2.36） |
| 请求 ret 12，随后 TCPM Hard Reset | 3 | P11b 留在 TUNE，但 PE 丢失、下一周期关泵；之后由 PD 恢复后备 |
| 收到软复位 + TCPM Hard Reset（其中 2 次 TUNE 退出没有打印） | 4 | PDM 层不可修（TCPM 复位 VBUS）；PD 恢复后备 |
| 请求 ret 11（发出软复位） | 2 | P11b（0.2.36） |
| 软复位后的 pd_soft_reset 标志 HOLD | 1 | P11c（0.2.36） |
| taper 完成（CV，CP 阶段正常结束） | 2 | 厂商，正常 |
| 泵已使能但不开关（HOLD cp_enable，ERRORHI，105 s 启动与 321768） | 2 | 厂商 HOLD；启动守护（0.2.35 起默认开）更早 RECOVER |

klog_nofast 321631、321782 的 `pd_soft_reset=1` HOLD 都在 TCPM Hard Reset 之后（PE 未就绪），归入
“软复位 + Hard Reset”；P11c 对这种情况按设计不动作。

## 12. 源端限流适配（P12，0.2.36，`source_limit`，默认开）

### 12.1 依据

klog_1130 的 20 W 级 PPS 源（APDO 3.3–11 V / 4.5 A）总 IBUS 从未超过 2.44 A。TUNE 中 IBUS 停在约
2.33 A 后，厂商每周期仍把请求加 final_step×20 mV（始终 4500 mA），请求一路到 10.1 V，而 master_cp_vbus
停在约 8.8 V——源已在自己的限流里，请求与实际相差 1.2 V。同一手机、同一口接 135 W 源时源一直跟随
（`observe_135w`：请求 +1.08 V，VBUS +0.76 V）。软复位多发生在 2.25–2.34 A 的这种状态（见 11.5），
“深度限流 + 大失配让源端 PD 控制器不稳”是**假设**，未证实。

### 12.2 设计

* 补丁点 `pd_cp_manager:pdm_main_sm+0x1270`，期望 `0x52800061`（`mov w1,#3`）：TUNE 请求的安静路径与打印
  路径（+0x1264 → +0x1374 → +0x1388 跳回 +0x1268）在此汇合，随后 `mov w2,w20 / mov w3,w21` 作为
  `adapter_dev_set_cap_xm` 的参数；成功时厂商把 W20/W21 存进 +0x28c/+0x290，所以下一周期从我们发出的
  值起步。读 +0x28c（上次接受）、+0x23c master_cp_vbus、+0x250 total_ibus（与 P7 夹限同周期的操作数）。
  `tools/verify_sreset_contract.py` 核对，负对照 `--p12-bias -4`。厂商打印的 “tune PDO vbus=…” 是改之前的值，
  `[pd_set_cap_xm]` 打印的是实际请求。
* 判定（`cpfix_sl_step`）：连续 4 次升压请求、**已生效**的请求升幅（last − 起点）≥150 mV，VBUS 升幅
  < 升幅的 1/4，IBUS 升幅 ≤50 mA；VBUS 升幅不足 60 mV（实测抖动 ±45）不算跟随。
* 保持：电压 = max(起点请求, VBUS + 起点时的请求−VBUS 差) + 100 mV，之后只随实测上调；电流 = 平台
  IBUS（保持期间只升）+100 mA。两者都取与厂商请求的较小值——只降不升，且不低于实测工作点 + 余量，
  所以源仍在同一限流点工作，电池电流不变（不降功率）。
* 60 s 后放行厂商的一步（PROBE）：源跟随（VBUS 升 ≥60 mV 且 ≥1/4，或 IBUS 升 >50 mA）或厂商不再升压
  → 解除；该步已生效 ≥100 mV（或 4 步）仍不跟随 → 重新保持。任何时候 IBUS 比平台低 100 mA 以上立即
  解除（源给得更少了，把请求还给厂商）。离开 TUNE（S6）或拔出（S14）复位。
* `/sys/kernel/cpfix/source_limit`；dmesg `cpfix: source_limit:` 只在状态切换时各一行。

### 12.3 测试（`tests/source_limit_test.c`，轨迹由 `tools/extract_tune_trace.py` 从原始日志提取）

* klog_1130：保持开始于 42739.0、42819.5、42941.1，探测后 43008.1 重新保持；42742.5、42840.85 两次软复位
  时处于保持，42612.1、42685.6 不在；每次修改都 ≤ 厂商请求且 ≥ 实测 + 余量；`source_limit=0` 不改任何请求。
* observe_135w：46 次 TUNE 请求，0 次保持、0 次修改（负对照）。
* klog_live 11-29：事件 A 不在保持；事件 B 在保持（第一次保持之后为反事实：厂商从保持值按日志步长起步，
  日志请求顶在 P7 上限时按 +20 mV；实测值用日志值）。
* 合成：解除（源恢复跟随）、IBUS 掉落解除、厂商降压直通、关闭、平稳/降压、跟随 2/3、升幅不足。

### 12.4 验收与回退（未执行）

同一 20 W 源充到平台后：`source_limit` 出现 `hold=1`，`sent` 电压比 `last_req` 低、电流约为 IBUS+100；
dmesg `[pd_set_cap_xm] … mA:24xx`；IBUS 不低于保持前（±50 mA）；约每 60 s 一次 `probes` +1。135 W 源下
`holds=0`。回退：`echo 0 > /sys/module/cpfix/parameters/source_limit`。

### 12.5 电流跟随（0.2.37）

**0.2.36 的漏洞**：12-03 02:11 第一次插电（SOC 44%，vbatt 4.40 V）时厂商每 2.3 s 只升 20 mV，源仍在跟随
（请求 +140 mV，VBUS +68 mV，IBUS 2.16→2.29 A），P12 没有可检测的饱和，请求一直是 4500/3690 mA；297917.587
请求 9320/3690 时收到软复位，10 ms 后 TCPM Hard Reset，这只头不再应答，后备 4 次硬复位都无效（ret 25）。
14:28 重插（SOC 24%）时厂商每步 40 mV，342244 进入保持，此后 27 min 没有软复位。差别在厂商步长（随 vbatt
变化），不在“第一次插电”。

**依据**：同一个源（固定 PDO 5 V 3 A / 9 V 2 A / 12 V 1.5 A，PDP 18 W；APDO 3.3–11 V 4.5 A）在全部已存日志
里的 TUNE 请求，按“请求电流 − 实测 IBUS”分组（`tools/sreset_rate.py`，仓库外 playground/remote/tools）：
≥1200 mA 的 1371 次请求里 8 次软复位（7 次在升压那一步，IBUS 1.58–2.33 A，并非只在高电流），<600 mA 的
701 次请求（P12 保持与 taper）0 次。PPS 请求里的电流就是源的限流点；按 4.5 A 请求一个只能给约 2.4 A 的源，
升压瞬间的电流冲击只能靠源自己的保护兜住。把限流点放在实际电流之上一点，冲击由源的 CL 吸收。统计上
（期望 4 次，见 0 次）支持但不证明这一点。

**设计**（`cpfix_sl_track`，`source_limit=1` 时生效，无新参数）：TUNE 中每次请求的电流 = min(厂商电流,
max(本 TUNE 会话 IBUS 最高值 + 300 mA, 1500 mA))；HOLD 时仍是平台 + 100 mA（更小）。只改 W21，电压不动；
上限随每次实测上调，单次请求最多让电流比已给出的多 300 mA（PPS CL 精度 ±150 mA + 采样抖动），所以厂商的
升压过程和最终功率不变。会话最高值在离开 TUNE（S6）、拔出（S14）、`source_limit=0` 时清零。保持判定未改。

**测试**：`test_track`（下限、随实测上调、厂商更小时用厂商值、关闭、新会话、跟随源 12 步不保持、20 mV 步长
饱和时 11 次请求内保持、02:11 形态不保持只跟随）；`event_c_1203` 中 297917.586 那次请求由 3690 mA 改为
2595 mA；`replug_1203` 有保持且不变量成立（该轨迹录于 0.2.36 P12 开启时，R 行是已改过的请求，保持时刻
不等于设备上的 342244，只作不变量检查）；135 W 轨迹电压一次不改、电流都等于跟随上限（46 次请求里实测
IBUS 从未超过发出的电流，即跟随上限在这次 135 W 爬升中一次都没有卡住）。

**验收**：`/sys/kernel/cpfix/source_limit` 的 `tracked` 在每次 TUNE 增长、`ibus_high` 为本次最高 IBUS；dmesg
每个 TUNE 会话一行 `source_limit: tracking current`；`[pd_set_cap_xm] … mA:` 不再是 4500/3690，而是约
IBUS+300。20 W 源在 SOC 40–60%（20 mV 步长）首次插电不再在 ~20 W 断开。

**结果（12-03 上机，否定）**：0.2.37 下 20 W 源仍在 IBUS 2.06 A、请求 2379 mA 时软复位。限流点不是原因，
跟随逻辑保留到 PHYCTRL9 试验结束后再删（不同时改两个变量）。

## 13. MT6375 PHYCTRL9 试验（0.2.38，`tcpc_phy9`，默认不动）

### 13.1 依据（12-03 调试日志 `pd_dbg_info.dbg_log_en=Y`）

- 手机发出的请求 218/218 收到充电头的 GoodCRC；充电头发来的 Accept/PS_RDY 有重发（同一 MessageID 收到两次，
  `Repeat msg`），即充电头没收到手机芯片自动回的 GoodCRC。只丢这一个方向。
- 丢失率随总线电流变：IBUS<2000 mA 93 次 AMS 重发 2 次（2%），≥2000 mA 60 次重发 10 次（17%）。与驱动处理
  延迟、其他 I2C 活动无关；通路电阻与 135 W 源同量级。
- 重发撞上未排空的接收缓冲（RX_OVERFLOW），再丢一次充电头就软复位；这只头软复位后接不住硬复位。
- 手机发请求时总线早已空闲；回 GoodCRC 时紧跟在充电头发完之后。两者差在发送时刻，PHY 和线路是同一套。

### 13.2 寄存器

| 芯片 | 寄存器 | 值 | 厂商注释 |
|---|---|---|---|
| MT6375 | PHYCTRL9 0xAC | 0x3C | "Retry period = 26.208us" |
| MT6362 | PHYCTRL9 0xAC | 0x3C | "Retry period = 24.96us" |
| MT6360 | PHY_CTRL12 0xCB | 0x3C | "Retry period setting, 416ns per step" |
| RT1718S | PHYCTRL9 0xAC | （chrome-ec 只定义不写） | — |

三颗同源芯片都设在 PD tInterFrameGap 下限 25 µs 附近。公开资料没有位定义。两种读法：(a) PHY 发送前（含自动
GoodCRC）的帧间隔；(b) 自己发送收不到 GoodCRC 时重试前的等待（PD3 tRetry ≤195 µs）。60 µs 在两种读法下都合规
（GoodCRC 须在 tTransmit 195 µs 内开始）。若是 (b)，手机的请求从不重试，改了看不到变化——那时结论是“这个寄存器
不管 GoodCRC 时刻”，不是“间隔不是原因”。

厂商驱动只在 `mt6375_tcpc_init` 写它（probe；`tcpci_init` 另一调用点是 Attached.SRC 退出，手机作 sink 时不走），
所以运行时写入保持到重启。MFD regmap（`dev_get_regmap(5-0034)`，16 位地址，bank 0 = TCPC 0x4E，无缓存）就是
TCPC 驱动自己用的那个，regmap 锁与驱动互斥。手机上没有 debugfs/`/dev/i2c-5`/`mt6375-dbg`，只能由模块写。

### 13.3 实现（`kernel/cpfix_phy.h`）

- `/sys/module/cpfix/parameters/tcpc_phy9`：0 = 开机值；0x3C–0xFF = 原始值（436.8 ns/步，60 µs = 0x89）。
  写入即生效；不进 CPFIX_PARAMS、cpfix.conf、开机白名单，重启或重装模块回到不动。与 `enable` 无关。
- 第一次写之前读出当前值，必须是 0x3C 否则不动（`err=-EPROTO`）；写后回读，不一致立即写回开机值（`err=-EIO`）。
- rmmod 写回开机值。
- `/sys/kernel/cpfix/tcpc_phy9`：每次 cat 读一次寄存器：`now= now_ns= read= want= boot= writes= err=`。

### 13.4 试验方法

同一只 20 W 源、同一根线，`dbg_log_en=Y`，记录器在跑。A/B 用同一个模块在会话之间切换（不重装）：
`echo 0x89 > …/tcpc_phy9` 与 `echo 0 > …/tcpc_phy9`，每次切换前后 cat 节点确认 `now`。
指标：≥2 A 时 AMS 的重发率（`Repeat msg`/RX_OVERFLOW，`pd_repeat_load.py`），基线 17%（10/60）；软复位次数。
约 60 个 ≥2 A AMS 若重发 ≤2 次（对 10/60），Fisher 单侧 p≈0.015，可认为有效；重发率不变则否定 (a)+间隔假设
或说明寄存器不是 (a)。回退：`echo 0 > /sys/module/cpfix/parameters/tcpc_phy9` 或 rmmod。

**结果（12-04，否定）**：0x89 下 1–2 A 的重发率从 1.4% 升到约 19%（26 次中 5 次；对 <2 A 基线 4/181 单侧
p=0.004），1.62 A 时软复位后硬复位、PD 死到拔出。说明此寄存器确实影响充电头能否收到 GoodCRC，且是加长更坏。
已恢复 0x3C。约 40 个公开 MT6375 内核（5.10–6.12）都写 0x3C，没有改它的先例；不再试。

## 14. 快速接收路径（0.2.39 加入；0.2.40 起 `tcpc_rx_fast` 默认开、写入 cpfix.conf）

### 14.1 依据

- 升级为软复位的那一步：充电头第一次没收到 GoodCRC，约 1 ms 后重发、再约 1 ms 发第三份；MT6375 能存两条，
  厂商 5.10 工作线程在第一条到达后 2–3 ms 才读走，第三份撞满缓冲（RX_OVERFLOW）不被确认 → Soft_Reset。抓到的
  软复位（370568、376947）前都有 RX_OVERFLOW。
- MediaTek 自己在新版驱动（OnePlusOSS mt6993 kernel_device_modules-6.12 的 tcpc_mt6375.c / tcpci_alert.c）把
  这条路径改成：threaded IRQ 里直接处理、`tcpci_alert(tcpc, false)` 不再每次 set_alert_mask(0)/(mask)、
  ALERT 与 ALERT_MASK 一次 bulk_read、循环到没有待处理的 alert。

### 14.2 实现（`kernel/cpfix_rxfast.h`）

| 点 | 位置 | 作用 |
|---|---|---|
| R1 | mt6375_irq_work_handler+0x0 | 改跑 cpfix_rx_work：厂商同样的步骤和顺序；快速轮之后读 ALERT/MASK，有未屏蔽的待处理就再来一轮 |
| R2 | tcpci_alert+0x64 `blr x20`（get_alert_status） | 在该线程里改调 cpfix_rx_get_status：0x10–0x13 一次读，屏蔽值暂存 |
| R3 | tcpci_alert+0x90（get_alert_mask） | 直接给暂存值，不走 I2C |
| R4a/b | tcpci_alert+0xc4 / +0x24c（set_alert_mask(0)/(mask)） | 待处理位只有 PD 消息位（RX、TX 完成、RX 溢出）时跳过；有其他位（CC、电源、硬复位、厂商位等）照厂商屏蔽 |

- 去掉屏蔽切换后不会再有新的 PD_IRQB 边沿，所以快速轮后显式检查待处理位；之后照厂商读 0x1DF 锁存。
- 一次工作最多 3 轮快速轮，之后回到厂商方式（例如 typec_role 未知时 tcpci_alert 提前返回、不清 RX，厂商会
  留着屏蔽 0，这里同样）。
- 结构偏移（ddata = work − 0x58：dev +0、rmap +8、tcpc +0x18、irq +0x90；tcpc alert_done +0x2d18、计数 +0x1798）
  由加载时比对厂商指令字确认（cpfix_rx_layout，CI 用 tools/verify_rx_layout.py 对 fixture 查），不符则不能打开。
- rmmod：先注销探针，再等仍在 cpfix 代码里的线程退出（计数），再卸载。
- `/sys/kernel/cpfix/tcpc_rx`：fast ready works rounds fast_rounds loops skipped_io inside。

### 14.3 试验

基线与开启各录一次 `tools/k50_tcpc_trace.sh`（ftrace 独立 instance）+ `tcpc_trace_analyze.py`：父中断 → 消息读出
的时间、I2C 次数；同时比较 RX_OVERFLOW / 软复位次数（`pd_repeat_load.py`）。回退：`echo 0 > …/tcpc_rx_fast`。

### 14.4 结果与上线（0.2.40）

一次完整会话（12-04，0.2.39 + fast=1，0.2.37 电流跟随同时开启，25.6 min，SOC 30→63%，约 20 W）：

| | 请求 | 重发（≥2 A） | 重发（<2 A） | RX_OVERFLOW | 软/硬复位 |
|---|---|---|---|---|---|
| 基线 pdlog_370566（0.2.37，fast=0） | 288 | 13/107 | 4/181 | 有 | 有，最终掉快充 |
| 快速路径 | 524 | 1/88（p=0.002） | 0/436（p=0.007） | 1 | 0 |

（单侧 Fisher。）works 1124、fast_rounds 1777/1787、省 I2C 5340 次、inside 0。tcpci_alert → get_message p50 0.87 → 0.56 ms。

- 意外：第一份消息的 GoodCRC 丢失（重发）本身大降，不只是溢出被挡住。与 13 节 60 µs 变差合起来的解释（未证实）：
  充电头等 GoodCRC 的窗口紧，厂商路径在 Accept/PS_RDY 到达时正对 TCPC 做 8–10 次 I2C，可能拖晚自动 GoodCRC。
- 0.2.40：`tcpc_rx_fast` 进入 CPFIX_PARAMS（默认 1、0–1），开机按 cpfix.conf 加载，App 设置页有开关。布局比对不符时
  加载照常成功、自动置 0（R1 仍检查 ready）。0.2.37 电流跟随保留：验证会话是两者同时开的。
- 未动：父中断 → pd_evt 的 GM30 + MFD 段（约 1.4–2.2 ms），尾部 POWER_STATUS / MTST1 读。
- 回退：`echo 0 > /sys/module/cpfix/parameters/tcpc_rx_fast`，或在 App 里关，写入 cpfix.conf 后开机也保持关。

## 15. PD 恢复改为 Type-C 重新连接（0.2.42，`pd_recovery` 仍是 0/1 开关，默认开）

### 15.1 依据（2026-12-06 03:3x 现场，0.2.41，2dcf/657b 头，`output/hist/dmesg_1206_033816.txt`、`dmesg_hr2.txt`）

- 562209.299、562213.122：`Repeat msg C:3:7` + RX_OVERFLOW（头没收到 GoodCRC 而重发，撞满缓冲，14.1 的机制，
  请求 8682 mV / 2276 mA，≥2 A）。562213.127 头发 Soft_Reset（`pd_set_cap_xm` ret 12，P11 tolerated）。
- 软复位握手里头连发 src_cap / soft_reset：手机两次 `Discard`、第二次 RX_OVERFLOW → PE 走
  SEND_SRESET_STANDBY → SNK_SEND_SRESET → SNK_HRESET；`HResetFailed` ×3（总线被头占着）→ .149 `HardResetAlert`
  （收到头的 Hard Reset），`FaultAlert=0x20`（auto discharge failed）。
- 之后 `ps_change` 一直是 2：VBUS 从未掉到 0（PDM 读到 ~5.15 V），SNK_DISC 等 470 ms 没有 src_cap → 再硬复位，
  共 3 次 → 562214.566 `SRC NoResp` / `TYPE-C Only Charger!`，pd state 2。PDM 每 ~18 s 请求一次，ret 25。
- 后备硬复位 562223.6、562524.0：`hard_reset_done` 发出成功，VBUS 照旧不动，只等一个 470 ms 窗口（次数已用完）
  就 NoResp，`tcpm_dpm_pd_hard_reset` 返回 25。0.2.41 加载以来后备 5 次 0 次恢复；连同 11-30、12-03 共 10 次以上
  0 次恢复。每次都是拔插后恢复。

### 15.2 动作

- `tcpm_typec_error_recovery(tcpc)`（tcpc_class +0xc7a4，EXPORT_SYMBOL，CRC 0xd6ee591c，已加入
  `device/tcpc_class.symvers`，CI `--exports` 核对）：拿 typec 锁；typec_state（tcpc+0x2500）已是 1
  （ErrorRecovery）则不动；否则 `typec_cc_open_entry(tcpc, 1)`（反汇编所见：记新状态、停 35/36 号计时器、关 VCONN、排一个通知工作、
  `tcpci_source_vbus` / `tcpci_report_power_control`、开 39 号计时器），
  复位 typec 计时器 50–57，开 TYPEC_TIMER_ERROR_RECOVERY（47 号，`tcpc_timer_timeout[47]` = 25000 µs，
  即 Type-C 规范 tErrorRecovery 下限）；返回 0。到时进入未连接，重新识别 Rp → 全新 Attached.SNK、PD 从头协商。
  不等 PE，不阻塞；在工作项里调用，不持 cp_pdr_lock（断开会通知 power_supply）。
- `tcpm_dpm_pd_error_recovery` 不用：先投 DPM 事件 40，PD 未连接时（这里的情况）才走同一段 typec 代码。
- 触发条件与 9.2 相同：`enable && pd_recovery`、本次连接见过 pd_type 4、两泵关、PE 未就绪 ≥10 s、
  无待确认、距上次 ≥5 min（前 3 次）/ 30 min。
- 重新连接本身会让 S14 计一次拔出：待确认期间的拔出视为自己造成的，不清"本次连接"次数、不清待确认；
  60 s 内 PE 就绪（需要 PDM 再次看到 pd_type 4）记 restored。若重连后头不再给 PPS，apdo_seen 被拔出清零，
  后备不再动作，直到真正重插。PD 每次恢复后又掉线时，次数照样累计，3 次后退到 30 min 一次。
- 代价：约 1–2 s 没有 VBUS（电池供电），系统当作一次拔插（充电提示），连着电脑时 USB 重新枚举。

### 15.3 状态与 App

- `/sys/kernel/cpfix/pd_recovery`：`hard_resets=` 改名 `reattaches=`；`last_ret` 为 error recovery 的返回值（恒 0）。
- history 的 `hr` 列记 reattaches（0.2.41 及以前是后备硬复位次数）。
- App：事件"自动重连 · PD 掉线"，PD 链路行"自动重连 N 次"，设置项说明改为断开重连。

### 15.4 测试

- `test_pdr`：12-06 时间线（TYPE-C only 后 10 s 重连、自己的拔出保留待确认和次数、4 s 后恢复）；每次恢复后
  1 min 又掉线 3 h（3 次 5 min、之后 30 min，全部 restored）；重连后无 PD（apdo_seen 0）2 h 只 1 次；
  原有持续性、回绕、负对照不变。`test_guard_backstop` 同步改名。

### 15.5 验收（待真机）

- 下次掉线：dmesg `pd_recovery: … re-attach 1 of this connection`、`re-attach (Type-C error recovery) returned 0`，
  随后 `TCPC-TYPEC` 出现 ErrorRecovery/Unattached → AttachWait.SNK → Attached.SNK，PE_READY、pd state 8，
  PDM 重新 ENTRY → TUNE；`pd_recovery` 中 restored +1。
- 回退：`echo 0 > /sys/module/cpfix/parameters/pd_recovery`（App 里关、写入 cpfix.conf）。

**结果（12-06 03:58，真机，同一次卡住的连接）**：0.2.41 已在 TYPE-C only 卡了约 24 min（后备硬复位 6 次 0 次恢复）。
热替换 0.2.42（33 点 verified）后：563491.750 `re-attach 1 of this connection` → `TCPC-TYPEC:** ErrorRecovery`、
`sink vbus 0mV` → Unattached.SNK → AttachWait.SNK → .919 Attached.SNK（+0.17 s）→ 563492.586 合同 → .903 PE_READY →
pd state 8 → 563494.7 PDM INIT_VBUS 8.1 V → TUNE（两泵 0x04、enabled=3、8.6 V）。`pd_recovery`：reattaches=1
restored=1 last_restore_ms=4072 attempts=1。日志 `output/hist/dmesg_reattach_0398.txt`（开发机）。
