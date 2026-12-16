# 上游 SM8850 驱动改动：对 15T / 15 的速度意义与移植方向

整理于 2026-12-16。对象是上游 `cyan-lamp/OPAirDrop` 的 `sm8850` 分支 beta3–beta16，以及 `origin/main` 在 `7c67d05` 之后 `kernel/source/driver` 的改动。

要回答的问题：这些改动能不能让**我们的**两台手机传得更快，哪些值得移植。

- 一加 15T：PLZ110，qcacld `5.2.1.144V`，固件 `WLAN.GNG.2.0-01536`；
- 一加 15：qcacld `5.2.1.137C`，没有实机。

## 结论

- **对 15T，上游的驱动改动里没有哪一项有证据能让大文件明显变快。**
  - 15T → Mac 已经跑在 HE80 两条空间流上：平均 81 MB/s 超过了单流的物理上限（推算见"现有数据"一节）。`peer_max_tx_nss`、对端速率同步这类"把 1 流修成 2 流"的改动，在 15T 上找不到要修的东西。唯一的例外是每次传输开头那一段：vdev 平时停在窄速率，这段要靠测量 T1 确认。
  - 接收比上游慢：我们 54–61 MB/s，上游 70.93 MB/s。上游与此相关的改动是 OOR / 2K 跳帧投递（beta13），但我们的驱动没有对应计数，日志答不了"这类丢帧有多少"。所以先做测量 T2，再决定移不移植。
  - 对端连着家里 36 信道 AP 时，它 16 个时隙里只有 7 个在 149 上。这是目前最大的瓶颈，上游的驱动改动都不碰它。
- **对一加 15，上游测试机 PMA120 用的是同一份 137C 基线。** `peer_max_tx_nss=2` 和"PASSTHRU vdev 不设 APF"在 137C 上更可能有意义，改动也小，建议直接做。
- **最先值得做的是遥测：** 上游 main 的 DP RX 统计和 rx_err 计数，加上 beta16 的 MSDU_END 尾分片修正。它们本身不提速，但没有它们，就判断不了接收侧的改动有没有用。
- 核对日志时还发现两件与上游改动无关、但可能影响速度的事，见"现有数据"第 4、6 条：
  - vdev 平时停在 20 MHz / 1 流；
  - 我们发出的 ADDBA 响应有一半被固件丢弃。

## 背景：上游改了什么，我们凭什么判断

上游 SM8850 的驱动改动**只以二进制提交**，提交的是 `kernel/sm8850/qca_cld3_peach_v2.ko.gz`（beta15 起移到 `kernel/`）。这个模块的情况：

- 基线 `5.2.1.137C`；
- vermagic `6.12.69-android16-6`；
- 测试机 OPPO PMA120 / Android 17。

一部分改动的源码出现在 `origin/main` 的 `kernel/source/driver`（`a4d4170`、`266274c`）：

- DP RX/TX 统计、rx_err 计数；
- `dp_rx_sg_create` 防护；
- 149-wide / MWS / MCC / modem_mode 0..4。

其余几项**只有二进制**，只能看反汇编：

- `peer_max_tx_nss`；
- PAS STA 的 vdev 参数；
- 对端速率同步；
- OOR/2K 投递；
- scatter-len peek；
- MSDU_END 尾分片；
- APF 跳过；
- 强关 recycle。

| 上游提交 | 版本 | 驱动内容（提交信息 + 反汇编） |
| --- | --- | --- |
| `3bcdccf` | beta7 | target 对端和假 BSS 的 peer assoc 填 `peer_max_tx_nss=2`；PASSTHRU vdev 跳过 APF |
| `0e557d5` | beta8 | PAS STA vdev UP 后设 `STA_KICKOUT=0`、`SMPS_INTOLERANT=1`、`NSS=2`、`CHWIDTH=2`；强关 `dp_rx_buffer_recycle`；DP RX/TX 统计 |
| `6f1612e` | beta10 | `dp_rx_sg_create` 空指针防护（我们已有自己的修法） |
| `8f93744` / `e67b8ca` | beta11 / 12 | 对端 PHYMODE / CHWIDTH / NSS 同步。beta11 还带了 `AMPDU=1` 上限和窄带降级，beta12 撤掉 |
| `511aa3a` | beta13 | OOR、2K 跳帧的 RAW 帧交给协议栈，2K 跳不发 DELBA（`passthru_rx_err_deliver`，默认 1） |
| `48b17fd` | beta14 | RAW A-MSDU scatter-len peek；OOR 丢帧日志 |
| `34cf7cb` | beta15 | `passthru_sta_149_wide`、MWS 查询、MCC 配额 / RTS-CTS、`modem_mode` 0..4 |
| `62fd1a6` | beta16 | MSDU_END 改从尾分片读；OOR 静默丢帧诊断；`OPAIRSHAREBA: response` 加 `req=` |

**上游的数字只有汇总值**，没有逐项前后对比。来源是 beta15，PMA120，单文件 1,896.77 MB：

- 发送端到端 90.15 MB/s：L3 5 秒稳态 95.1–100.1 MB/s，平均 107.9 MPDU/PPDU，HE80 MCS11；
- 接收端到端 70.93 MB/s，峰值 96.36 MB/s。

对端是什么设备、有没有连家里 Wi-Fi，都没写。这些数字与我们的不是同一部手机、同一个对端、同一份固件，只能当量级参考。

**我们的判断依据有三类：**

1. **反汇编。**
   - 对象：上游 beta16 模块，原始字节 sha256 `1aa18d7f…`，即 `origin/sm8850:kernel/qca_cld3_peach_v2.ko.gz` 解压后的文件。
   - 工具：树里 `clang-r547379` 的 `llvm-objdump -dr --no-show-raw-insn --disassemble-symbols=<函数>`。
   - 对比：与我们 canoe、op15-kmi6 的模块比较函数、模块参数（`__param_str_*`）和日志格式串。
   - 结构体偏移取自我们自己编出的带调试信息的模块：`/root/build/opd15t/out/wlan/`、`/root/build/op15/out/wlan/`。
2. **源码：** `git diff 7c67d05..origin/main -- kernel/source/driver`。
3. **我们的实机日志：** 出处见"现有数据"一节。

## 逐项分析

速度预期分四档：无 / 小 / 可能 / 很可能。"依据"按编号写在表后。

| # | 改动 | 我们现在 | 15T 速度 | 15 速度 | 风险 | 工作量 |
| --- | --- | --- | --- | --- | --- | --- |
| 1 | `peer_max_tx_nss=2`（beta7） | 两处 assoc 都是 0 | 小 | 可能 | 低：与原厂行为一致 | 两处各一行，加参数 |
| 2 | 对端速率同步（beta11/12） | 没有；`passthru_awdl_peer_param` 可手动发 | 未知，看 T1 | 未知 | 低–中 | 约 60 行 |
| 3 | UP 时 vdev `NSS=2` / `CHWIDTH=2`（beta8） | 没有 | 无 | 无 | 低 | 不做 |
| 4 | UP 时 `STA_KICKOUT=0`（beta8） | 只在主机侧忽略 kickout | 无 | 无 | 低 | 一行 |
| 5 | UP 时 `SMPS_INTOLERANT=1`（beta8） | 没有 | 小，未知 | 未知 | 低 | 一行；可先在运行时试 |
| 6 | 强关 RX buffer recycle（beta8） | 按 INI | 无：INI 已关 | 未知：看 dmesg | 低 | 一行 |
| 7 | PASSTHRU vdev 跳过 APF（beta7） | 144V 已跳过；137C 没有 | 无 | 可能 | 低 | 一行（只改 op15） |
| 8 | OOR / 2K 跳帧 RAW 投递、2K 不发 DELBA（beta13） | 原厂行为 | 可能（接收），无数据 | 同左 | 中 | 约 150 行，要照反汇编重写 |
| 9 | RAW A-MSDU scatter-len peek（beta14） | 另一种修法（等 100 µs） | 无 | 无 | 低 | 不做 |
| 10 | DP RX 统计 + rx_err 计数（main） | 没有 | 无（遥测） | 无 | 低 | 约 150 行，有源码 |
| 11 | MSDU_END 从尾分片读（beta16） | 同样的错 | 无（遥测） | 无 | 低 | 约 20 行 |
| 12 | ADDBA 响应日志加 `req=`（beta16） | 日志里能推出来 | 无 | 无 | 低 | 一行 |
| 13 | `passthru_sta_149_wide`（beta15） | 大文件传输时断开 5G Wi-Fi | 无（维护者 AP 在 36） | 同左 | 中 | 中，有源码 |
| 14 | MCC 配额 / RTS-CTS（beta15） | 没有 | 无（大文件时已断 5G） | 同左 | 中 | 中，有源码 |
| 15 | MWS 查询、`modem_mode` 3/4（beta15） | 有 0–2 | 无数据 | 无数据 | 中 | 中，有源码 |

**依据**

1. **`peer_max_tx_nss`。**
   - 上游 `opairshare_target_ensure`（0x37657c，内联了 assoc）在 0x376d74 执行 `strb #2, [x23,#0x154]`；`wma_mon_mlme_vdev_up_send` 在 0x3aea14 执行 `strh #0x202, [x23,#0x154]`。0x154 / 0x155 是 `peer_max_tx_nss` / `peer_nss`。
   - 我们的 `opairshare_target_send_assoc()`、`opairshare_sta_create_fake_bss()` 用 `kzalloc` 后只填 `peer_nss`，所以这个字段是 0。原厂 `wma_send_peer_assoc()` 专门保证不发 0，注释写着 "Send non-zero max peer tx nss to FW when this field is not filled"。
   - 字段的含义是"对端能发几条流"，影响的是固件对我们**接收**方向的设定，不是我们发送的速率控制。
   - 15T 上 Mac → 15T 的每秒峰值 92 MB/s（736 Mbps）超过单流上限，说明接收方向至少有时是两流，所以 15T 上的收益最多是"小"。137C 的固件是否更在意这个字段，只能在 15 上测。
2. **对端速率同步。**
   - 上游 `__wlan_hdd_wondertap_set_fixed_tx_rate()`（0x626bd4）设完 vdev 参数后，调用 `opairshare_awdl_update_peers_rate(vdev, bw, nss)`（0x36bca8）。在 `bw >= 2` 时，它对每个已关联的 target 对端发三个参数，并打 `OPAIRSHAREPEERBW`：
     - `WMI_PEER_PHYMODE`：HE80 为 18，VHT80 为 10；
     - `WMI_PEER_CHWIDTH = bw`；
     - `WMI_PEER_NSS = nss`（nss 为 1–2 时）。
   - target 对端关联后，上游也补发一次 80 MHz / 2 流。
   - 它针对的情形是：awdld 把 vdev 切窄时，固件也把对端降了；切回宽时对端没恢复。
   - 我们的 81 MB/s 说明至少那一次对端是宽的；第二次及以后的传输如何，日志里没有。awdld 在传输中途的空档（`RATECTL_RECOVER_WIDE`）也会做一次"窄→宽"，见"现有数据"第 4 条。
3. **UP 时设的 NSS / CHWIDTH 立刻被覆盖。** 我们的日志里，`OPAIRSHARESTAUP` 之后 0.45 ms 就是 `OPAIRSHARERATE ... bw=0 nss=1`：wonder 在 tap 初始化时重放缓存的窄速率。`awdl-stack.sh` 的 `VEN_*` 默认是 `1 0 1 1 7`，上游也一样。
4. **固件 kickout。**
   - 固件对假 BSS（`00:25:00:ff:94:73`）报了 15 次 kickout，reason 1，即重传失败过多。主机侧已按上游 `1115290` 忽略，日志为 `lim_delete_sta_util: Invalid STA limSystemRole: 7`。
   - 关掉固件 kickout，不会减少发往假 BSS 的帧，只是不再报告。
5. **SMPS_INTOLERANT。**
   - 固件说明：这个 vdev 不能用 SMPS action 帧动态降低接收流数。
   - 假 BSS 不存在，SMPS 帧到不了真实对端。如果固件真在这个 vdev 上做动态 SMPS，对端照样发两流，我们就收不全。
   - 日志看不出固件做没做。不用重编，可以用 `passthru_awdl_vdev_param` 写 `0x71 1` 直接试（T3）。
6. **RX buffer recycle。**
   - 上游在 `wlan_cfg_soc_attach()`（0x43e420）里无条件执行 `strb wzr, [x20,#0x341]`，0x341 是 137C 的 `dp_rx_buffer_recycle_enabled`。
   - 15T 每次加载都打印 `dp_rx_page_pool_alloc: RX buffer recycle disabled from INI`，去重后 18 次，说明已经是关的。
   - 15 的 INI 开没开，看同一行日志就知道。
7. **APF。**
   - 144V：`wma_is_apf_mode_allowed()` 要求 `opmode == QDF_STA_MODE`，PASSTHRU vdev 不会被设 APF。
   - 137C：`wma_post_vdev_create_setup()` 只看 vdev 类型是不是 STA，所以 PASSTHRU 的 STA vdev 也会被设 active APF mode。上游 beta7 在这里加了跳过。
   - 效果取决于 INI 里的 active APF 模式，目前未知。照 144V 的写法补一个 opmode 判断，风险很低。
8. **OOR / 2K 跳帧。**
   - **上游怎么做：** 新增 `passthru_rx_err_deliver`（`.data+0x10e20`，默认 1）、`opairshare_pas_rx_err_enabled()`（0x3f3a68）和 `opairshare_pas_deliver_rx_err_frame()`（0x3f3ac8）。`dp_rx_oor_handle()`、`dp_2k_jump_handle()` 遇到 PASSTHRU vdev 的 RAW 帧时，整理后交给协议栈，2K 跳不再发 DELBA。丢弃时打 `OPAIRSHAREOORDROP why=fcs|next|frag_len|lin_len`。
   - **我们现在：** 原厂行为。OOR 帧丢弃；2K 跳时，如果 BA 是 active，就请求发 DELBA，非 ARP 帧丢弃。
   - **源码：** 这条只有二进制，main 上只有计数。
   - **什么时候会命中：** 对端离开 149 再回来时，REO 的重排窗口可能已经超时前移，之后补发的帧落在窗口外（OOR）被丢，TCP 只能再等一次重传。对端时隙越碎（7/16），越可能命中。
   - **为什么日志看不出来：** 我们没有计数；DELBA 走 `lim_send_delba_action_frame()`，PASSTHRU vdev 没有 PE 会话时只打 `pe_debug`。
   - **风险：** 绕开了 REO 的去重和排序，重复帧会交给 awdld 和 TCP。TCP 能处理，代价是多出 D-SACK。
9. **scatter-len。** canoe 的做法是：散列链在 ring 暂空时，最多等 100 µs 让硬件补齐。实测 `Invalid packet length` 从每 271 MB 7 次降到 0（canoe README）。本机日志里只有 `dm7.log` 有 7 次，与改前的数字一致；其余日志都是 0，`msdu_continuation_err` 也是 0 次。
10. **RX 统计。** main 的 `opairshare_dp_rx_stats` 只记"最后一帧"的调制参数。建议照 `opairshare_dp_tx_hist` 的做法，改成分布。
11. **MSDU_END。**
    - 我们的 `dp_rx_deliver_raw_passthru()` 有同样的问题。证据在 `pcap/rx1.pcap`、`rx2`、`rx3`、`w.pcap`：这是 wonder0 上的 radiotap，其中 `antenna` 字段就是 `hal_rx_msdu_start_nss_get()` 的结果。
      - 对端 `…32:ba` 的 1,331 个多缓冲区数据帧（≥1500 B）：NSS 和 RSSI 全是 0；
      - 同一对端的 359 个单缓冲区数据帧：NSS 全是 2。
    - 不影响速度，只影响可观测性。awdld 不读 radiotap 的 RSSI。
12. **ADDBA 窗口。** 我们的响应窗口取 `min(passthru_awdl_ba_window=256, 对端请求)`。日志里 48 次响应全是 `window=64`，说明对端（苹果）请求的就是 64。上游加的 `req=` 只是把它直接打出来。
13. **149-wide。**
    - 只在**本机**连着 149 信道 20/40 MHz 的 AP 时起作用：把 STA vdev 的起始容器升成 80 MHz，与 AWDL 同频，不用断网。
    - 上游的数字：一加 13 在 20 MHz 149 + 5G 移动数据下，9.36 GB 接收 79.19 MB/s。之前断网方案的 68–72 MB/s 出自另一次测试，不是同一次对照。
    - 维护者的 AP 在 36 信道，用不上。它也改变不了对端的时间表。
14. **MCC 配额。** 只在本机 5G Wi-Fi 在另一个信道、而且传输时仍保持连接时才有意义。我们的 `RadioSession` 在大文件传输期间会断开 5G，所以对大文件无效。上游这项默认也是关的。
15. **MWS / `modem_mode` 3/4。** 都是蜂窝共存档位，上游没有给出分档数据，我们也没有。

## 我们现有数据能说明什么

数据出处（维护者本机）：

- 内核日志：`/root/build/opd15t/app-dmesg{,2..6}.log`、`dm7.log`、`devtest*-dmesg*.log`，都是 2026-12-14/15 的实机传输。`app-dmesg4` 与 `app-dmesg5` 时间上有重叠，下面的计数都已去重。
- 抓包：`/root/build/opd15t/pcap/`。
- 驱动提交说明：`/root/build/opd15t/port` 的 `fa137f7` 等。
- 速度：`README.md`"能多快"一节的测速表。

1. **15T → Mac 已经是两流 HE80。**
   - Mac 不连家里 Wi-Fi 时，1 GB 随机数据平均 81 MB/s，约 648 Mbps 的文件净荷；每秒峰值约 103 MB/s，约 824 Mbps。
   - HE80 单流最高 MCS11、0.8 µs GI 的物理速率是 600.5 Mbps，再算上 MAC 开销只会更低。所以这次发送的大部分时间必然在两流上（HE80 两流 MCS11 为 1201 Mbps）。
   - 驱动提交 `fa137f7` 记录同类发送约 190 个 MSDU / 聚合 PPDU，聚合也不差。
2. **接收方向也见到两流。**
   - Mac → 15T 每秒峰值 92 MB/s，超过单流上限；
   - 抓包里单缓冲区数据帧的 NSS 都是 2（依据 11）。
   - 接收 BA 窗口是对端定的 64（依据 12）。按每个 MPDU 是 4 子帧、约 5.3 KB 的 A-MSDU 算，64 个约 340 KB，两流下约 2.3 ms，不构成上限。
3. **我们和上游的差距：**

   | 场景 | 我们 | 上游 | 判断 |
   | --- | --- | --- | --- |
   | 15T → Mac，Mac 不连家里 Wi-Fi | 68–81 MB/s | PMA120 90.15 MB/s | 差约 10%，已是两流 HE80，驱动能改的空间小 |
   | Mac → 15T，同上 | 54–61 MB/s | PMA120 70.93 MB/s；一加 13 91.4 MB/s | 差 15–30%，原因未知 → T2 |
   | 对端连着 36 信道 AP | Mac → 15T 26 MB/s；iPhone → 15T 4.6 MB/s；15T → iPhone 20–25 MB/s | — | 对端只有 7/16 时隙在 149，驱动改不了 |

4. **vdev 平时停在 20 MHz / 1 流。**
   - awdld 每秒看一次 `awdltun0` 的收发字节：≥32 KB 就把 vdev 切宽，即 `wonder-ven rate 2 2 1 2 9`；连续 6 秒低于 32 KB 切回窄，即 `1 0 1 1 7`。
   - 驱动把这两组值直接写进 vdev 的 `CHWIDTH` / `NSS`。`passthru_awdl_auto_rate=1` 只是不固定 MCS，不影响这两个参数。
   - 日志里 `OPAIRSHARERATE` 去重后有 19 次 `bw=0 nss=1`、6 次 `bw=2 nss=2`。
   - 因此每次传输开头最多有 1 秒，vdev 是窄的。传输中途出现空档时，`RATECTL_RECOVER_WIDE` 还会先切窄再切宽。
   - 固件会不会把 vdev 的 `CHWIDTH` / `NSS` 套到 TDLS 对端的数据帧上，日志答不了 → T1。
   - 如果会，影响最大的是小文件和照片：整个传输可能都落在窄速率里。
5. **其他已经排除的：**
   - RX recycle 已由 INI 关掉（依据 6）；
   - 固件 kickout 只针对假 BSS，主机已忽略（依据 4）；
   - `Invalid packet length` 修复后为 0（依据 9）。
6. **我们发出的 ADDBA 响应有一半被固件丢弃。**
   - 48 次响应里，21 次成功；25 次 `status=1`，即 `WMI_MGMT_TX_COMP_TYPE_DISCARD`；2 次 `status=3`，即对端没回 ACK。
   - 例：对端 `…e5:58` 在 15 秒内重发了 6 次 ADDBA 请求，全部 `status=1`（`app-dmesg5.log`，33555–33570 s）。
   - 在此期间，这个对端发给我们的数据没有 BA，只能逐个 MPDU 发。
   - 原因未查明。一种可能：响应按 `chanfreq=e->freq` 发出时，射频不在那个信道。
   - 上游的 ADDBA 响应路径看来与我们相同（日志格式只多了 `req=`），没有处理这一点。
7. **日志答不了的：**
   - 发送和接收的逐帧 NSS / 带宽分布：要读 `opairshare_dp_tx_hist`，日志里没有存过；
   - REO 的 OOR / 2K 丢帧数；
   - vdev 窄速率是否作用于对端；
   - 15 上的一切。

## 建议的落地方向与顺序

原则：凡是改变行为的，都放在模块参数后面；默认值先保持现状，与原厂行为对齐的纠错除外。A/B 测试用同一个模块切换参数，不重编。

**第 0 步：不重编，先测。** 测量 T1、T2，可选 T3，见下一节。

**第 1 步：一次重编，canoe 和 op15 两个包都做，风险低。**

1. **遥测。**
   - 移植 main 的 `opairshare_dp_rx_stats` 和 rx_err 计数（`dp_rx.c` / `dp_rx_err.c`，有源码）；
   - 同时做 beta16 的尾分片修正：读 MSDU_END 时取散列链最后一个分片的 TLV，radiotap 也一起受益；
   - 把"最后一帧"改成 nss / bw / mcs 分布；
   - `OPAIRSHAREBA: response` 加 `req=`。
2. **`peer_max_tx_nss`。** 新参数 `passthru_awdl_peer_max_tx_nss`，默认 2，写 0 退回旧行为。target 对端和假 BSS 两处都改。
3. **只改 op15 包：APF。** 在 APF 的判断里加上 `opmode == QDF_STA_MODE`，与 144V 一致。
4. **只改 op15 包：recycle。** 先在 15 上看 `RX buffer recycle` 那行日志，是"enabled"才移植强关。
5. **可选：** UP 时设 `STA_KICKOUT=0`。只是让日志干净，不期待提速。

**第 2 步：看测量结果再定。**

- T1 显示窄速率阶段有 20 MHz / 1 流的大帧：
  - 先改 awdld 的窄速率，让它不再降 `CHWIDTH` / `NSS`。这不动驱动。
  - 如果第二次传输的带宽、流数仍不对（宽→窄→宽之后对端没恢复），再移植对端同步，放在新参数 `passthru_awdl_peer_sync` 后面，默认 0。
- T2 显示接收有可观的 TCP 丢包或乱序：先用第 1 步的计数确认来自 `oor_drop` / `j2k_*`，再照反汇编重写 `passthru_rx_err_deliver`，默认 0，做 A/B。
- T3 显示 `SMPS_INTOLERANT` 能让接收变快：再写进 UP 流程。
- 第 6 条（ADDBA 响应被丢）单独查，与上游无关。

**暂不做：**

| 改动 | 理由 |
| --- | --- |
| UP 时设 vdev `NSS` / `CHWIDTH` | 0.45 ms 后被窄速率覆盖 |
| 15T 上强关 recycle | INI 已经关了 |
| scatter-len peek | 我们的等待修法已经把错误降到 0 |
| MWS 查询、`modem_mode` 3/4 | 只是诊断和蜂窝档位，没有数据 |
| MCC 配额 | 大文件传输时已断开 5G |
| 149-wide | 维护者用不上；会改 STA 起始容器，GNG 2.0 上没验证过。以后可以为 AP 在 149 窄带的用户单独评估 |
| `AMPDU=1` 上限、窄带降级 | 上游 beta11 自己引入、beta12 撤掉的回归 |

## 怎么验证

先在手机上定义一个快照函数（`adb shell` 后 `su`）：

```sh
P=/sys/module/qca_cld3_peach_v2/parameters
O=/data/local/tmp/opd-snap.txt
snap() {
  { echo "== $1 $(date +%s)"
    for f in opairshare_dp_tx_hist opairshare_dp_tx_stats opairshare_ba_stats \
             opairshare_awdl_target_state opairshare_native_raw_delivered \
             opairshare_native_raw_incomplete opairshare_native_raw_bad_headroom; do
      echo "$f: $(cat $P/$f 2>/dev/null)"
    done
    echo "tun rx=$(cat /sys/class/net/awdltun0/statistics/rx_bytes) tx=$(cat /sys/class/net/awdltun0/statistics/tx_bytes)"
    grep -E '^(Tcp|TcpExt):' /proc/net/snmp /proc/net/netstat
  } >> $O
}
```

`opairshare_dp_tx_hist` 只统计成功发出的 ≥1024 B 数据 MSDU（我们发的 TCP 段），两次读数相减即可。各栏的下标含义：

- `bw`：0=20、1=40、2=80、3=160 MHz；
- `nss`：0=1 流、1=2 流，是硬件枚举，从 0 起；
- `pt`：4=HE；
- `mcs`：下标就是 MCS 值，15 表示 15 及以上；
- `ppdu`：每个 PPDU 的 MSDU 数，分 9 档；
- `txcnt`：发送次数。

**T1：发送的带宽 / 流数，以及窄速率阶段（两次发送）。** 对应第 1、2 项和"现有数据"第 4 条。

```sh
dmesg | grep OPAIRSHARERATE | tail -1      # 闲置 ≥10 秒后应为 bw=0 nss=1
snap T1a     # 然后 15T → Mac 发一个约 200 MB 的文件，等它传完
snap T1b
sleep 15
snap T1c     # 然后 15T → Mac 发 1 GB 随机数据，等它传完
snap T1d
grep RATECTL /data/user/0/com.oshare.airdrop.sm8850/files/kernel/state/awdld.log | tail -6
```

判定：

- **`T1d − T1c`（1 GB）：**
  - `nss` 下标 1 应占绝大多数，`bw` 下标 2 应接近 100%。
  - 如果吞吐 ≥75 MB/s，而 `nss` 全落在下标 0，说明固件没填这个字段，只能退回吞吐推算。
  - 如果吞吐明显低于第一次传输、`bw` 或 `nss` 降了，说明宽→窄→宽之后对端没恢复 → 做第 2 项。
- **`T1b − T1a`（从窄速率开始的 200 MB）：**
  - `bw` 下标 0 或 `nss` 下标 0 占 bulk 的 5% 以上 → 窄速率确实作用到对端，按第 2 步改 awdld。
  - 接近 0 → vdev 的这两个参数不影响 TDLS 对端，第 2 项和"窄速率"都可以放下。
- **对照组（可选，再发一次 200 MB）：** 闲置 ≥10 秒后，先执行

  ```sh
  echo "0x15 2" > $P/passthru_awdl_vdev_param
  echo "0x22 2" > $P/passthru_awdl_vdev_param
  ```

  手动切宽，再发同一个文件。比 T1a→T1b 快 10% 以上，说明窄速率开头有代价。

**T2：接收丢包（Mac 不连 / 连家里 Wi-Fi 各一次，1 GB）。** 对应第 8 项（OOR/2K）。

```sh
# Mac 上
netstat -s -p tcp > /tmp/tcp0
# 手机上
snap T2a
# Mac → 15T 发 1 GB 随机数据，传完后：
snap T2b                      # 手机
netstat -s -p tcp > /tmp/tcp1 # Mac
diff /tmp/tcp0 /tmp/tcp1 | grep -E 'packets sent|data packets'
dmesg | grep -c 'OPAIRSHAREBA: response'   # 传输前后各记一次
```

让 Mac 连上家里的 36 信道 Wi-Fi，再做一遍（T2c / T2d）。判定：

- 先算 Mac 的重传率：`data packets ... retransmitted` 的增量除以 `data packets` 的增量。
- 再看手机 `TcpExt` 里 `TCPOFOQueue` 的增量占 `Tcp InSegs` 增量的比例。上游也用 `TCPOFOQueue` 增量作健康指标。
- 两种条件下两者都 <0.1%：REO 丢帧不是瓶颈，第 8 项不做，接收差距要到别处找（awdld、CPU、对端）。
- 连家里 Wi-Fi 那次 ≥1%：先上第 1 步的计数，确认来自 `oor_drop` / `j2k_*` 后再做第 8 项。
- 传输中途同一对端又出现 `OPAIRSHAREBA: response`：说明 BA 被拆过，也指向第 8 项，或"现有数据"第 6 条。

**T3（可选）：SMPS_INTOLERANT / KICKOUT，运行时试。** AWDL 起来后执行：

```sh
echo "0x71 1" > $P/passthru_awdl_vdev_param   # SMPS_INTOLERANT=1
echo "0x60 0" > $P/passthru_awdl_vdev_param   # STA_KICKOUT=0
dmesg | grep OPAIRSHAREVDEVPARAM | tail -2     # status=0 才算发出
```

然后重复 T2 里"Mac 不连家里 Wi-Fi"那一次，每种设置各跑两遍取平均。接收稳定快 5% 以上才算有效；`STA kickout` 日志消失只说明第二条生效，不代表提速。

**一加 15 用户：**

```sh
dmesg | grep -E 'RX buffer recycle|dp_rx_page_pool'
```

装上第 1 步的模块后，再跑 T1、T2。

## 来源

- **上游提交：**
  - `origin/sm8850`：`3bcdccf`、`0e557d5`、`6f1612e`、`8f93744`、`e67b8ca`、`511aa3a`、`48b17fd`、`34cf7cb`、`62fd1a6`；
  - `origin/main`：`a4d4170`（dp_rx / dp_rx_err / dp_tx 遥测）、`266274c`（149-wide / MWS / MCC）；
  - 上游文档：`origin/sm8850:kernel/README.md`、`CHANGELOG.md`、`docs/EHT80-VHT80-PLAN.md`。
- **反汇编的函数，地址取自上游 beta16 模块：**

  | 函数 | 地址 |
  | --- | --- |
  | `opairshare_awdl_update_peers_rate` | 0x36bca8 |
  | `opairshare_target_ensure` | 0x37657c |
  | `wma_post_vdev_create_setup` | 0x37e35c |
  | `wma_mon_mlme_vdev_up_send` | 0x3ae080 |
  | `dp_rx_process_be` | 0x3bb36c |
  | `opairshare_pas_rx_err_enabled` | 0x3f3a68 |
  | `opairshare_pas_deliver_rx_err_frame` | 0x3f3ac8 |
  | `dp_2k_jump_handle` | 0x3fb1a8 |
  | `dp_rx_oor_handle` | 0x3fc6a4 |
  | `wlan_cfg_soc_attach` | 0x43e420 |
  | `__wlan_hdd_wondertap_set_fixed_tx_rate` | 0x626bd4 |

  `wma_mon_mlme_vdev_up_send` 里内联的 `WMI_VDEV_SET_PARAM` 参数号：`0x11` / `0x12` / `0x13` / `0xb7`（bmiss，我们也有）；`0x60`（STA_KICKOUT）；`0x71`（SMPS_INTOLERANT）；`0x22`（NSS）。CHWIDTH 走 `wma_vdev_set_param`。
- **模块参数对比：** 上游独有的是 `opairshare_dp_rx_stats`、`passthru_rx_err_deliver`、`passthru_sta_149_wide`、`passthru_mcc_quota`、`passthru_mcc_rtscts`、`passthru_coex_mws_query`、`passthru_coex_5gnr_pwr_limit`、`passthru_coex_chavd_delay`、`passthru_coex_disable_mcc_tdm`。我们独有的是 `opairshare_dp_tx_hist`、`passthru_awdl_target_max`、`passthru_awdl_bw_account`、`passthru_awdl_keep_owner`。
- **我们的代码：**
  - `/root/build/opd15t/port`（分支 port8850）：
    - `core/wma/src/wma_opairshare_awdl_target.h`：`opairshare_target_send_assoc`、`passthru_awdl_vdev_param`、`passthru_awdl_peer_param`；
    - `core/wma/src/wma_utils.c`：`opairshare_sta_create_fake_bss`、`wma_mon_mlme_vdev_up_send`；
    - `core/hdd/src/wlan_hdd_wondertap.c`：`__wlan_hdd_wondertap_set_fixed_tx_rate`；
    - `core/wma/src/wma_opairshare_awdl_ba.h`：ADDBA 响应；
    - `dp/wifi3.0/dp_tx.c`：`opairshare_dp_tx_hist`；
    - `dp/wifi3.0/dp_rx_err.c`：`dp_rx_oor_handle`、`dp_2k_jump_handle`。
  - `crates/awdl/src/bin/awdld.rs`：`RateController`。
  - `tools/awdl-stack.sh`：`VEN_*`、`RATE_WIDE` / `RATE_NARROW`。
- **137C 对照树：** `/root/build/op15/tree`，`wma_dev_if.c` 里的 APF 判断。
