# 驱动包 `n6-kmi5`：OPPO Find N6（PLP110 / PLP120 / CPH2765，SM8850）与老系统的一加 15T

驱动包的整体设计见 [`docs/DRIVER-PACKS.md`](../../../docs/DRIVER-PACKS.md)。15T 新系统的包是 [`canoe`](../canoe/README.md)。

> **没有实机验证。** 这个包是按 OPPO 公开的 Find N6 源码编的，维护者手上没有 Find N6，也没有跑老系统的 15T。安装前，App 会把驱动要用的每个接口和手机上已加载的原厂模块逐个比对（`awdld modcheck`），对不上就在动 Wi-Fi 之前停下，所以装不上不会断网。能装上之后的收发表现，要等用户反馈。和其他包不同，这个包里的 Google passthru 代码不是原厂自带的，是从 15T 16.0.8.300 搬过来的（见下），这一点在实机上更需要验证。

## 目标设备

| 项目 | 值 |
| --- | --- |
| 机型 | Find N6 `PLP110` / `PLP120` / `CPH2765`；一加 15T `PLZ110`（16.0.4.603 / 16.0.5.701 这类还没有 Google Wonder 的老系统） |
| 系统 | OPPO 公开源码 16.0.5.702 |
| 内核 | `6.12.38-android16-5`，glob `6.12.*-android16-5*` |
| Wi-Fi | WCN7851（`17cb:110e`），原厂 `qca_cld3_peach_v2.ko`（qcacld `5.2.1.144V`） |

**为什么 15T 也在这里。** Find N6 的 wlan 源码与 15T 的 16.0.4.603 快照相同（见下），内核源码树与 15T 16.0.8.300 的完全相同。15T 老系统上先试 `canoe`：候选包按 id 排序，`canoe` 排在 `n6-kmi5` 前面，`select_pack_by_abi` 取第一个对得上的，所以只有 `canoe` 对不上时才会用到这个包。

## 载荷

| 文件 | APK 内文件名 | 原始字节 sha256（strip 后、gzip 前） | 说明 |
| --- | --- | --- | --- |
| `qca_cld3_peach_v2.ko.gz` | `qca_cld3_peach_v2.n6-kmi5.ko` | `80f7e9c24e8738a232afa07df72965436e99cf5f731749e62175c44d8986eb18` | N6 的 qcacld + `source/0001`、`0002` + `source/fixes-*` 的 qca 部分 |
| `wonder.ko.gz` | `wonder.n6-kmi5.ko` | `eea628342ddb7703ccdf3887f0f6c4a4f01f9672439b0f094fc3c69d8b2fe779` | 15T 的 Google Wonder + `source/0005` + `fixes-0006`、`fixes-0009` |
| `opairshare_wonder_provider.ko.gz` | `opairshare_wonder_provider.n6-kmi5.ko` | `f6ea088ea91fe77ba50afa8b6a59fa4c27ea24f38c79d10e0b45850d1f91e796` | 与 `canoe` 的 provider 同一份源码 |

gz 字节已登记在 `kernel/PAYLOAD.sha256`。vermagic 为 `6.12.38-android16-5-o-g05a798f33a5a-4k SMP preempt mod_unload modversions aarch64`。

`factory_wonder: auto`，带 provider，与 `canoe`、`op15-kmi5` 相同。N6 的源码里：

- `vendor/oplus/kernel/wifi` 下没有 `wonder`；
- cnss2 不导出 `cnss_set_vendor_wonder_priv_data`，DT 里也没有 Wonder 节点。

所以按源码看，原厂没有 Wonder，cnss2 里也没有钩子：`/proc/kallsyms` 里查不到时脚本先加载 provider 补上；以后的系统若带了原厂 `wonder.ko`，`auto` 会照 `replace` 办。

## 源码

OPPO 的仓库在 `oppo-source`，分支 `oppo/sm8850_b_16.0_find_n6`，提交信息为 "CPH2765_16.0.5.702(EX01) PLP110_16.0.5.702(CN01) PLP120_16.0.5.702(CN01)"：

| 项目 | 路径 | commit |
| --- | --- | --- |
| `android_kernel_modules_and_devicetree_oppo_sm8850` | `./` | `fff955a73f905e7a1c916b7bdf85ea36cb3cce29` |
| `android_kernel_common_oppo_sm8850` | `kernel_platform/common` | `05a798f33a5a9e04d16b166afaee54cd788f6d31`（6.12.38，`KMI_GENERATION=5`；源码树与 15T 16.0.8.300 的 `150cab86` 相同） |
| `android_kernel_oppo_sm8850` | `kernel_platform/soc-repo` | `c3fadc6b12f855c5711bd5e122a0038f005e0cfc` |

`vendor/qcom/opensource/wlan`：qcacld `6d4ef17093`、cmn `a6cae82258`，与 15T 的 16.0.4.603 快照相同。

**这份 wlan 源码里没有原厂的 Google passthru**：

- 没有一处 `DRIVER_PASSTHRU_MODE`；
- 没有 `wlan_hdd_wondertap.c`；
- 没有 `QDF_PASSTHRU_MODE` 这个 opmode。

`canoe` 的 `0001` 是写在原厂 passthru 之上的（15T 16.0.8.300 有这些代码），所以这里不能只移植 `0001`，要先把原厂 passthru 搬过来。

## 补丁

六个补丁都在源码树根目录以 `patch -p1` 应用，按编号顺序。打完后的树与构建用的树逐字节相同（在干净的 `fff955a7` 上验证过）。

### `source/0001-vendor-passthru-from-16.0.8.300.patch`：原厂 Google passthru

来源是 15T 16.0.8.300（`d447f713`，qcacld `d00300cc4e` / cmn `e61664ccee`），与 N6 同为 144V。81 个文件，+7125 / −1168。这是原厂代码，不是 OPAirDrop 的改动，取法如下。

1. **按关键字取 hunk。** 对 qcacld 和 cmn 做 `git diff -U0 N6 16.0.8.300`。把 git 默认 3 行上下文会并成一块的 `-U0` hunk 当作一处改动；其中任何一行含 `passthru` / `passthrough` / `wonder` 的，整块按 N6 的行号原样拼进 N6 的文件。没有上下文匹配，也没有 fuzz。
2. **整文件带上 5 个只有 passthru 才用的新文件**：
   - `wlan_hdd_wondertap.c` / `.h`；
   - cmn 的 `qdf_wondertap.h`、`i_qdf_wondertap.h`、`wondertap.h`。
3. **补上不含关键字、但属于同一改动的 hunk。** 先检查"含 passthru 代码的函数里还剩哪些差异"，再用编译器查漏，逐个补上：
   - HTT 完成路径改调 `dp_tx_comp_process_tx_status_n_desc_wrapper()`。passthru 帧的 TX 完成要走 `_passthru` 处理，旧调用留着会让 passthru 帧走普通路径；
   - BE 的 `dp_rx_process_invalid_peer()` 把"only for data frames"检查移到 passthru 分支之后，否则 AWDL 的 action 帧进不了 passthru；
   - `sme_create/delete_mon_session` 改名为 `sme_create/delete_pe_session(..., op_mode)`，`sme_set_monitor_mode_cb` 改为 `sme_set_op_mode_cb(..., passthrough_cb)`，以及它们在 HDD 里的调用者；
   - `lim_mon_change_channel` 改名为 `lim_non_bss_change_channel`（monitor 与 passthru 共用）；
   - passthru 代码用到的 helper：`qdf_nbuf_{get,set}_mac_header`、`qdf_nbuf_get_radiotap_len`、`wlan_vdev_mgr_set_param_bssid`；
   - fw-api 的 `WMI_VDEV_TYPE_WIFI_PASSTHRU`；
   - bzl 里让 DDK 模块编入 `wlan_hdd_wondertap.c` 的那一行。
4. **同一块里混进的无关改动，按 N6 原样保留**：
   - defconfig 的 `CONFIG_WLAN_SUPPORT_BCAST_TWT`、`CONFIG_FEATURE_WLAN_SUPPORT_PCC`；
   - `struct dp_vdev` 的 `prev_delay_stats`：16.0.8.300 在加 `passthru_freq` 的同一个 hunk 里把它换成了 `ul_delay_stats[]`；
   - `hdd_stop_station_adapter()` 里新增的 `qdf_flush_work(ch_chng_info)`。
5. **含 passthru 代码的函数里仍与 16.0.8.300 不同的地方，逐个看过，都与 passthru 无关，保留 N6 的版本**：
   - UL 时延统计初始化；
   - SAP 强制 20 MHz 的新接口；
   - flow pool map 的条件（N6 用 roam auth 判断，16.0.8.300 改成排除 STA。两边对 passthru 会话都会 map）；
   - MLO link switch 判断；
   - LIM 的 `DEAUTH_ACK_TIMEOUT` 分发。

改写 N6 原有代码的 hunk 共 43 个，逐个看过，都是给 passthru 加分支或上面列出的改名。

### `source/0002-opairdrop-passthru.patch`：OPAirDrop 改动

即 `canoe` 的 `0001`，三方合并到 N6 + `0001` 上：

- base：15T 16.0.8.300；
- theirs：`canoe` 的移植结果；
- ours：N6 + `0001`。

除下面两个文件外全部自动合并，所有 `opairshare_*` 文件与 `canoe` 逐字节相同。冲突共 2 个文件、5 处：

| 文件 | 冲突 | 解决 |
| --- | --- | --- |
| `dp_rx.c` `dp_rx_sg_create()`（2 处） | N6 没有 `skip_tlvs` 参数，总是剥掉 TLV。这个参数是 16.0.8.300 为 REO OOR 分片修的，与 passthru 无关；`canoe` 在剥 TLV 时记下 L3 pad | 保留 N6 的无条件剥离，在它前面加上 `canoe` 的 `QDF_NBUF_CB_RX_PACKET_L3_HDR_PAD(parent) = l3_hdr_pad_offset` |
| `monitor/1.0/dp_rx_mon_dest_1.0.c`（3 处） | N6 的这个文件与一加 15 的 137C 逐字节相同，`dp_rx_mon_check_n_drop_mpdu()` 是没有 drop 上下文参数的旧写法 | 直接用 [`op15-kmi6`](../op15-kmi6/README.md) `0001` 对这个文件的改写（按原意重写，三个审计计数点照搬） |

### 其余补丁

- **`source/0003-build-only-cnss2-wonder-export.patch`**：**只为构建。** 在 N6 的 cnss2 里声明并导出一个 `cnss_set_vendor_wonder_priv_data` 空实现，原型与 16.0.8.300 相同，这样 modpost 才能给 qca 的这个导入记下 CRC。cnss2 不在包里，手机上用的是原厂 cnss2，钩子由 provider 提供。qca 导入的 CRC（`0x263061b2`）与 `canoe` 的、provider 导出的相同。
- **`source/0004-wonder-from-16.0.8.300.patch`**：加入 `vendor/oplus/kernel/wifi/wonder`，即 15T 16.0.8.300 的 Google Wonder（`bd5f07cb`，与 Find X9 Ultra、一加 15 相同），以及 OPPO 在 Find X9 Ultra 树里注册它的 bzl。
- **`source/0005-wonder-opairdrop-sm8850.patch`**：与 `canoe` 的 `0002` 逐字节相同。
- **`source/0006-opairshare-provider-ddk.patch`**：provider 的源码就是 `canoe` `0003` 里的 `provider.c`，注册写法照 `0003`，放进 OPPO 的 bzl。
- **`source/fixes-0001` ～ `fixes-0010`**：所有包通用的修复，与 [`canoe`](../canoe/README.md#源码) 的同名文件逐字节相同，在 `0001`～`0006` 之后按编号打。在打完六个补丁的树上零偏移、零 fuzz，改动的 10 个文件与构建用的树逐字节相同。provider 没有变。

## 构建

OPPO 没有自己的 manifest，树的其余部分与一加 `kernel_manifest` 的 `oneplus_15.xml` 相同，把三个一加仓库换成上表的 OPPO 快照：

```bash
repo init -u https://github.com/OnePlusOSS/kernel_manifest -b oneplus/sm8850 -m oneplus_15.xml --depth=1
# local manifest 去掉 kernel_platform/prebuilts/asuite 与 kernel_platform/tools/tradefederation/prebuilts（同 canoe）
repo sync -c --no-tags
O=https://github.com/oppo-source
git fetch --depth=1 $O/android_kernel_modules_and_devicetree_oppo_sm8850 fff955a73f905e7a1c916b7bdf85ea36cb3cce29 && git checkout FETCH_HEAD
git -C kernel_platform/common fetch --depth=1 $O/android_kernel_common_oppo_sm8850 05a798f33a5a9e04d16b166afaee54cd788f6d31 && git -C kernel_platform/common checkout FETCH_HEAD
git -C kernel_platform/soc-repo fetch --depth=1 $O/android_kernel_oppo_sm8850 c3fadc6b12f855c5711bd5e122a0038f005e0cfc && git -C kernel_platform/soc-repo checkout FETCH_HEAD
ln -s ../soc-repo/kleaf-scripts/msm_kernel_extensions.bzl kernel_platform/build/msm_kernel_extensions.bzl
for p in <OPAirDrop>/kernel/packs/n6-kmi5/source/000*.patch <OPAirDrop>/kernel/packs/n6-kmi5/source/fixes-*.patch; do patch -p1 < "$p"; done

cd kernel_platform
./tools/bazel --host_jvm_args=-Xmx6g run --jobs=12 --local_resources=memory=20000 --ignore_missing_projects \
    //vendor/qcom/opensource/wlan/qcacld-3.0:canoe_perf_peach-v2_modules_dist -- --dist_dir=OUT/wlan
# OPPO 公开的 oplus_modules_dist.bzl 是空函数，直接编两个 DDK 模块，产物在 bazel-bin/vendor/oplus/kernel/wifi/ 下
./tools/bazel --host_jvm_args=-Xmx6g build --jobs=12 --local_resources=memory=20000 --ignore_missing_projects \
    //vendor/oplus/kernel/wifi:wonder //vendor/oplus/kernel/wifi:opairshare_wonder_provider
prebuilts/clang/host/linux-x86/clang-r547379/bin/llvm-strip --strip-debug <ko> -o <out>
gzip -9 -n -c <out> > kernel/packs/n6-kmi5/<name>.ko.gz
```

## ABI 核对

手上没有 Find N6 的原厂模块。N6 的内核源码树与 15T 16.0.8.300 的完全相同，所以拿 `canoe` 对比最有说服力：

| 对比 | 结果 |
| --- | --- |
| qca 与 `canoe` | 615 个导入，名字与 CRC 全部相同，包括 `cnss_set_vendor_wonder_priv_data` `0x263061b2` |
| qca 定义的 passthru / OPAirDrop 相关函数（名字含 `opairshare`、`passthru`、`wondertap`、`wonder`、`awdl`、`pas_`）与 `canoe` | 193 个，完全相同 |
| qca 模块参数与 `canoe` | 131 个，完全相同；`awdl-stack.sh` 用到的 57 个都在 |
| wonder 与 `canoe` | 97 个导入，名字与 CRC 全部相同 |
| provider 与 `canoe` | 11 个导入，名字与 CRC 全部相同 |
| qca 与 `op15-kmi5`（137C，6.12.23） | 共有 613 个，612 个 CRC 相同；多 `cfg80211_links_removed`、`cfg80211_mlo_reconf_add_done`，少 `__put_task_struct`，都是 144V 与 137C 的差别（`canoe` 也一样） |

真正的判定在手机上：预检的 `awdld modcheck` 拿已加载的原厂模块做参照。上述核对通过，不能证明结构体布局、KCFI 和固件行为都没问题；搬过来的原厂 passthru 在 N6 的老代码和老固件上能否正常工作，只能实机验证。
