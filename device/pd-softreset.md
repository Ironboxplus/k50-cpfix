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
* 建议（未实现）：在 PE 报告 TYPEC_ONLY_SNK、而本次连接曾是 PPS 时，由 cpfix 在进程上下文
  调用 TCPM 的 Error Recovery（等同一次软件重插）。这是“重新连接”而不是“不断开”，需要用户
  决定；属于新的对外动作，必须先在台架上确认对该充电器有效。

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
* App：`ParamsTest` 与内核参数表 17 项完全一致；`ParseTest` 检查 `startup_guard=0`
  在保存其他参数后保留。

## 8. 未解决的风险

* P11 未上机。需要在真实软复位时确认：日志只出现 “failed to tune PDO” 而没有
  “MTK_ADAPTER_ERROR / TUNE -> EXIT”，泵保持 0x04，下一次请求被接受。
* 事件 B 型（软复位后充电器不再响应）P11 不能避免断开：Hard Reset 由 TCPM 发出；P11 只让
  关泵推迟到下一周期（≤ 约 1 s 内由请求失败或守护处理）。
* `startup_guard=1` 作为默认值重新引入了用户此前遇到的“正常充电也被切断”的风险，原因
  尚未查明（第 5 节）。
* P11a 依赖 `mtk_pd_adapter` 在 cpfix 之前加载（modules.load 中第 128/295 行，早于
  pd_cp_manager）；若未加载，cpfix 整体拒绝加载（全有或全无）。
