# OPAirDrop 全场景无线共存架构与实施计划（OnePlus 13 / WCN7851）

更新日期：2026-12-15  
目标平台：OnePlus 13（`PJZ110`，SM8750 / `sun`，高通 WCN7851 / `peach_v2`，Android 17 / ColorOS 17，内核驱动 `qca_cld3_peach_v2.ko`）  
定位：面向 **Wi-Fi 6 / Wi-Fi 7（MLO）、STA+SAP、蜂窝+SAP、双通道网络加速（WLAN+蜂窝）、双 WLAN 加速、5G 自动/NSA/SA 蜂窝数据** 等全量日常网络形态的驱动层 + 协议栈 + 应用层综合共存方案。

---

## 一、硬件射频拓扑与现役内核源码瓶颈总览

### 1.1 WCN7851（Peach v2）物理能力边界
- **双物理 MAC（`mac0` / `mac1`）**：
  - **SMM（Single MAC Mode）**：单 MAC 聚合资源，支持 5 GHz 160 MHz / 6 GHz 320 MHz 满血单链吞吐。
  - **DBS（Dual Band Simultaneous）**：`2.4 GHz` + `5 GHz / 6 GHz` 独立双 MAC 真并发（已实测 2.4G AP + 5745 MHz AWDL 满速零干扰）。
  - **SBS（Single Band Simultaneous）**：低 5 GHz（`≤ sbs_lower_band_end_freq`，通常为 UNII-1/2A `5180–5320 MHz`）+ 高 5 GHz / 6 GHz（`5500–7115 MHz`）独立双 MAC 并发。
  - **Wi-Fi 7 MLO / EMLSR**：单 STA 逻辑接口底层对应 2 条 `PM_STA_MODE` 物理链路 vdev（如 2.4G+5G、5G+6G、低5G+高5G）。
- **AWDL 现役工作信道**：
  - 固定主信道 **5 GHz ch 149（`5745 MHz`）**，发现期 20 MHz、传输期自适应切换 80 MHz（VHT80/HE80/EHT80）。
  - 历史实机已证伪：**5 GHz ch 44**（国内 iPhone 槽位图全程 `15×149 + 1×6`，无 ch 44）与 **2.4 GHz ch 6**（商用 `amss20.bin` 在 2.4G PASSTHRU+monitor 路径直接 FW 崩溃）。因此全盘方案均以 **AWDL 驻留 5745 MHz（ch 149）** 为前提设计。

### 1.2 现役内核源码中的 6 处核心共存瓶颈（源码级定位）

| # | 源码位置 | 现状逻辑 | 导致的实际故障 / 限制 |
| --- | --- | --- | --- |
| **B1** | `kernel/source/driver/wlan_policy_mgr_opairshare_sta_coexist.h:45-82` (`opairshare_sta_counterpart`) | 强校验 `mode ∈ {PM_STA_MODE, PM_PASSTHRU_MODE}` 且 `opposite == 1, own <= 1, !unexpected` | **一刀切封杀多接口**：遇到 `PM_SAP_MODE`（热点）、第 2 条 `PM_STA_MODE`（双 WLAN 加速）、Wi-Fi 7 MLO 双链路时全部判 `unexpected = true` 回退原厂表被拒绝。 |
| **B2** | `kernel/source/driver/wlan_policy_mgr_opairshare_sta_coexist.h:96-128` (`policy_mgr_opairshare_sta_freq_allowed`) | 仅放行 `5745`、`2412–2484`、非 DFS 5G（`coex=3`）或全 5G（`coex=4`） | **完全漏掉 6 GHz（5935–7115 MHz）**；`coex=3` 默认拦截 5G DFS（ch 52–144）。 |
| **B3** | `wlan_policy_mgr_get_set_utils.c:10633-10651` + `wlan_policy_mgr_core.c:4360` (`policy_mgr_allow_new_home_channel`) + `tools/awdl-stack.sh:2440-2455` (`cmd_sleep`) | 1. 5G **ch 36 @ 160 MHz** 绑定 ch 36–64（跨 UNII-2A DFS 信道 52–64），`wlan_reg_get_5g_bonded_channel_state_for_pwrmode()` 判定 `is_dfs_ch = true`；<br>2. `cmd_sleep()` 只删了 `wonder0`，未彻底拆除 `opairsharerx0`（`QDF_MONITOR_MODE`）及清除 `opairshare_aux_flags_owned` | **解释了为何“AWDL 休眠仍连不上 5G ch 36 160 MHz”**：160 MHz 触发 DFS 并发/带宽审查，而休眠态残留的 `opairsharerx0` monitor 会话或未恢复的 SMM/160 MHz 硬件模式阻塞了 160 MHz 建链；活跃态则直接被 DFS+MCC 策略拒绝。 |
| **B4** | `kernel/source/driver/wlan_policy_mgr_action.c:1140-1146` + `wlan_hdd_wondertap.c:209-251` | 仅对 `PM_PASSTHRU_5 + 2.4G` 显式下发 `PM_DBS` | 未对 **低 5G + ch149** 或 **6G + ch149** 显式请求 `PM_SBS` / `PM_DBS`，导致固件默认把 5G 非 149 STA 与 AWDL 挤在同一个 `mac0` 上跑 MCC 掉速。 |
| **B5** | `kernel/source/driver/wlan_hdd_scan.c:518-541` | `PM_PASSTHRU_MODE` 在线时仅允许 `QDF_STA_MODE` 扫描且过滤掉非白名单信道 | 6 GHz 与 DFS 信道在扫描阶段即被裁掉，系统根本搜不到 6G/DFS 路由器；SAP/第二 STA 扫描直接返回 `-EINVAL`。 |
| **B6** | 5G NR / LTE 蜂窝 MWS Coex（`qca-wifi-host-cmn/umac/regulatory/core/src/reg_lte.c:189` + WCN7851 FW WCI-2 UART） | 本机双卡电信/联通驻留 **5G NR SA Band n78（3.41–3.51 GHz）**；关 Wi-Fi 时 `rmnet_data3` 成为默认路由，后台心跳每数秒唤醒基带，经硬件 WCI-2 向 WCN7851 发 MWS Coex 事件 | Host 侧虽已跳过不安全信道切换（`skipping LTE Coex unsafe channel change`），但 WCN7851 FW 执行 **MWS TDM / DPWB SINR 测量间隙**，每 5–6 秒短暂打断 1 个 TCP 分片，触发对端 CUBIC 减窗形成 6–18 MB/s 锯齿（实测关闭移动数据或开飞行模式立即稳跑 **80–85.7 MB/s, OFO=+0**）。 |

---

## 二、全场景无线共存总矩阵（5 大类 / 18 个细分场景）

> 状态说明：`✅ 已验证` = 已在 OnePlus 13 实机跑通；`🟡 可驱动解锁` = 硬件支持，需按本文 Phase 0–3 补齐驱动/协议栈逻辑；`⚠️ 物理上限需策略协调` = 超过双 MAC 物理上限或存在频谱强冲突，需按规则自动降宽/切链路/按需让位。

### A 类：关闭 Wi-Fi + 蜂窝数据网络 + AWDL

| 场景 ID | 场景描述 | 物理/固件冲突机制 | 当前状态 | 目标共存方案 | 预期速率与体验 |
| --- | --- | --- | --- | --- | --- |
| **A1** | 关 Wi-Fi + 飞行模式 | 无蜂窝射频活动，无 WCI-2 事件 | ✅ 已验证（**83–85.7 MB/s, OFO=0**） | 保持现状作为基准线 | 80–85+ MB/s 稳态 |
| **A2** | 关 Wi-Fi + 5G 自动模式（含智能 5G/4G 切换） | 默认路由在 `rmnet_data*`，后台流量唤醒 5G n78/n41，WCI-2 触发 FW MWS TDM/DPWB 间隙 | ✅ 已验证（与 A4 同链路，`WMI_MODEM_STATE_OFF` 生效） | **Phase 1（方案 2）**：AWDL 活跃传输期由驱动按需下发 `WMI_MODEM_POWER_STATE_CMDID(OFF)` 暂停 WCI-2 退让（传完即恢复 `ON`）+ 可选 `WMI_PDEV_PARAM_MWSCOEX_SET_5GNR_PWR_LIMIT`；保留通话/数据不断网 | 65–85 MB/s 无周期锯齿 |
| **A3** | 关 Wi-Fi + 5G NSA 模式（LTE 锚点 B1/B3/B41 + NR n78/n41 EN-DC） | EN-DC 双连接同时占 LTE+NR 射频，MWS Coex 触发频次更高，4G Quick FTDM + 5G DPWB 叠加 | 🟡 驱动已实现，待 NSA 基站实测 | **Phase 1**：同 A2 + 同步配置 `WMI_PDEV_PARAM_MWSCOEX_4G_ALLOW_QUICK_FTDM=0`；若 EN-DC 硬件天线硬切仍致丢包，自动触发降级策略（提示或按开关暂停后台移动数据） | 目标 60–80 MB/s |
| **A4** | 关 Wi-Fi + 5G SA / NSA+SA 混合模式 | 当前电信/联通主用 5G NR SA n78（3.41–3.51 GHz），与 5 GHz WLAN 存在 WCI-2 协同 | ✅ 已实机验证（**64.0 MB/s 峰值，708 MB / 18s 无锯齿**） | **Phase 1**：同 A2，已在 5G NR SA n78 实测消除 5–6s 锯齿且通话/5G 驻网正常 | 64–85 MB/s 稳态 |
| **A5** | 关 Wi-Fi + 仅 4G LTE（B1/B3/B8/B40/B41） | B40/B41（2.3–2.6 GHz）主要干扰 2.4G，对 5GHz ch149 影响较小；但 B3/B7 谐波与 WCI-2 仍可能触发 4G FTDM | 🟡 驱动已实现，待 4G 环境实测 | **Phase 1**：`WMI_PDEV_PARAM_MWSCOEX_4G_ALLOW_QUICK_FTDM=0` + 同 A2 统一管理 | 目标 75–85 MB/s |

### B 类：单 Wi-Fi（Wi-Fi 5 / Wi-Fi 6 / Wi-Fi 7）+ AWDL

| 场景 ID | 场景描述 | 物理/固件并发模式 | 当前状态 | 目标共存方案 | 预期速率与体验 |
| --- | --- | --- | --- | --- | --- |
| **B1** | 连接 2.4 GHz Wi-Fi（20/40 MHz）+ AWDL | **真 DBS**（`mac0`=2.4G STA，`mac1`=5G ch149 AWDL） | ✅ 已验证（双网零干扰，高速稳态） | 保持现状；确保 `opairshare_coexist_sync_lmac` 与 `opairsharerx0` 跟随 `pas_mac` | 满速并发，Wi-Fi 不断 |
| **B2** | 连接 5 GHz ch 149 Wi-Fi（20/40/80 MHz）+ AWDL | **SCC 同频**（80 MHz 可直接共存；窄频 20/40 MHz 会拉窄同频带宽导致接收掉速） | ✅ 已实机验证（20 MHz ch 149 接收稳态 **68.1–71.6 MB/s, TCPOFOQueue delta=0**） | 80 MHz 149 信道直接同频不断网；窄频（`<80 MHz`）及非 149 / DFS 5G 在 ≥50 MB 大文件 `POST /Ask` 即提前断开并触发 `opairshare_aux_resync` 重同步 AUX 信道，传完 200 ms 自动重连（默认开启） | 满速共存，传完秒回连 |
| **B3** | 连接 5 GHz 非 149 非 DFS（ch 36–48 / 153–165，20/40/80 MHz）+ AWDL | 低 5G（ch 36–48）优先尝试 **SBS 双 MAC**；高 5G（ch 153–165）走 **5G MCC** | ✅ 已验证 5220 MHz 20MHz 可共存 | **Phase 2**：<br>1. `wlan_policy_mgr_action.c` 对 ch 36–48 + ch149 尝试触发 `PM_SBS`（若 FW 广告支持 `PASSTHRU` SBS 则直接零损耗双 MAC）；<br>2. 若 FW 仍落同 MAC MCC，发现期正常共存，高速传输期提供可选“按需独占/MCC 稳态”策略 | 发现正常；SBS 若通则满速，MCC 则中高速共存 |
| **B4** | 连接 5 GHz **ch 36–48 160 MHz**（跨 UNII-2A DFS ch 52–64）+ AWDL | 160 MHz 覆盖 5170–5330 MHz，被内核判 `is_dfs_ch = true`，且需 160 MHz 硬件模式 | ✅ 休眠态已修复通过；活跃态已有用户实测可共存 | **Phase 0 + Phase 2**：<br>1. **Phase 0（休眠零干扰）**：彻底修复 `cmd_sleep()`，休眠时拆除 `opairsharerx0` 并释放 `PM_PASSTHRU_MODE`/`QDF_MONITOR_MODE` 全部状态，确保休眠态 160 MHz 100% 原生秒连；<br>2. **Phase 2（活跃共存）**：允许主信道为非 DFS 的 160 MHz AP 在 AWDL 活跃时通过 SBS 或动态降宽至 80 MHz（UNII-1 非 DFS）建链，绝不直接拒绝连接 | 休眠态原生 160 MHz 满血；活跃态不断网/可建链 |
| **B5** | 连接 5 GHz 纯 DFS 信道（ch 52–144，20/40/80/160 MHz）+ AWDL | 含雷达检测限制，高通策略禁止单 MAC DFS MCC | 🟡 驱动已放开（待 DFS AP 实测） | **Phase 0 + Phase 2**：休眠态 100% 原生放行；活跃态若位于低 DFS（ch 52–64）且硬件支持 SBS 则走 SBS，否则在扫描/连接阶段放行并在高速传输期采用按需独占或提示 | 休眠态无影响；活跃态可连 Wi-Fi |
| **B6** | 连接 **6 GHz Wi-Fi（Wi-Fi 6E / Wi-Fi 7，80/160/320 MHz）**+ AWDL | 6 GHz（5935–7115 MHz）与 5 GHz ch149（5745 MHz）在 WCN7851 上可走 **SBS / 异频双 MAC**（320 MHz 需检查是否占满双 MAC） | 🟡 驱动已放开 6G 扫描与白名单；国家码见下「6 GHz 现状」（待 6G AP 实测） | **Phase 2**：<br>1. `policy_mgr_opairshare_sta_freq_allowed()` 与 `wlan_policy_mgr_pcl.c` 放开 `WLAN_REG_IS_6GHZ_CHAN_FREQ(sta)`；<br>2. `wlan_hdd_scan.c` 放开 6G 信道扫描；<br>3. `wlan_policy_mgr_action.c` 引导 6G STA 与 ch149 PAS 分落不同 MAC（若 6G 320 MHz 需独占双 MAC，则休眠态满血 320 MHz，活跃期降 160/80 MHz SBS 并发） | 6G 80/160 MHz 真双 MAC 满速并发 |
| **B7** | 连接 **Wi-Fi 7 MLO（2.4G+5G / 5G+6G / 2.4G+6G 多链路）**+ AWDL | 1 个逻辑 STA 对应 **2 条 `PM_STA_MODE` 链路 vdev**，触发现役 `own > 1` 拒绝 | 🟡 驱动已合入 MLO 链路归并（待 MLO AP 实测） | **Phase 2**：<br>1. `opairshare_sta_counterpart()` 识别 `wlan_vdev_mlme_is_mlo_link_vdev(vdev)`，允许同一 MLO STA 的多条链路进入白名单判定；<br>2. 优先保留与 ch149 无冲突的链路（如 2.4G 或 6G 链路走 DBS/SBS，或 5G ch149 走 SCC）；若另一条链路为 5G 非 149/DFS，利用驱动已有 `policy_mgr_mlo_sta_set_link()` 在 AWDL 传输期临时停用冲突链路（单链路保活不断网），传完调用 `policy_mgr_clear_ml_links_settings_in_fw()` 恢复 MLO 双链路 | **Wi-Fi 7 MLO 不断网 + AWDL 满速**（体验最优） |

### 6 GHz 现状（2026-12-20）

- **频段边界**：6 GHz 从 5935 MHz（2 号信道，只有 20 MHz）算起，到 7115 MHz。驱动的 `opairshare_freq_is_6g()` 原来从 5955 算（[`kernel/packs/fixes`](../kernel/packs/fixes/README.md) 0007 改了），5935 上的 STA 在 AWDL 旁边会被拒。App（`StaBand`、`CoexArbiter`、诊断）、`awdld`（stainfo）和脚本（`pick_sta_link`）用同一条链路规则：5000–5924 MHz 且不是 5745 的链路与 AWDL 分时，优先算它；其次是 5745 上窄于 80 MHz 的；否则取第一条。三边的测试共用一张表。
- **国家码**：能不能用 6 GHz 由手机 Wi-Fi 的国家决定，CN 没有 6 GHz。国行手机在国外可以在功能页手动选国家（`cmd wifi force-country-code`，默认关；只撤销我们自己设的，状态不是本次开机读到的就写「状态未知」）；设上之后 5745 被禁用的国家（例如 JP）会立即撤销并报错（rc 31）。tap 喂的是驱动自己当前的国家，而且只在这个国家下 5745 完全可用时才喂，否则不带国家（`wonder-ven` 的 CN），并说明原因；停止前若国家变了，先用一次 `iw reg get` 更新 tap 的缓存。旧驱动的 tap 每次开始和停止都把国家设成喂给它的那个；0007 起，已经允许 5745 的国家不再被改动，US 手机上的 6 GHz STA 不会因为 AWDL 被断开。
- **6 GHz 频段本身**（功能页「6 GHz 频段」，默认关）：OPLUS 的 Wi-Fi ini 写着 `BandCapability=3`（只有 2.4 + 5 GHz），驱动根本不注册 6 GHz 频段，国家码再怎么改也出不来。我们的 qca 加载时可以带 `passthru_band_capability=<位图>`（1 = 2.4、2 = 5、4 = 6 GHz；0 = 跟随 ini；加载后只读）。打开后脚本在 qca 的 insmod 上加 `passthru_band_capability=7`——前提是这个包的 qca 有这个参数（不加载，看 `.ko` 的 `.modinfo` 里有没有 `parmtype=passthru_band_capability:`（0011 里是 `:uint`），按文件哈希记在 `state/qca-band-param`；不看 insmod 的返回值，不认识的参数模块只记一行就忽略），旧模块绝不会收到不认识的参数。不含 5 GHz 位的位图驱动会忽略，7 含。日志一行 `BAND_CAPABILITY passed=7|none why=on|off|no-param`，加载后读回参数和驱动的 `OPAIRSHAREBAND: final band_capability=N (6 GHz on|off)`，写进驱动诊断（`DIAG_BAND`，后面跟着本次开机驱动自己的 `OPAIRSHAREBAND:` 几行，`DIAG_BAND_LOG`）和 `files/band-state`。选择在 App 的 `files/wifi-band-6ghz`（`on`/`off`）；脚本每次读到它就抄进自己的 state 和开机模块的 state，开机自动加载（首次解锁前读不到 App 的文件）用的是那一份，部署模块时也会带过去。改了要重新装驱动（功能页上卸载再安装那一套，同样的规矩）。2026-12-20 在 15T 上用测试版实测：美国国家码下列出 Band 4、58 个可用信道，系统以 MLO 5180 + 6455 连上原来的网络，AirDrop 在 5745 上照常收发——但这期间 6455 那条链路一直是停用的：AirDrop 的链路起着时驱动把 MLO 的另一条链路停用，AirDrop 睡下后目前也不重新启用。反过来，如果 AirDrop 醒来时 STA 的 5 GHz（非 149）和 6 GHz 两条链路都在用，驱动拒绝启动（`OPAIRSHAREINIT: start failed stage=concurrency rc=-1`，前面一行 `OPAIRSHARECOEXTOPO: refused freq=5745 reason=channels|personas conns=[ <mode>:<freq>:<mac> ...] ...`）。驱动这边的链路处理在 0012 里做；在那之前脚本把这种失败说成 `coex-refused: Wi-Fi multi-link (5 GHz + 6 GHz) conflicts with AirDrop's channel (reason=... conns=sta:5180,sta:6455)`（只有模式和频率，不带 MAC），App 不为它重启栈（重装驱动改变不了 STA 的链路），暂停报告的标题和功能页的 6 GHz 一行照样说出来，开关关着也说。国家码状态行多一个 `sta6=active|inactive|none`：一次 `iw dev wlan0 link`，6 GHz 链路的信号是 -128 dBm 或速率 unknown 就是「已连接但停用」，功能页会写「Wi-Fi 的 6 GHz 链路已连接，但隔空投送醒着时没有在用」；这是读状态那一刻的样子。设置的说明和第一次打开的确认里写明：隔空投送醒着时 Wi-Fi 可能退回一条链路，6 GHz 用不上。只有装着的驱动包的 qca 有这个选项（`band-state` 的 `option=yes`，每次加载都写，不管开没开）时功能页才出现这一项。功能页的状态分「开，N 个信道可用」「开，但驱动没有 6 GHz 频段（这个版本没有这个选项，或固件报告没有）」「开，频段在，但当前国家码下全被禁用（看国家码那一项）」和「关」；自动上报只带开关和信道数。
- **没有实测的**：6 GHz AP + AWDL 同时工作（5745 与 6 GHz 是否分到两个 MAC 取决于固件给的 `sbs_lower_band_end_freq`，分不开就是分时）；MLO 的 5 GHz（非 149）+ 6 GHz 链路时 AWDL 启动可能被拒（-EPERM）；连接状态下扫描被收窄到当前信道、5745 和 2.4 GHz；320 MHz STA 与 80 MHz AWDL 的分时；手机所在国家不允许 5745 时，驱动仍临时设请求的国家（是否改为拒绝，未定）。

### C 类：个人热点（SAP）并发 + AWDL

| 场景 ID | 场景描述 | 物理/固件并发模式 | 当前状态 | 目标共存方案 | 预期速率与体验 |
| --- | --- | --- | --- | --- | --- |
| **C1** | 蜂窝数据 + **2.4 GHz SAP** + AWDL | **真 DBS**（`mac0`=2.4G SAP，`mac1`=5G ch149 AWDL）+ 蜂窝 MWS Coex | ✅ 已实机验证（2.4G 热点不弹让位窗，可发现并传输） | **Phase 3 + Phase 1**：驱动放开 `1×SAP(2.4G) + 1×PASSTHRU(5745)` 的 DBS 并发，同步 `opairsharerx0` LMAC；叠加 Phase 1 蜂窝 MWS 抑制；应用层解除 2.4G 热点互斥 | **热点不关 + AWDL 满速共存** |
| **C2** | 蜂窝数据 + **5 GHz ch 149 SAP** + AWDL | **SCC 同频**（SAP 与 AWDL 共用 5745 MHz） | ✅ 已统一走双向系统级让位弹窗（防止 5G SAP/STA 切换与软AP冲突） | **Phase 3**：默认对所有 5 GHz / 6 GHz SAP 与 AWDL 走系统级居中毛玻璃弹窗双向让位（正向开启隔空投送 / 发送面板，反向重开 5G 热点） | 双向可控、零卡死 |
| **C3** | 蜂窝数据 + **5 GHz 非 149 SAP** + AWDL | 需 SBS（低 5G SAP + ch149）或 5G MCC（SAP 必须定时发 Beacon，MCC 抖动大） | ✅ 已实机验证（`CoexDialogHook` 双向系统级弹窗通过） | **Phase 3**：<br>1. 通过 `CoexArbiter` + `CoexDialogHook`（SystemUI `TYPE_SYSTEM_ERROR` iOS 风格实时高斯模糊弹窗）在磁贴、首页开关、发送面板与热点失败回调四处统一双向仲裁；<br>2. 用户确认后自动切换并拉起对应服务，点取消保持原状态不动 | 安全让位，体验顺滑 |
| **C4** | **Wi-Fi AP（STA）+ SAP（热点中继）** + AWDL | **3-port 并发**（STA + SAP + PASSTHRU） | ✅ 2.4G SAP + 5G STA 已验证共存；5G SAP 走系统弹窗让位 | **Phase 3**：按双 MAC 拓扑分流：<br>- **可 3-port 共存**：`2.4G SAP + 5G STA + 5745 AWDL` 实机满速共存；<br>- **5 GHz / 6 GHz SAP**：统一走系统级高斯模糊弹窗安全让位 | 合法拓扑三方共存；超限零崩溃让位 |

### D 类：ColorOS 系统网络加速特性 + AWDL

| 场景 ID | 场景描述 | 物理/固件与路由机制 | 当前状态 | 目标共存方案 | 预期速率与体验 |
| --- | --- | --- | --- | --- | --- |
| **D1** | **双通道网络加速（WLAN + 蜂窝数据并发）** + AWDL | 1. 无线层 = **B 类（WLAN 并发）+ A 类（5G 蜂窝活跃流量 MWS Coex）叠加**；<br>2. 路由层 = ColorOS `netd` 动态切换/叠加多路策略路由，极易冲刷 `awdltun0` 的 `pref 100 -> table 1087` IPv6 规则 | ✅ 已实机验证（接收正常） | **Phase 1 + Phase 2 + 路由加固**：<br>1. WLAN 侧遵循 B1–B7 并发策略；<br>2. 蜂窝侧在 AWDL 传输期同步启用 Phase 1 的 MWS Coex 抑制（防止双通道加速把 5G 基带保持在 RRC Connected 导致 5–6s 锯齿）；<br>3. `awdl-stack.sh` 保持 `pref 100 -> table 1087` 路由隔离 | 双通道加速不掉速、不触发 `ENETUNREACH` |
| **D2** | **双 WLAN 网络加速（Dual-STA：`wlan0` + `wlan1`）** + AWDL | ColorOS 双 WLAN 固定为 **5 GHz + 2.4 GHz** 两条 `PM_STA_MODE`（不会双 5G） | ✅ 已实机验证（接收正常） | **Phase 3**：<br>1. 休眠态（Phase 0）100% 放行双 WLAN；<br>2. 活跃态驱动放行 `1×5G STA + 1×2.4G STA + PASSTHRU(5745)` 并发，主/副 STA 均不断网 | 5G+2.4G 双 WLAN 完美并发 |

### E 类：AWDL 休眠 / 关闭态（绝对零干扰红线）

| 场景 ID | 场景描述 | 当前问题 | 目标标准 |
| --- | --- | --- | --- |
| **E1** | AWDL 休眠（息屏 / 关闭接收且未开发送页）或未开启 | ✅ 已修复并通过验证（`cmd_sleep()` 与内核 `opairshare_aux_flags_owned` / `opairsharerx0` 均已完整清理） | **Phase 0 红线**：休眠态 `pm_conc_connection_list` 中 `PM_PASSTHRU_MODE == 0` 且 `QDF_MONITOR_MODE == 0`、`opairshare_aux_flags_owned == false`、硬件模式完全交还原生 `policy_mgr`，**所有 Wi-Fi 6/7（含 160/320 MHz、DFS、MLO、SAP、双 WLAN）与原厂驱动 100% 一致**。 |

---

## 三、分阶段技术实施方案（Phase 0 → Phase 3）

### Phase 0：休眠态零干扰彻底修复（最高优先级，先止血）
**目标**：解决“AWDL 休眠后仍无法连接 5G ch 36 160 MHz Wi-Fi”的问题，建立所有后续共存改造的安全底线。

1. **彻底排查并清理 `cmd_sleep()` 残留接口与驱动状态**：
   - 检查 `tools/awdl-stack.sh` 的 `cmd_sleep()`：当前仅执行了 `ip link set opairsharerx0 down`，**没有删除 `opairsharerx0`**，也没有确认 `wondertap0` 是否已触发 `policy_mgr_decr_session_set_pcl(QDF_PASSTHRU_MODE)`。
   - 修改 `cmd_sleep()`：删除 `wonder0` 后，同步执行 `iw dev opairsharerx0 del`（或由 `wlan_hdd_wondertap.c` 在 `wondertap` stop 时自动 teardown 辅助 monitor 并复位 `opairshare_aux_flags_owned = false`、恢复原生 `regular_rx` flags）。
2. **验证休眠态硬件模式回归**：
   - 在 `wlan_hdd_wondertap.c` 停止 `wondertap` 后，确认 `policy_mgr_get_connection_count(psoc)` 不再包含任何 PASSTHRU/MONITOR 会话，触发一次 `policy_mgr_check_n_start_opportunistic_timer` / 原生 PCL 刷新，使 `wlan0` 可自由切回 **SMM 160 MHz / 320 MHz**。
3. **验收**：AWDL 休眠状态下，直接连接 **5G ch 36 160 MHz**、**5G DFS**、**Wi-Fi 7 MLO**、**双 WLAN**、**STA+SAP**，确认 100% 秒连无报错。

---

### Phase 1：5G / LTE 蜂窝 MWS Coex 驱动级治理（方案 2 核心）
**目标**：在**不断开移动数据、不影响通话短信**的前提下，消除关 Wi-Fi + 5G（自动 / NSA / SA / NSA+SA）及双通道加速下的 5–6 秒周期丢包锯齿，将接收速率从 6–18 MB/s 恢复至 **70–85 MB/s**。

1. **驱动侧新增运行时动态控制接口（`qca_cld3_peach_v2.ko`）**：
   - 新增可写模块参数 `/sys/module/qca_cld3_peach_v2/parameters/passthru_coex_modem_mode`（`0` = 原生行为；`1` = 传输期抑制 WCI-2；`2`（现役默认）= 抑制 WCI-2 + 限 5G NR 功率 + 修复 `WMI_PDEV_PARAM_MWSCOEX_4G_ALLOW_QUICK_FTDM` 极性并在活跃期置 `0` 禁 4G Quick FTDM，实现纯驱动层蜂窝共存，无需应用层断移动数据即可满速接收）。
   - 核心调用路径（均基于 `qcacld-3.0` 现有 WMI 封装，无需逆向私有结构）：
     - **控制 1（WCI-2 开关）**：调用 `wma_unified_modem_power_state(wma->wmi_handle, WMI_MODEM_STATE_OFF)`（定义于 `qcacld-3.0/core/wma/src/wma_power.c:65`）指示 WCN7851 FW 在 AWDL 高速传输期间临时关闭 WCI-2 UART 协商，停止 FW 侧主动插入 DPWB SINR 测量与 TDM 空白期；传输结束或空闲 3 秒后立即发送 `WMI_MODEM_STATE_ON` 恢复原厂共存。
     - **控制 2（4G/5G 参数微调）**：通过 `wmi_unified_pdev_set_param` 下发：
       - `WMI_PDEV_PARAM_MWSCOEX_4G_ALLOW_QUICK_FTDM` (`0xA4`) = `0`（禁止 4G 快速 FTDM 抢占）
       - `WMI_PDEV_PARAM_MWSCOEX_SET_5GNR_PWR_LIMIT` (`0xA5`)（按需在 3–21 dBm 间微调，测试对 5G n78 邻频阻塞的缓解效果，传输结束写 `0` 恢复默认）。
   - **安全护栏**：
     - 仅在 `awdld` 检测到高速批量数据流（与 `awdld` 内置 RateController 切 80 MHz 同一触发点，原 `ratewatch`）时开启，**绝不在空闲/常驻期关闭 WCI-2**；
     - 在 `opairshare_pas_mgmt_abandon()` / `wondertap` 退出 / 驱动卸载路径强制恢复 `WMI_MODEM_STATE_ON`，防止异常退出后遗留状态。
2. **A/B 实测验证矩阵**：
   - 在 **5G 自动、5G NSA、5G SA、4G LTE** 四种模式下分别对比 `passthru_coex_modem_mode=0` vs `1` vs `2` 的 15 秒 `awdltun0` 吞吐、`TCPOFOQueue` 增量、5G 驻网/VoNR 通话状态。
   - **若实测发现部分频段存在纯物理天线硬切（WCI-2 关闭无法阻挡 Modem 侧硬切）**：在应用层补充“传输期暂停后台移动数据（仅当检测到关 Wi-Fi 且高 `OFO` 抖动时自动提示或由用户开关启用）”作为无缝兜底。

---

### Phase 2：单 STA 全频段 + 160 MHz + 6 GHz + Wi-Fi 7 MLO 并发升级
**目标**：打破现役 `opairshare_sta_coexist.h` 仅支持“单非 MLO STA + 2.4G / 非 DFS 5G”的局限。

1. **重构并发策略核心（`wlan_policy_mgr_opairshare_sta_coexist.h`）**：
   - 新增精细化共存等级 `passthru_sta_coexist=5`（全频段智能模式，向后兼容旧 `0..4`）：
     - **6 GHz 全面放开**：允许 `WLAN_REG_IS_6GHZ_CHAN_FREQ(freq)`（`5935–7115 MHz`）进入 PCL 白名单与 `wlan_hdd_scan.c` 扫描白名单；
     - **5G 160 MHz（如 ch 36–48）与 DFS 分类处理**：
       - 在 `policy_mgr_is_concurrency_allowed()` 中识别 `PM_PASSTHRU_MODE` 共存场景：当 STA 主信道在 UNII-1（ch 36–48）但请求 160 MHz（跨 UNII-2A DFS）时，不再直接返回 `false` 导致连接彻底失败，而是优先检查 **SBS 能力**（低 5G vs 高 5G ch149 分落双 MAC）；若固件不支持 `PASSTHRU` 的 SBS，则允许 STA **自动降宽至 80 MHz（UNII-1 非 DFS）** 建立连接，确保不断网。
       - 纯 DFS 信道（ch 52–144）：扫描阶段放行；连接阶段优先 SBS，无法 SBS 时通过应用层按需让位/传输期独占策略协同。
2. **解锁 SBS 硬件模式切换（`wlan_policy_mgr_action.c` & `wlan_hdd_wondertap.c`）**：
   - 在 `wlan_policy_mgr_action.c:1140` 除现有的 `PM_PASSTHRU_5 + 2.4G -> PM_DBS` 外，新增对 `PM_PASSTHRU_5(5745) + 低5G(5180–5320)` 和 `PM_PASSTHRU_5(5745) + 6G(5935–7115)` 的 `policy_mgr_are_sbs_chan(psoc, sta_freq, 5745)` 判定，主动请求 `PM_SBS` / `PM_DBS`，并用实机 `OPAIRSHARECOEXHW` 日志验证固件是否将 `sta_mac` 与 `pas_mac` 分落至不同 MAC。
3. **Wi-Fi 7 MLO（Multi-Link Operation）原生适配**：
   - 在 `opairshare_sta_counterpart()` 中遍历 `pm_conc_connection_list` 时，通过 `wlan_vdev_mlme_is_mlo_vdev(vdev)` / `wlan_vdev_mlme_is_mlo_link_vdev(vdev)` 将同一 MLO STA 的两条链路归并计为“1 个逻辑 STA”，不再因 `own > 1` 误拒。
   - **链路调度策略**：
     - 发现期：若 MLO 为 `2.4G + 5G ch149` 或 `2.4G + 6G`，双链路直接满血共存；
     - 传输期：若 MLO 含一条 5G 非 149 / DFS 冲突链路且另一条为无冲突链路（2.4G / 6G / ch149），利用 `policy_mgr_mlo_sta_set_link()` 临时将冲突链路置为 inactive（**Wi-Fi 不断连、业务无缝走另一条链路**），AWDL 传输结束后调用 `policy_mgr_clear_ml_links_settings_in_fw()` 秒级恢复 MLO 双链路！

---

### Phase 3：SAP 热点 + 双 WLAN 加速 + 双通道加速全并发
**目标**：从“一刀切互斥”进化为“拓扑感知并发 + 超限安全让位”。

1. **驱动层通用多接口并发判定（升级 `opairshare_sta_counterpart` 为 `opairshare_conc_topology_check`）**：
   - 统计当前活跃连接（STA / MLO-STA / SAP / PASSTHRU）实际占用的**独立频段与独立信道数**，依据 WCN7851 双 MAC 硬件拓扑裁决：
     - **Rule 1（2-port 蜂窝 + SAP + AWDL）**：
       - 2.4G SAP + 5745 AWDL → 走 **DBS**（放行，更新 `opairshare_coexist_sync_lmac`）；
       - 5G ch149 SAP + 5745 AWDL → 走 **SCC**（放行）；
       - 5G 非 149 SAP + 5745 AWDL → 优先通过 PCL 引导 SAP 选 2.4G 或 ch149；若已固定非 149 且无 SBS，则拒绝并发并通知应用层让位。
     - **Rule 2（3-port：STA + SAP + AWDL / 双 WLAN + AWDL）**：
       - 计算所有活跃接口所需的 **唯一信道集合大小 `unique_chans`** 及 **同 MAC 信道冲突**：
       - 若 `unique_chans <= 2` 且满足双 MAC 分配（例如：`2.4G STA + 2.4G SAP + 5745 AWDL`、`2.4G STA + 5745 SAP + 5745 AWDL`、`2.4G 主STA + 5745 副STA + 5745 AWDL`）→ **允许 3-port 共存**！
       - 若 `unique_chans >= 3`（超过双 MAC 物理并发极限，强行 MCC 会引发严重丢包甚至 FW SSR）→ **安全拒绝或触发降级**（休眠 AWDL，优先保障用户 Wi-Fi 与热点稳定）。
2. **应用层 `HotspotState.java` 频段感知 + 系统级冲突仲裁弹窗（LSPosed Hook）**：
   - 不再只要检测到 `WIFI_AP_STATE_ENABLED` 就无条件隐藏隔空投送；改为读取 SAP 工作频段/信道与当前 Wi-Fi 拓扑（或内核导出的并发能力状态）：
     - 热点在 **2.4 GHz** 或 **5 GHz ch 149** 且满足双 MAC 拓扑时，允许隔空投送正常运行并显示当前并发模式；
     - **硬冲突场景（需要“让位”的所有场景）统一走系统级居中弹窗仲裁**：
       - **触发场景**：用户处于硬冲突拓扑（例如 `5G 非149 Wi-Fi + SAP`、`双 WLAN 加速`、`纯 DFS 5G 且无 SBS`、`6G/5G 三信道超限`）并主动触发隔空投送（点击快捷磁贴、打开隔空投送主界面、或系统分享面板点击隔空投送发送）时，不再仅仅在应用内静默隐藏。
       - **系统级居中弹窗实现（LSPosed Hook `com.android.systemui`）**：复用已有 `FluidModule`（作用域已包含 `com.android.systemui` 和 `system`），在 SystemUI 进程内注册受控的本地广播/IPC 仲裁入口，以 **`TYPE_APPLICATION_OVERLAY` / 系统对话框主题（居中圆角模态 `AlertDialog`，屏幕正中弹出、不依赖应用自身 Activity 窗口）** 展示冲突原因与一键决策：
         - 例如：`个人热点（5 GHz）与隔空投送存在射频信道冲突，是否关闭个人热点以开启隔空投送？`
         - 按钮：`[取消]` / `[关闭个人热点并开启]`（点击后直接通过特权接口关闭冲突功能并拉起隔空投送；针对双 WLAN 加速则提示关闭副 WLAN；针对 5G 非 149/DFS 冲突则提示临时切换/休眠冲突链路）。
       - **安全降级**：若设备未启用 LSPosed 或 SystemUI 作用域未勾选，自动回退到应用内居中 Dialog / 提示条，绝不崩溃或阻塞。
3. **双通道加速（WLAN + 蜂窝）路由与并发联动**：
   - `awdl-stack.sh` 保持 `table 1087` IPv6 策略路由防冲刷，同时驱动侧在 `awdld` 传输活跃时无论 `wifi_on` 为 0 还是 1，只要检测到 5G/LTE `rmnet_data*` 存在并发流量，均可按 Phase 1 策略启用 MWS Coex 保护。

---

## 四、实施顺序与验证验收计划

| 阶段 | 核心交付物 | 关键真机测试用例 | 验收硬指标 |
| --- | --- | --- | --- |
| **Phase 0** | `awdl-stack.sh` `cmd_sleep` 清理 + `wlan_hdd_wondertap.c` 休眠状态完全释放 | AWDL 休眠后连接 **5G ch 36 160 MHz**、5G DFS、Wi-Fi 7 MLO、双 WLAN、STA+SAP | 100% 原生秒连，无驱动拒绝日志，无 SSR |
| **Phase 1** | 驱动 `passthru_coex_modem_mode=2`（`WMI_MODEM_POWER_STATE_CMDID` + MWS 5G NR 限功 + 修复 4G Quick FTDM 极性）+ `awdld` RateController 联动 | 移动数据开启 + **5G / 4G** 双向传输 2.35 GB（50 视频） | 实测达标：接收稳态 L3 **97.2–100.5 MB/s**（端到端 **91.4 MB/s**），发送稳态 L3 **86.0–91.8 MB/s**（端到端 **79.5 MB/s**），`txerr=0 / drop=0 / rxerr=0`，移动数据与通话不断 |
| **Phase 2** | `wlan_policy_mgr_opairshare_sta_coexist.h` / `pcl.c` / `action.c` / `scan.c` 全频段与 MLO 升级 | **5G ch 36 160 MHz**、**5G ch 44 80 MHz**、**6 GHz Wi-Fi 6E/7**、**Wi-Fi 7 MLO** 在 AWDL 活跃期连接与收发 | 不断网、可建链；6G/低5G 验证 SBS 实际分 MAC 情况；MLO 传输期无缝单链保活、传完恢复双链 |
| **Phase 3** | 驱动 2-port/3-port 拓扑裁决 + `HotspotState.java` 频段感知 + 双通道/双 WLAN 联调 | **蜂窝+2.4G SAP**、**蜂窝+5G SAP**、**STA+SAP**、**双 WLAN 加速**、**双通道加速** | 合法双 MAC 拓扑全部共存；超 3 信道拓扑零崩溃安全让位 |

---

## 五、安全红线（不可违背）
1. **绝不引发 FW Crash / 内核 Panic**：任何新放开的并发组合必须先通过 `OPAIRSHARECOEXHW` / `dmesg` 确认 `mac_id` 与 `vdev` 生命周期干净释放（已修复 SSR peer 泄漏 panic 作为基线）。
2. **休眠态零侵入**：AWDL 未工作时必须 100% 归还射频与 `policy_mgr` 控制权，不得影响用户日常 Wi-Fi 7 160/320 MHz、热点或双 WLAN 体验。
3. **WCI-2 抑制严格绑定传输生命周期**：`WMI_MODEM_STATE_OFF` 仅在高速传输期间短时生效，空闲超时、链路退出、SSR 或卸载必须无条件恢复 `WMI_MODEM_STATE_ON`。
4. **所有新特性默认提供模块参数运行时开关**：保留 `0=legacy` 回退路径，出现异常无需重刷驱动即可热切换排查。
