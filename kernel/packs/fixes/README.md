# 所有包通用的修复（与调优补丁分开）

> 从驱动仓库（`feat/sm8850-tuning` `6017cf8`）原样搬来，只加了这一段。补丁本身在用到它们的包里：`canoe`、`n6-kmi5`、`op15-kmi6`、`x9u-kmi6` 的 `source/fixes-00NN-*.patch` 是这里说的 `00NN-*.patch` 的逐字节副本；`pad-kmi6` 用 `n6-kmi5` 的，`op15-kmi5` 用 `op15-kmi6` 的，`x9u-kmi6a17` 的 qca 由 `x9u-kmi6` 的改一个 CRC 得到。各包按自己 `source/` 的补丁之后、按编号打这十个，结果与构建用的树逐字节相同（每棵树都核对过，零偏移、零 fuzz，见各包 README）。`test/` 是模型测试：`python3 test/<name>.py` 通过；加 `--old` 等参数是去掉对应修复的变体，应当失败。文中的 `/root/build/...` 是构建机上的路径。

`0001-wondertap-detach-aux-route-on-drain-timeout.patch`：桥接队列排空超时（`OPAIRSHAREBRIDGEDRAIN ... timeout; retain resources`）时，`__wlan_hdd_stop_wondertap_intf()` 原来直接返回，`opairshare_aux_stop()` 没有执行：辅助监听口 opairsharerx0 上的 ETH_P_ALL 收包钩子（`dev_add_pack`）和它对 wondertap0 的 `dev_hold()` 都留着。随后删除接口时，`netdev_run_todo` 里的 `BUG_ON(!list_empty(&dev->ptype_all))` 触发，内核崩溃（15T，2026-12-16 99406.808）。现在超时路径也先摘掉接收路由；固件还拿着的帧照旧保留资源，迟到的完成不会访问已释放的内存。

打在各包 `source/0001`（canoe、x9u、pad、n6 的 passthru 补丁）之上。canoe 基线、x9u、n6、pad 的源码树 `git apply --check` 都通过。op15（`op15-kmi6`，`op15-kmi5` 与它共用补丁）有自己的 `0001`（canoe 的 `0001` 移植到一加 15 的 137C），`source/` 里的 `fixes-0001`～`fixes-0010` 打在它之后，在两棵树上都零偏移、零 fuzz，见 [`op15-kmi6/README.md`](../op15-kmi6/README.md)。

仍然存在的风险：超时后，桥接的流控绑定还持有 wondertap0 的引用，删除接口可能在 `netdev_wait_allrefs` 里一直等到固件交回帧为止，期间持有 RTNL。建议 awdl-stack.sh 在 stop 失败后（dmesg 里出现 `OPAIRSHARETEARDOWN` 或 `WonderTap stop failed`）不要接着删除接口，而是隔几秒重试 stop，再失败就停下并报告。

## `0002-wondertap-retained-teardown.patch`

在 0001 之上，让「停不下来」变成可以重试的状态，而不是崩溃、释放后使用或 RTNL 卡死：

- 排空超时时，流控绑定（对 wondertap0 的 `dev_hold`）也在 `opairshare_bridge_lock` 下、accepting=false 时强制释放；迟到的完成看到 `opairshare_flow_dev` 为 NULL，跳过唤醒。vdev、目标对端、RX 过滤都保留（固件还活着）。
- 停止失败后状态为 RETAINED：nl80211 删除被保留的 wondertap 适配器和 opairsharerx0 时返回 -EBUSY，直到某次停止成功。SSR 的强制清理把状态复位。（这个检查放错了位置，删除前后调用链已关掉 netdev、删掉 vdev 并销毁 vdev sync，重试因此收不了尾；见 0004。）
- 只读参数 `opairshare_teardown_state`：`state=ok|retained failures=N last_rc=RC pending=P`。
- 只写参数 `opairshare_teardown_retry`：写 1 用上次失败时的参数再跑一次停止；成功返回 0，仍被保留返回 -EBUSY。
- 测试钩子 `opairshare_test_hold_pending` 只在定义 `OPAIRSHARE_TEST_HOOKS` 时编译，发布包里没有。

脚本可依赖的信号：
- `cat /sys/module/qca_cld3_peach_v2/parameters/opairshare_teardown_state` 的 `state=retained`；
- dmesg：`OPAIRSHARETEARDOWN: state=retained rc=<rc> pending=<n>`、`OPAIRSHARETEARDOWN: refusing to delete <ifname> while the teardown is retained`、恢复时 `OPAIRSHARETEARDOWN: state=ok after <n> failed stop(s)`；
- 被拒的删除：`iw dev <ifname> del` 失败，错误码 -EBUSY（-16）。

`test/teardown_order_test.py` 穷举「失败的停止、迟到的完成、删除 wondertap0/opairsharerx0/wonder0、重试、SSR」的所有顺序（40320 种）：没有 BUG、没有卡死、没有释放后使用，完成都到达且重试或 SSR 之后终态干净。用 `--old`（只有 0001）或 `--none` 跑会失败。

## `0003-wondertap-retained-init-refusal.patch`

- 停止在 `ip link set wonder0 down` 里执行（mac80211 → wonder 的 `.stop` → `wlan_hdd_wondertap_deinit` → 最多 3 s 排空）。崩溃时的顺序：`ip` 进程里 99406.636 排空超时，172 ms 后 `iw` 删除接口时 BUG。所以只要 wonder0 不在 up 状态下被删除，删除之前就已经知道停止成没成功。
- 停止失败后再 `down` 是空操作；`up` 会调用 init，而 init 原来不检查保留下来的 `g_wt_ctx`，直接分配一个新的盖上去（旧的上下文、适配器和帧都丢了）。现在保留期间 init 返回 -EBUSY。
- 收尾方式：选用只写参数 `opairshare_teardown_retry`（root 写 1），不选完成回调里自动触发的工作项。原因：自动工作项要拿 RTNL，模块卸载时又必须同步取消它，而卸载路径可能已经持有 RTNL，会互相等死；写参数在写入者自己的上下文里同步执行，成功返回 0、仍被保留返回 -EBUSY，脚本本来就有重试循环。
- 只读参数 `opairshare_wondertap_retained`：保留期间为失败的停止次数（非零），收尾后为 0。这是脚本读取的名字；`opairshare_teardown_state` 保留给人看。

`opairshare_bridge_pending` 在没有 awdld 时也可能短暂大于 0：驱动自己发出的 ADDBA 响应和尚未完成的帧，要等到固件的完成回来，传输中实测最长约 1.5 s；默认关闭的开关打开时，awdld 路径的事件最长 200 ms + 1500 ms 加上完成时间。建议脚本最多等 4 s（8 × 0.5 s）再拒绝停止；超过这个时间仍大于 0，说明有帧卡在固件里，正是应该拒绝的情况。

`test/teardown_order_test.py` 加入了「保留期间 up」：所有 362880 种顺序都没有 BUG、卡死、释放后使用或覆盖上下文；`--old`、`--none` 失败。不覆盖：固件的真实时序、跨 rmmod 的 wonder 模块状态、保留期间 rmmod qca_cld3（假定走 SSR 强制清理）、内核里的 RTNL 顺序，以及 nl80211 以外的删除途径（目前没发现）。

## `0004-wondertap-refuse-before-sync-keep-vdev.patch`

2026-12-17 实机（15T，测试钩子模块 `5322d74e`，见下）：保留一个计数后 `ip link set wonder0 down` 3.2 s 返回、状态 retained；`iw dev wondertap0 del` 与 `iw dev opairsharerx0 del` 都是 -16；`ip link set wonder0 up` 被拒；每一步之后 RTNL 都在 5 s 内应答、没有 WARNING/BUG。但释放计数后 `opairshare_teardown_retry` 返回 -EBUSY，内核只有一行 `retry state=retained pending=0`：这次停止再也收不了尾，只能重启（用户已重启，没有崩溃记录）。原因是 0002 的拒绝放在 `__wlan_hdd_del_virtual_intf()` 里，而调用链在它前后已经做了撤不回的事。

### nl80211 删除接口：从入口到我们的检查（6.12 cfg80211 + 本包 qcacld）

1. `nl80211_pre_doit`：持 RTNL 和 wiphy 锁，对目标 netdev `dev_hold`。
2. `nl80211_del_interface`：放开 wiphy 锁，**`dev_close(netdev)`**——在驱动有机会拒绝之前：
   - `NETDEV_GOING_DOWN`：`cfg80211_leave()`（STATION 断开连接，监听口无事）、`cfg80211_remove_links()`、取消 disconnect / pmsr 工作；
   - `ndo_stop` = `hdd_stop()`：`osif_vdev_sync_trans_start()` → `hdd_stop_no_trans()`：停全部队列；`hdd_stop_adapter()`——PASSTHRU 走 `hdd_stop_station_adapter()` → **`hdd_vdev_destroy()`**（固件删 vdev，它手上的帧随之冲掉），MONITOR 走 `hdd_stop_mon_adapter()` → 停止并删除监听 vdev；`hdd_deinit_adapter()`；清 `DEVICE_IFACE_OPENED`；若已没有打开的 hdd 接口，启动 psoc 空闲定时器（到时 `hdd_wlan_stop_modules()` 关固件）；
   - `NETDEV_DOWN`：接口计数、中止扫描、`opencount--`。
3. 重新拿 wiphy 锁，`cfg80211_remove_virtual_intf()` → `cfg80211_remove_links()`（只对 AP）→ `rdev_del_virtual_intf()` → `wlan_hdd_del_virtual_intf()`（包装函数）：
   1. **`adapter->delete_in_progress = true`**（之后没有任何地方清除）；
   2. `osif_vdev_sync_trans_start_wait()`；
   3. **`osif_vdev_sync_unregister()`**，`osif_vdev_sync_wait_for_ops()`；
   4. `adapter->is_virtual_iface = true`；
   5. `__wlan_hdd_del_virtual_intf()`——0002 的 -EBUSY 在这里；
   6. `osif_vdev_sync_trans_stop()`，**`osif_vdev_sync_destroy()`**——不管第 5 步返回什么。
4. `nl80211_post_doit`：`dev_put`，放锁。

所以 0002 的「拒绝」其实已经关掉 netdev 并删掉了保留中的 vdev（第 2 步），留下 `delete_in_progress`（3.1），并永久销毁了 vdev sync（3.3、3.6）。重试的 deinit 第一步 `osif_vdev_sync_trans_start_wait()` 查不到 sync（-EAGAIN），原来无声返回；再删也删不掉（包装函数在 3.2 就返回 -EAGAIN）。

### 改法

- 拒绝挪到 `wlan_hdd_del_virtual_intf()` 的第一句：在 `delete_in_progress` 和任何 sync 调用之前返回 -EBUSY；内层的检查删掉。
- 第 2 步的 `dev_close` 驱动挡不住，所以 `hdd_stop_no_trans()` 对保留中的适配器（wondertap 适配器和 opairsharerx0）只停队列、记一行 `OPAIRSHARETEARDOWN: <if> closed while the teardown is retained; vdev kept`，不删 vdev，也不清 `DEVICE_IFACE_OPENED`：等的帧还在固件里，空闲关机也就不会在它们底下关固件。`hdd_stop_adapter()` / `hdd_deinit_adapter()` 由重试成功的那次停止做（`__wlan_hdd_stop_wondertap_intf()` 本来就显式调用它们）。
- `hdd_open()` 对保留中的适配器返回 -EBUSY。
- deinit 的每个提前返回都打日志、记原因，重试按原因返回不同的错误码：`drain`（帧还没回来，-EBUSY）、`driver_not_ready`（-EAGAIN；原厂这条路会销毁 sync，保留状态下改为保留它，以后再试）、`vdev_sync_busy`（sync 在别的转换里，-EAGAIN）、`vdev_sync_gone`（查不到 sync：状态变为 `unrecoverable`，-ENOLINK）、`no_context`（-ENOENT）。
- `opairshare_teardown_state`：`state=ok|retained|unrecoverable reason=<原因|none> failures= last_rc= pending=`；`opairshare_wondertap_retained` 在 retained 和 unrecoverable 时都非零；init、删除、打开在这两种状态下都拒绝。
- **第一次停止就开始不了**也要保留。`osif_vdev_sync_trans_start_wait()` 在 psoc 转换（Wi-Fi 关/开、恢复）期间可能返回 -EBUSY / -EINVAL，`wlan_hdd_validate_context()` 在驱动没就绪时失败。原来这两种情况下 deinit 打一行就返回：`g_wt_ctx`、两个适配器、辅助钩子、流控绑定都还在，状态仍是 ok；wonder 照样把自己标成 down，`opairshare_wondertap_retained` 读到 0，脚本当作停好了，接着删 opairsharerx0（又是 22:42 的 BUG），或者之后的 init 在旧上下文上再分配一个。原厂的 driver_not_ready 路径还会销毁 sync、留下 `g_wt_ctx`，只有恰好随后发生的 SSR 或卸载（它们的强制清理）才会释放它；都没发生就一直留着。现在这两种第一次停止都按排空超时处理：保存参数、记原因（`vdev_sync_busy`、`vdev_sync_gone`、`driver_not_ready`）、状态 retained（sync 查不到时为 unrecoverable），并且像排空超时一样先摘掉辅助接收路由——它只涉及 netdev（`dev_remove_pack` 和它那份 `dev_hold` 的释放），在 RTNL 下做，不需要 vdev 转换。流控绑定留着：释放它要先暂停桥接，而暂停会把桥接工作线程排空到 WMI，那需要 vdev 转换的保护；删除既然都被拒绝，它的 `dev_hold` 只会遇到重试成功的那次正常停止或 SSR/卸载的强制清理，两者都在任何 `unregister_netdevice()` 之前释放它。driver_not_ready 之后谁来收尾：若是 SSR 或卸载正在进行，它们的强制清理（状态置 ok、释放一切）；否则驱动就绪后的一次重试；都没有时一直保持 retained——删除、打开、init 都被拒绝，脚本报 rc=26 并提示重启，不会 BUG、不会释放后使用。
- sync 丢了能不能重建：技术上可以新建一个（`osif_vdev_sync_create` + `register`，和新建接口时一样），但到那一步 vdev 已删、`delete_in_progress` 已置位，适配器本身已不完整，重建 sync 也收不了尾。0004 之后删除路径不再销毁 sync，所以不重建；遇到就报 `unrecoverable`，脚本不必再试，提示重启即可。

### 保留期间的其他入口（读源码）

- **rmmod wonder**：`wonder_master_unbind()` → `wondertap_unregister_ops()` 只清指针；`ieee80211_unregister_hw()` 只对 up 的接口调 `.stop`，保留时 wonder0 已经 down，进不到我们的代码。保留状态不变，无害。
- **rmmod qca_cld3**：`__hdd_soc_remove()` 第一步就是 `wlan_hdd_wondertap_unregister_ops(dev, true)`（强制清理）：摘辅助路由、`opairshare_pas_mgmt_abandon()`（放弃固件还拿着的帧）、状态置 ok、`dev_close`、删 PE 会话并等 vdev 事件（有超时）、`hdd_stop_adapter`、`hdd_deinit_adapter`、注销并销毁 sync（sync 为 NULL 时 `QDF_BUG` 在本构建里是空操作：`canoe_gki_peach-v2_defconfig` 没开 `CONFIG_PANIC_ON_BUG`）、`__wlan_hdd_destroy_wondertap_intf()` → `hdd_close_adapter()`；之后 hdd 关闭其余适配器（opairsharerx0 的 ETH_P_ALL 钩子已由 0001 摘掉）。脚本在停止失败之后不会卸载（rc=26）。
- **Wi-Fi 关 / HAL 重启**：wlan0 down 之后，`__hdd_psoc_idle_shutdown()` 只在没有任何 hdd 接口打开时调 `hdd_wlan_stop_modules()` 关固件。0004 之前，一次被拒的删除就把两个保留中的适配器关掉了，之后 Wi-Fi 一关，固件会在保留的帧底下断电（完成永远不来，只能重启）；0004 之后它们保持打开，空闲关机不会发生。HAL 若对这两个接口发 nl80211 删除，走上面被拒的路径（netdev 关掉，vdev 和 sync 保留，-EBUSY）。
- **SSR**：`hdd_wlan_shutdown()` 调同一个强制清理（固件没了，帧也就没了），状态置 ok，恢复后重新注册 Wonder 操作。

### 测试

`test/teardown_paths_test.py` 按上面的真实调用顺序建模：netdev 的 up/打开、vdev、vdev sync、`delete_in_progress`、上下文、流控绑定、辅助钩子、固件开关。从第一次停止出发（排空成功或超时、vdev 转换开始不了、驱动没就绪——即 Wi-Fi 关/开或恢复与它赛跑），穷举脚本的后续删除、删除 wondertap0 / opairsharerx0、`up`、迟到的完成、重试、SSR、rmmod wonder、Wi-Fi 关/开、rmmod qca 的所有顺序；在每个可达状态检查「完成都到之后重试一次」能否干净收尾（上下文释放、适配器删掉或可删），做不到时必须明确报 `unrecoverable`；另查 BUG、RTNL 卡死、释放后使用、保留中的 vdev 被删、重试无声失败。

| 运行 | 结果 |
| --- | --- |
| `--current`（0001–0003，实机加载的版本） | 失败：`down del_wt` 后保留中的 vdev 被删 |
| `--current --lenient`（不把上一条算失败） | 失败：恢复后 opairsharerx0 删不掉（sync 已没） |
| `--current --lenient --device`（实机顺序） | 重试「无声失败」，与实机一致 |
| `--c4`（0004 第一版：没有处理开始不了的第一次停止） | 失败：第一次停止开始不了之后什么都没拆、也没人知道（状态 ok）；`--first` 列出后果：脚本删 opairsharerx0 时带着辅助钩子（BUG_ON ptype_all），或者 `up` 在旧上下文上再分配一个 |
| 0004 | 6 种起点（排空成功/超时 × 开始不了/驱动没就绪）共 26912 个可达状态，全部能干净收尾，没有 unrecoverable；`--first`：保留，脚本不删，之后重试收尾 |
| 0004 去掉第一次停止的保留（`--no-f4`） | 失败，同 `--c4` |
| 0004 去掉包装函数里的拒绝（`--no-f1`） | 失败：恢复后 opairsharerx0 删不掉 |
| 0004 去掉关闭时保留 vdev（`--no-f2`） | 失败：保留中的 vdev 被删 |

旧的 `test/teardown_order_test.py` 没有建 vdev sync、包装函数和 nl80211 先做的关闭，所以没查出这个问题，以 `teardown_paths_test.py` 为准。deinit 报原因（`--no-f3` 仍通过）是兜底：前几项都在时到不了那些分支。不覆盖：固件的真实时序；HAL 是否真会删这两个接口；SSR 之后重新初始化的细节。

下一次实机按这个顺序：先做脚本实际会走的情形，不删除接口（hold、down、release、重试、全新启动）；然后另起一次干净的启动，再做被拒删除的情形。

## `0005-wondertap-rx-filter-retire-and-stale-aux.patch`

2026-12-20 GlitchTip 9288148（一加 15 `PLK110_17.0.2.301`，包 `op15-kmi6a17`，1.0.7.1，STA 为 MLO 2.4 GHz + 5 GHz ch44/160）：一次唤醒 `ip link set wonder0 up` 被拒（EBUSY），之后每次唤醒都是 `OPAIRSHARERXAUTO: start ... rc=-114 active=0 used=1`（EALREADY），只有重装驱动才好。

### 为什么永远好不了（读源码，1.0.7.1 与 fixes/0001-0004 相同）

- `wma_opairshare_awdl_rx_mac_filter.h` 的 `opairshare_rx_filter_used` 在每次 set 提交时置 1，只有 `opairshare_pas_rx_session_retire()` 清它。retire 只在**完整成功**的 `wlan_hdd_wondertap_deinit()` 末尾调用，且要 10 个条件全满足（会话期间没有任何 fault、`delete_ack`、桥接已排空……），否则置 `fault` 返回 -EIO，`used` 留着。
- init 失败的回退（`__wlan_hdd_start_wondertap_intf()` 的 `delete_pe_session` / `stop_adapter`，init 的 `start_wondertap_intf_failed`）从不调用 retire（注释原文 “never ... reset on init failure”）；`opairshare_pas_mgmt_abandon()`（SSR 强制清理和销毁适配器时都会调）只清 armed/active/pending，不清 `used`。
- 于是任何一次没有干净 retire 的会话（会话中被 poison：vdev 响应超时、重复/迟到的过滤回复；SSR；set 之后失败的 start）都把 `used` 永久留成 1：之后每次 start 在 `opairshare_rx_filter_set()` 第一个检查就返回 -EALREADY，start 失败就不会有 deinit，也就不会有 retire。`active=0` 是 clear/abandon/失败的 set 留下的。

### 第一次的 EBUSY 是谁

证据里没有那一次的 dmesg（只有之后几次的尾巴），所以**确定不了**。第二次尝试的日志说明那时桥接（`BRIDGESTART` 成功）和辅助监听（`COEXMON saved_flags=0`、`AUXREADY`）都是干净的，唯一残留是 `used`。能返回 EBUSY 的地方：`hdd_is_connection_in_progress()`（STA 正在连接/漫游/握手，MLO 换链路也算；init 最前面）、`opairshare_aux_start()` 里残留的 `opairshare_aux_adapter` 或残留的 `opairshare_aux_flags_owned`（SSR 强制清理只摘路由，监听 netdev 和监听标志都留着）、`opairshare_pas_mgmt_start()` 的上一个桥接没停完、wonder 的 `netdev_rx_handler_register()`。`test/rx_filter_session_test.py --old` 里有两条链与报告完全一致：「会话被 poison → 睡眠 → 一次瞬时 EBUSY → 之后都是 EALREADY」和「会话中 SSR（固件就地恢复）→ 唤醒在辅助监听处 EBUSY，回退把它清掉 → 之后都是 EALREADY」。第二条与会话期间的 `Network is down`、`RX_WATCHDOG resync=err`（转发已停，-ENODEV）、TX 错误增长和 267 ms 的睡眠都吻合，但证据里没有 SSR/recovery 的行，**未证实**。下一份报告请带上那段时间的完整 dmesg（找 `recovery`、`OPAIRSHAREABANDON`、`OPAIRSHAREINIT`）。

### 改法

- 记下固件真的删掉了持有过滤的 vdev（`opairshare_rx_filter_vdev_gone`，只由 WMI 删除响应置位，超时合成的删除不算）。过滤是 vdev 的属性：vdev 没了，固件就不再持有这个会话的任何东西，会话期间有没有 fault 都一样。retire 的条件改为：`used` 且 vdev 已删、没有未完成的 set/clear；`delete_ack` 仍记录会话是否干净，不再决定能否 retire。
- init 失败、适配器和 vdev 已销毁之后也调用 retire（vdev id 由 `wt_ctx->vdev_id` 提供，初始为无效值，不会误用 STA 的 vdev 0）。
- 下一次 set 时，如果残留的标记所属的 vdev 已删，就地 retire 后继续（与上一条互为兜底）；仍不确定（删除超时、固件可能还留着 vdev）就照旧拒绝（EALREADY）并打 `OPAIRSHARERXSESSION: start refused ... quarantined`。
- SSR 强制清理（以及卸载）调用新的 `opairshare_pas_rx_session_forget()`：固件没了，会话一并忘掉。
- vdev 已删后，同一个 vdev id 的过滤回复和 vdev 事件不再算我们的（id 可能已经给了别的 vdev，例如 P2P），不再 poison。
- 辅助监听：`hdd_close_adapter()` 对任何适配器先调 `opairshare_pas_aux_pre_stop()`（幂等），不管谁删掉 opairsharerx0（SSR 之后脚本自己删），都不会留下指向已释放适配器的 `opairshare_aux_adapter`；`opairshare_aux_start()` 遇到上一会话留下的监听口先按正常停止的方式停掉，遇到残留的监听标志先还原，再开始。保留状态（fixes/0002-0004）下仍拒绝。
- init/start 每个失败都打一行 `OPAIRSHAREINIT: (start )failed stage=<阶段> rc=<rc>`（`retained`、`vdev-sync`、`sta-connection-in-progress`、`idle-restart`、`country`、`create-adapter`、`concurrency`、`channel`、`bridge`、`aux-monitor`、`rx-filter`……），以后的报告能直接看出是哪个 EBUSY。
- `opairshare_awdl_rx_mac_filter` 的状态行末尾加 `vdev_gone=`（只追加，前面的字段不变）。

fixes/0001-0004 的规则不变：retire 只清软件标记，不释放、不删除任何东西；固件可能还持有的（删除超时）照旧隔离；保留中的停止照旧拒绝 init。

### 测试

`test/rx_filter_session_test.py`（0005 起，0008、0010 扩充）逐函数建模（set、回复、vdev 事件、clear、abandon、retire、forget、init 失败回退、deinit、SSR 强制清理、脚本删 opairsharerx0、辅助监听的 start/stop），固件按序回事件（假设：同一 vdev 的 set 回复先于删除响应，**未在芯片上验证**），穷举唤醒（成功、瞬时 EBUSY、set 迟到回复/永不回复/被拒/发送失败、qca 成功但 wonder 失败）× vdev 删除（真删/超时）、睡眠、会话中 poison、重复回复、SSR、迟到事件的所有顺序（深度 7）。检查：set 提交时固件不会还持有我们的过滤或欠一个旧回复（S1）；旧回复不会被当成新 set 的回复（S2）；不会使用已释放的辅助适配器（U）；每个可达状态在事件送达、固件没有主机以为已删的 vdev 时，下一次唤醒必须成功（L）；删除超时（固件可能还留着）允许隔离，只计数。

| 运行 | 结果 |
| --- | --- |
| 默认（0005-0010） | 222 个状态（深度 7；深度 9 为 300），119 个隔离，全部通过（含 0010 的失败 start 清理与 0008 通知的 SSR 重放，见 0010 一节） |
| `--old`（1.0.7.1 / 0001-0004） | 失败：set 迟到回复的失败 start 之后，下一次唤醒 EALREADY（L）；三条报告链：poison 链和「SSR 不删监听口」链复现 EBUSY → EALREADY → EALREADY；「SSR 后脚本删 opairsharerx0」链在下一次唤醒的回退里使用已释放的适配器（U） |
| `--no-forget` | 失败：SSR 之后 EALREADY |
| `--no-aux` | 失败：SSR 之后辅助监听 EBUSY |
| `--no-gone-rule --no-start-retire` | 失败：faulted 会话的失败 start 之后 EALREADY |
| `--no-failure-retire --no-start-retire` | 失败：同上 |
| 只去掉其中一个（`--no-failure-retire`、`--no-start-retire`、`--no-gone-rule`） | 通过：失败路径的 retire 与 set 时的 retire 互为兜底，set 时的 retire 自带「vdev 已删」规则 |

## `0006-wonder-rate-control-fallback.patch`

2026-12-20 GlitchTip 9275269（一加 15T `PLZ110_16.0.5.701`，原厂驱动 140W）：`ieee80211 wonder: Failed to select rate control algorithm`，`ieee80211_register_hw()` 返回 -2，连续 6 次相同，3 GB 可用内存。

- 原因（读二进制）：这一版原厂 `mac80211.ko`（sha256 `62145b463866…`）**没有编进任何速率控制算法**：没有 `minstrel_ht` 的任何符号或字符串（`strings` 0 处），`ieee80211_default_rc_algo` 参数还在，但它的默认值不可能是 `minstrel_ht`（模块里没有这个字符串），内核里也没有别的算法；`16.0.10.500` 的（`8725dfc0fc65…`）有 `minstrel_ht`（44 处）。wonder 从不设 `HAS_RATE_CONTROL`、不指定算法，`ieee80211_register_hw()` → `ieee80211_init_rate_ctrl_alg()` → `rate_control_alloc(NULL)` 找不到默认算法 → -ENOENT（6.12 `net/mac80211/rate.c`）。与内存无关。
- 存档里受影响的原厂构建（`mac80211.ko` 没有 `minstrel_ht`，都没有原厂 wonder）：35 个，全是 `android16-5` 内核：CPH2745 16.0.1.303/305、16.0.2.401、16.0.3.501/503、16.0.5.700/702/703；CPH2747 16.0.1.303、16.0.2.401、16.0.3.501/503、16.0.5.700/703；CPH2749 16.0.3.503；PLK110 16.0.0.208/210/211、16.0.1.301、16.0.2.401/402、16.0.3.502/503、16.0.5.701/702；PLZ110 16.0.5.701/703；RMX5200 16.0.0.295/296、16.0.2.401、16.0.5.704；RMX5210 16.0.0.296/298、16.0.2.402、16.0.3.501。它们被选到 `op15-kmi5`（PLZ110 为 `n6-kmi5`/`canoe`），这些包都不带 mac80211，旧 wonder 在这些系统上都注册不了。
- 改法：`ieee80211_register_hw()` 返回 -ENOENT 时，释放这个 hw（失败发生在 `wiphy_register()` 之前，`fail_rate` 已回退干净），重新分配一个并设 `HAS_RATE_CONTROL` 再注册；加一个空的 `set_rts_threshold`（有 `HAS_RATE_CONTROL` 时 mac80211 要求它，否则 WARN + -EINVAL）。有 `minstrel_ht` 的系统第一次就成功，注册与原来完全相同（`set_rts_threshold` 在没有 `HAS_RATE_CONTROL` 时只是返回 0，`drv_set_rts_threshold` 原本也返回 0）。参数 `rate_control`（charp，加载后只读，不新增导入；比较不调库函数）：读出 `mac80211` 或 `driver`（用了 `HAS_RATE_CONTROL`）。加载时传 `rate_control=driver` 则直接用 `HAS_RATE_CONTROL` 注册，走与回退完全相同的代码——这样在有 `minstrel_ht` 的测试机上也能在发布前验证那 35 个原厂构建要走的路径；默认行为不变。
- 回退后的差别（读 6.12 源码，**未实机验证**）：发送路径跳过 `ieee80211_tx_h_rate_ctrl` 和 `_calculate_duration`（帧走 vendor 路径，速率由 qca 的固定/自动速率决定，radiotap 本来就不带速率）；假 TX 状态的速率索引为 0，`rate_control_tx_status()` 因没有算法直接返回；A-MSDU 上限固定在 `IEEE80211_MAX_MPDU_LEN_HT_BA`（4095，minstrel 在假 ACK 下对 VHT 对端会放开到不限）。帧头 duration 不再由 mac80211 填写，固件是否覆盖它**未验证**。
- `test/wonder_rc_fallback_test.py`：按 6.12 的 `ieee80211_init_rate_ctrl_alg()` 建模，两种原厂 mac80211 加 `rate_control=driver`；`--old` 在没有算法的系统上注册失败、`rate_control=driver` 也无效，0006 全部成功且有 minstrel 时默认注册不变。
- 实机测试（未做）：有 minstrel 的手机 `insmod wonder.ko ... rate_control=driver`，确认 `/sys/module/wonder/parameters/rate_control` 读出 `driver`、dmesg 有 `rate_control=driver: registering with HAS_RATE_CONTROL`，再做一次完整收发（吞吐、A-MSDU 大小、`iw dev wonder0 station dump`）和睡眠/唤醒。

脚本一侧（不在本补丁内，交给 app 仓库）：`wonder registered no wiphy (mem=... max_order=...)` 把这种情况说成内存问题。应在重试前读 dmesg：有 `Failed to select rate control algorithm` / `Failed to initialize rate control algorithm` 就是「原厂 mac80211 没有速率控制算法」，确定性的，不必重试、不必 defrag，直接报这个原因（新 wonder 自己会回退，旧 wonder 才会走到这里）；只有 `Ret: -12` 才是内存/HAL。preflight 也可读 `/sys/module/mac80211/parameters/ieee80211_default_rc_algo`（为空即没有默认算法）。`load_stack` 里「A pack without mac80211 (canoe) keeps the factory one: it already has minstrel_ht」这句对 16.0.5.70x 及更早的 kmi5 系统不成立。

## `0007-wondertap-keep-phone-country.patch`

打在 0005 之上（上下文依赖 0005 改过的 init）。

- 问题（读源码）：脚本 `wonder-ven <if> feed <freq> <bssid>` 不带国家码，`wonder-ven` 此时用内置的 `"CN"`（用法 `feed [freq] [bssid] [cc]`）；wonder.ko 把它缓存下来，init 和 deinit 都拿到同一个值（wonder `wondertap.c` 108、150 行）。`wlan_hdd_wondertap_init()` 无条件 `hdd_reg_set_country(CN)`，`wlan_hdd_wondertap_deinit()` 再设一次 CN，不还原；只有 init 自己的失败路径还原读到的国家。`hdd_reg_set_country()` 设的是用户国家（与 framework 同一来源，后写者赢），`hdd_country_change_update_sta()` 随后断开新国家禁用的信道上的 STA 链路（`wlan_hdd_regulatory.c` 1755-1761 判断、1796-1809 断开）。所以手机国家是 US 时，第一次 AWDL 启动就把国家改成 CN，6 GHz（固件 regdb 里 CN 没有 6 GHz；主机 regdb 编译时没带 6 GHz，`COMPILE_REGDB_6G` 未定义）上的 STA 被断开，AWDL 停了也回不去；framework 期间设的 US 也会在下一次唤醒或睡眠时被改回 CN。
- 改法：当前国家已经允许 AWDL 信道（`wlan_reg_get_channel_state_for_pwrmode()` 为 ENABLE，且 `wlan_reg_set_channel_params_for_pwrmode()` 不缩窄请求的带宽）就保留，不设请求的国家，打 `OPAIRSHARECOUNTRY: keep XX`；只有不允许时（例如 JP 没有 5745，或 world `00`）才设请求的国家，并在会话结束（deinit，或 init 自己失败）时还原原来的国家——除非期间国家已被别人改过（那就不动）。没有 deinit 就结束的会话（SSR 强制清理）留下的还原在下一次会话结束时完成；之后若被别人改过，就不再还原。CN 手机、请求 CN：不再调用 `hdd_reg_set_country()`（原来同国家同来源时它本来也是直接返回）。`ucfg_reg_is_user_country_set_allowed()` 为假（ini `gCountryCodePriority=0` 且 `g11dSupportEnabled=1`）的手机，以前 init 必然在 country 阶段失败，现在只要当前国家允许 5745 就不受影响。
- 手机没有自己的国家（world `00` 或空：Wi-Fi 从没开过、framework 没设过）时，设请求的国家且会话结束后**不还原**，与原来一样：否则每次睡眠/唤醒都要换两次国家，每次都是一次固件信道表更新，唤醒路径上要等它（见下）。
- 已知限制：会话期间 framework 恰好设成会话自己设的那个国家时，按值分不出来，结束时会还原成之前的国家（`test/country_session_test.py` 计数，不算失败）。
- 待定（未改）：当前国家不允许 AWDL 信道时（JP、部分 EU 没有 5745）仍按原来的做法临时设请求的国家（CN），等于在手机所在国家不允许的信道上发射；是否改为拒绝由 app 决定。
- 读源码：`hdd_reg_set_country()` 真正提交了更换时，在 `hdd_reg_wait_for_country_change()` 里等固件的信道表，最多 `CHANNEL_LIST_UPDATE_TIMEOUT` = 4500 ms（`wlan_hdd_regulatory.h:35`，`wlan_hdd_regulatory.c:839-858`），就在唤醒路径上；同国家同来源时直接返回、不等。模块加载后、framework 设国家之前的国家：qca 模块参数 `country_code`（`wlan_hdd_main.c:345`、`hdd_update_country_code()` 4700-4707；脚本不传）为空时，就是固件第一次信道表事件里的国家（regdb 卸载给固件，默认值来自板级数据/OTP）——取决于手机的文件，**未验证**。
- `wlan_policy_mgr_opairshare_sta_coexist.h`：`opairshare_freq_is_6g()` 原为 5955-7115，6 GHz 实际从 5935（2 号信道，只有 20 MHz）开始，5935 上的 STA 在 AWDL 旁边会被拒；改为 5935-7115。

脚本一侧（交给 app 仓库）：给 `wonder-ven feed` 传手机当前的国家（第 4 个参数），旧驱动（1.0.7.1 及 candidates2）在 framework 设了 US 之后仍会在每次唤醒/睡眠时改回 CN；新驱动不传也保留当前国家。

### `test/country_session_test.py`

两种实现（`--old` / 0007），4 个起始国家（US、CN、JP、00），唤醒（成功/失败）、睡眠、SSR、framework 改国家的所有 5 步序列（131072 个）：会话只在允许 5745 的国家上运行（C1）；没有会话时国家是手机自己的（C2；`00` 时也可以是请求的国家）；已经允许 5745 的国家不会被会话改掉（C3，即 US 手机的 6 GHz STA 不会被断开）；`00` 手机 4 次睡眠/唤醒最多换 1 次国家（C4）。`--old` 第一步就失败（US → CN，6 GHz STA 被断开）；`--no-world-rule`（还原 `00`）在 C4 失败（8 次）；0007 全部通过（`00`：1 次）。

### 6 GHz（读源码的结论，均未实机验证）

- `passthru_sta_coexist=5` 的拓扑检查接受 5745 + 单链路 6 GHz STA（两个不同信道）；PCL 用 `PM_5G_24G`，含 6 GHz；未连接时扫描白名单保留全部 6 GHz。
- 5745 与 6 GHz 是否分到两个 MAC（SBS）取决于固件在 service-ready-ext2 里给的 `sbs_lower_band_end_freq`，代码里没有固定值：低于 5745 时两者在所有模式下同一个 MAC，即分时（MCC）。我们主动请求 SBS/DBS 的代码 `passthru_sta_force_dbs` 默认 0、脚本不设，等于不存在。
- 风险（未改）：连接状态下的扫描被收窄到 {当前信道, 5745, 2.4 GHz}（快照里算进了 STA 自己的信道）；已有 MLO 5 GHz（非 149）+ 6 GHz 时 AWDL 启动被拒（-EPERM），或 AWDL 在时伙伴链路被禁用；320 MHz STA 与 80 MHz 的 AWDL vdev 分时由固件决定。

## `0008-upstream-stop-hardening-and-sg-oor-peer.patch`

从上游（`cyan-lamp/OPAirDrop`）取来、在我们树里确实存在的问题；打在 0005-0007 之上。上游 sm8850 分支的 qca 改动多数只有二进制（11b5a19、44901a2），公开的 sm8850 源码比它的二进制旧（例如 `opairshare_pas_mgmt_abandon()` 里并没有它更新日志说的 `hrtimer_cancel`），所以按上游 main（SM8750）的源码和更新日志的描述，在我们的源码上重新实现。

- `opairshare_pas_mgmt_abandon()`（SSR / 卸载的强制清理）补 `hrtimer_cancel(&opairshare_collect_timer)`：正常停止在 `opairshare_bridge_pause_locked()` 里取消它，这条路径没有；固件崩溃前排上的定时器会留到下一次 `opairshare_pas_mgmt_start()`，而那里的 `hrtimer_init()` 会重新初始化一个还在队列里的定时器（或在卸载后触发）。只在第一次 `hrtimer_init()` 之后取消（之前定时器没有 base，`hrtimer_cancel()` 会解引用空指针——直接照搬上游的写法在没开过会话就 SSR 时会崩）。在桥接锁外调用（回调要拿这把锁）。
- `opairshare_pas_aux_pre_stop()` 摘掉路由后 `cancel_delayed_work_sync(&opairshare_aux_dbs_work)`；`opairshare_aux_stop()` 的每个提前返回都经过 `drain_dbs`（原来只有成功路径同步取消）。在 RTNL 下安全：这个工作只 `rtnl_trylock()`，拿不到就看路由已停而返回。
- 上游 v1.0.8 的 `NETDEV_UNREGISTER` 通知（`opairshare_aux_netdev_event`）：辅助监听口或它的目标无论被谁注销，ETH_P_ALL 收包钩子和对目标的 `dev_hold()` 都在 `netdev_run_todo()` 的 `BUG_ON(!list_empty(&dev->ptype_all))` 和等引用之前摘掉，同时清掉 `opairshare_aux_adapter`。0001-0004 覆盖了我们自己的停止路径，0005 覆盖了 `hdd_close_adapter()`；这个通知覆盖其余任何注销途径。在 `wlan_hdd_wondertap_register_ops()`（probe 和 SSR 重新初始化的末尾，不持 RTNL）注册，在 `wlan_hdd_wondertap_unregister_ops()` 放开 RTNL 之后注销。只处理真正的注销（`dev->reg_state == NETREG_UNREGISTERING`，`unregister_netdevice_many_notify()` 在发 `NETDEV_UNREGISTER` 之前设，6.12 `net/core/dev.c` 11468、11489）：`unregister_netdevice_notifier()` 会对仍然存在的每个 netdev 重放 `NETDEV_DOWN`/`NETDEV_UNREGISTER`（`call_netdevice_unregister_notifiers()`，`dev.c` 1781-1790），那时 `reg_state` 仍是 `NETREG_REGISTERED`。注销通知时还在的我们的 netdev：SSR 路径（`hdd_wlan_shutdown()`）上，强制清理已经销毁了 wondertap0，opairsharerx0 还在（SSR 只 `hdd_reset_all_adapters()`，netdev 保留），wlan0/p2p0 等也在；卸载路径（`__hdd_soc_remove()` 第一步）上同样只剩 opairsharerx0 和原生接口，它们随后由 `hdd_close_all_adapters()` 注销（那时通知已注销，路由早已由强制清理摘掉）。如果对重放也动作，SSR 时会忘掉仍在注册的 opairsharerx0，下一次 start 不再处理它、而去建第二个监听口；`test/rx_filter_session_test.py --no-replay-check` 正是在这里失败。qca 原本就导入 `register_netdevice_notifier` / `unregister_netdevice_notifier` / `hrtimer_cancel` / `cancel_delayed_work_sync`，不新增导入。
- `dp_rx_err.c` `dp_rx_reo_err_entry_process()`（上游 main b3a34a8 的正确性部分）：scatter-gather MPDU（`head_nbuf != tail_nbuf`）在需要 PN 检查的 OOR / 2K-jump 路径上，`dp_rx_err_populate_mpdu_desc_info()` 读的是最后一个缓冲区，MPDU_START（含 `peer_meta_data`）在第一个缓冲区上，于是 `peer_id=0`，多缓冲区的 OOR 帧一律按「peer not found」丢掉。改为从 `head_nbuf` 读，TLV 里没有 peer 时保留环描述符给的 peer id。是否走到这条路径取决于 `pn_in_reo_dest`（`hal_reo_enable_pn_in_dest()`，BE 芯片），实机**未验证**。
- 没有取的（理由见报告）：上游的 PASSTHRU OOR/2K-jump RAW 投递（`opairshare_pas_deliver_rx_err_frame`，上游默认开，改变收包行为，留给实测；只修 peer id 时这些帧在 PASSTHRU 上仍被 `dp_rx_deliver_oor_frame()` 丢掉，只是算进 `oor_drop` 而不是 peer not found），传输期扫描 `-EBUSY`、`passthru_hot_suspend`、持久 MAC、`passthru_aux_dbs_defer_ms`、参数改可写、ch44。

## `0009-wonder-pdev-down-null-vdev.patch`

上游 beta17（main 899426a 有源码，`mac80211.c` 的基础版本与我们的完全相同）：`NETDEV_DOWN` 通知里 `netif_stop_queue(wonder->vdev)` 在 `wonder_rx_setup()` 失败与随后的 pdev put 之间 `vdev` 为空，加判空；`wonder_tx()` 用 `READ_ONCE` 读 `pdev`/`vdev`，`wonder_pdev_put()`/`wonder_rx_reset()` 用 `WRITE_ONCE` 清。上游同时加的 `NETDEV_UNREGISTER` 同步解绑（`synchronize_net()` + `dev_put()`）**没有取**：它给 wonder 增加一个导入（`synchronize_net`），而按 6.12 的源码读不出它说的 RTNL AB-BA 死锁——`netdev_run_todo()` 先 `__rtnl_unlock()` 再等引用，`pdev_down_work` 拿得到 RTNL，`ieee80211_unregister_hw()` → `wonder_stop()` 先 `wonder_pdev_put()` 再进 qca 的 deinit。

## `0010-wondertap-retain-failed-start-cleanup.patch`

打在 0005-0009 之上。`wlan_hdd_wondertap_init()` 失败、它自己的清理也失败（`opairshare_pas_rx_setup_abort()` 或 `opairshare_aux_stop()` 返回负值，例如监听口的 vdev sync 忙、`hdd_stop_adapter()` 失败）时，原来只打一行「retain adapter/sync」就返回：`g_wt_ctx`、wondertap 适配器（它的 vdev 已被 start 自己的回退销毁）、辅助监听口和 vdev sync 都留着，状态却是 ok——下一次 init 不会被拒，在它们上面再分配一个上下文，旧的永远没人释放。

- 现在按失败的停止处理：状态 retained、原因 `init_cleanup`（`OPAIRSHARETEARDOWN: state=retained rc=<rc> ... (a failed start could not clean up)`），init、删除、打开都被拒（0002-0004 的同一套检查）。
- `opairshare_teardown_retry` 对这种保留跑 `opairshare_init_cleanup_finish()`，而不是停止：再做一次 setup_abort / aux_stop，成功则做完 init 失败回退剩下的部分（注销 sync、销毁适配器、retire、释放上下文、还原国家），状态回 ok（`... (the failed start is cleaned up)`）；仍失败则保持 retained 并返回 -EBUSY；sync 查不到为 unrecoverable（-ENOLINK），sync 忙或驱动没就绪为 -EAGAIN，与 0004 一样。
- SSR / 卸载的强制清理遇到这种保留时，跳过 PE 会话删除和策略计数（start 的回退已经做过，再做只会空等超时并重复递减），其余照旧。
- `test/rx_filter_session_test.py`：新增「失败的 start 清理也失败」事件和重试；`--no-0010` 失败（下一次 init 在留下的上下文上再分配）。

## 候选 `candidates3`（2026-12-20）

`/root/build/packs/stage/candidates3/`：七个发布包（以及 `op15-kmi6a17`、`pad-kmi6a17`）的 qca 和 wonder，各自从自己的源码树打 fixes/0001-0010 编出（canoe 从 fixes-only 提交 7386b96b 起）。canoe 和 x9u 的源码树里 wonder 是原厂版本，没有 `source/0002`；发布的 `wonder.ko` 是「原厂 Google Wonder + `source/0002`」（`kernel/packs/canoe/README.md`），所以这两棵树先打 `source/0002` 再打 0006/0009（只这样编出的 wonder 才与发布的导入一致）。哈希见 `CANDIDATES.sha256`。

| 检查 | 结果 |
| --- | --- |
| 编译 | 6 棵树 qca + wonder，0 警告（触及的文件），0 错误 |
| qca 导入（名字与 CRC）对发布的 | 7 个包全部相同（canoe/n6 615、op15-kmi5 614、op15-kmi6 616、pad/x9u 613），没有新增导入 |
| wonder 导入对发布的 | 7 个包全部 97/97 相同；新定义的符号只有 `rate_control` 参数、`wonder_mac80211_create`、`wonder_set_rts_threshold` |
| qca 参数 | 134 个（发布的 131 个；多出的 3 个是 0002-0004 的 `opairshare_teardown_state` / `_retry` / `opairshare_wondertap_retained`），脚本用到的都在；0005-0010 不新增 qca 参数 |
| 测试钩子 `opairshare_test_hold_pending` | 所有候选都没有 |
| `check-stock-builds.py`（130 个存档构建，含 `awdld modcheck`） | 0 flagged；选到的包与各候选的判定和 fix4 完全相同；35 个没有速率控制算法的构建选到的包 modcheck 都是 ok——这个检查只看导入，看不到运行时 `ieee80211_register_hw()` 的速率控制，回退只能实机验证（`rate_control=driver`） |
| 模型测试 | `rx_filter_session_test.py`、`country_session_test.py`、`wonder_rc_fallback_test.py` 通过，各自的 `--old` 和去掉部分的变体失败；`teardown_paths_test.py`（26912 状态）、`teardown_order_test.py`（362880 种顺序）通过 |
