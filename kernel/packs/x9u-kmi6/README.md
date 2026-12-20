# 驱动包 `x9u-*`：OPPO Find X9 Ultra（PMA110 / PMA120 / CPH2841，SM8850）与 ColorOS 17 上的一加 15T

驱动包的整体设计见 [`docs/DRIVER-PACKS.md`](../../../docs/DRIVER-PACKS.md)。15T 第 5 代内核的包是 [`canoe`](../canoe/README.md)，一加 15 的包是 [`op15-*`](../op15-kmi6/README.md)。

> **没有实机验证。** 这两个包都是按 OPPO 公开的源码编的，维护者手上没有 Find X9 Ultra，也没有跑 ColorOS 17 的 15T。安装前，App 会把驱动要用的每个接口和手机上已加载的原厂模块逐个比对（`awdld modcheck`），对不上就在动 Wi-Fi 之前停下，所以装不上不会断网。能装上之后的收发表现，要等用户反馈。

## 目标设备

| 包 | 机型 | 系统 | 内核 |
| --- | --- | --- | --- |
| `x9u-kmi6` | Find X9 Ultra `PMA110` / `PMA120` / `CPH2841`；一加 15T `PLZ110`；OPPO Pad 5 Pro `OPD2511` / `OPD2512`、一加 Pad 3 Pro `OPD2513`、一加 Pad 4 `OPD2514` | 第 6 代内核、与 OPPO 公开源码同代的系统（公开快照为 16.0.6.103，`6.12.58-android16-6`） | `6.12.*-android16-6*` |
| `x9u-kmi6a17` | 已知的全部 SM8850 机型，见它的 [README](../x9u-kmi6a17/README.md) | ColorOS / OxygenOS 17（Android 17），例如 `6.12.69-android16-6` | `6.12.*-android16-6*` |

**为什么平板也在这里。** 平板的内核源码树与 Find X9 Ultra 相同，存档的平板 16.x 固件原厂驱动是 144V（平板公开源码里的 wlan 却是 140W，那是 [`pad-kmi6`](../pad-kmi6/README.md)）。写上平板机型，144V 的平板就先用本包，只有 140W 的平板系统才轮到 `pad-kmi6`。

SoC `SM8850` / `canoe`，Wi-Fi 为 WCN7851（`17cb:110e`），原厂驱动 `qca_cld3_peach_v2.ko`（qcacld `5.2.1.144V`，与 15T 同一版本线）。

**为什么 15T 也在这里。** 15T 升到 ColorOS 17 后内核换成 `6.12.69-android16-6`（用户反馈），`canoe` 只匹配第 5 代内核，`op15-*` 是 137C 且只给一加 15 的机型。Find X9 Ultra 与 15T 用的是同一版 144V qcacld，见下面"源码"一节。

`x9u-kmi6` 与 `x9u-kmi6a17` 的机型和内核代数都一样，App 两个都解到手机上，脚本预检时用 `awdld modcheck` 挑和本机原厂模块对得上的那个（`select_pack_by_abi`，按 id 顺序先试 `x9u-kmi6`）。

## 载荷

| 包 | 文件 | 原始字节 sha256（strip 后、gzip 前） | 说明 |
| --- | --- | --- | --- |
| `x9u-kmi6` | `qca_cld3_peach_v2.ko.gz` | `97cddcbc4ace012cc49c98f72a2546a60ec99dfa02815136e7ae0b75f1499bab` | qcacld `5.2.1.144V`（X9U）+ `source/0001` + `source/fixes-*` 的 qca 部分，`llvm-strip --strip-debug` |
| `x9u-kmi6` | `wonder.ko.gz` | `13eafd5fd015597433d67b5f03ca9dcd6079588f7f00d559a14071e31ca0397b` | 原厂 Google Wonder + `source/0002` + `fixes-0006`、`fixes-0009` |
| `x9u-kmi6a17` | `qca_cld3_peach_v2.ko.gz` | `4a39d9afb9afb23e0d1ede20a865cb6f17ccd8da961b02ac99967005d2c40184` | 上一行的 qca 改一个导入 CRC，见下 |
| `x9u-kmi6a17` | `wonder.ko.gz` | `13eafd5fd015597433d67b5f03ca9dcd6079588f7f00d559a14071e31ca0397b` | 与 `x9u-kmi6` 相同 |

gz 字节已登记在 `kernel/PAYLOAD.sha256`。vermagic 为 `6.12.58-android16-6-o-g250ce37cf76c-4k SMP preempt mod_unload modversions aarch64`。

这两个包没有 provider，也没有 mac80211（`factory_wonder: replace`，与 `op15-kmi6` 相同）：X9U 源码里 cnss2 已经导出 `cnss_set_vendor_wonder_priv_data`，DT 里有 Wonder 节点，`vendor/oplus/kernel/wifi/wonder` 也在；15T 从 16.0.8.300 起同样如此。

## 源码

OPPO 的仓库在 `oppo-source`，分支 `oppo/sm8850_b_16.0_find_x9_ultra`，提交信息为 "CPH2841_16.0.6.103(EX01) PMA110_16.0.6.103(CN01) PMA120_16.0.6.103(CN01)"：

| 项目 | 路径 | commit |
| --- | --- | --- |
| `android_kernel_modules_and_devicetree_oppo_sm8850` | `./` | `db64638e91408deb09e9bd10d0341b5ebf7f064e` |
| `android_kernel_common_oppo_sm8850` | `kernel_platform/common` | `250ce37cf76c9e1739664548bd2b90b293d49ab0`（6.12.58，`KMI_GENERATION=6`） |
| `android_kernel_oppo_sm8850` | `kernel_platform/soc-repo` | `7f0bd69a5395b5015ce65e4b09be51508ccfef63` |

`vendor/qcom/opensource/wlan` 子树与 15T 16.0.8.300（`canoe` 的基线 `d447f713`）对比：

| 子树 | X9U | 15T 16.0.8.300 |
| --- | --- | --- |
| `qcacld-3.0` | `d6bdc82ca9` | `d00300cc4e` |
| `qca-wifi-host-cmn` | `89d7028ded` | `e61664ccee` |
| `fw-api` | `2a35c44f8b` | 相同 |
| `vendor/oplus/kernel/wifi/wonder` | `bd5f07cbf9` | 相同（一加 15 也相同） |

qcacld 与 cmn 只差三个文件，都不在补丁改动的范围内：

- `core/wma/src/wma_features.c`：OPPO 的每日唤醒统计；
- `umac/scan/core/src/wlan_scan_manager.c`：跳过 DFS 信道时多打一行日志；
- `configs/canoe_gki_peach-v2_defconfig`：去掉 `CONFIG_WLAN_SUPPORT_LAPB`。

## 补丁

- **`source/0001-opairdrop-passthru-sm8850.patch`**、**`source/0002-wonder-opairdrop-sm8850.patch`**：与 `canoe` 的同名补丁逐字节相同（git blob `e8bde6ea` / `e520717f`）。`0001` 改动的 53 个文件在 X9U 与 15T 16.0.8.300 两棵树里逐字节相同，所以补丁不需要合并：`patch -p1` 零偏移、零 fuzz，打完后的 `git diff` 与 `canoe` 的完全相同。没有冲突。
- `canoe` 的 `0003`（provider）这里不用，原因见上面"载荷"一节。
- **`source/fixes-0001` ～ `fixes-0010`**：所有包通用的修复，与 [`canoe`](../canoe/README.md#源码) 的同名文件逐字节相同，在 `0001`、`0002` 之后按编号打。在 `db64638e` 上按这个顺序零偏移、零 fuzz，改动的 60 个文件与构建用的树逐字节相同。`x9u-kmi6a17` 的 qca 用下面那条命令从本包的 qca 生成，结果与构建机上的候选逐字节相同。

### `x9u-kmi6a17` 改的那个 CRC

`x9u-kmi6a17` 是本包的 qca 改一个导入 CRC（`cfg80211_inform_bss_frame_data` `0xa8c56d7b` → `0xbc699095`）得到的 ColorOS 17 版本，原因、做法与风险见 [`x9u-kmi6a17/README.md`](../x9u-kmi6a17/README.md#改的那个-crc)。

## 构建

OPPO 没有自己的 manifest，树的其余部分与一加 `kernel_manifest` 的 `oneplus_15.xml` 相同（它的 rust 预编译同时有 X9U 要的 `1.82.0`），把三个一加仓库换成上表的 OPPO 快照即可：

```bash
repo init -u https://github.com/OnePlusOSS/kernel_manifest -b oneplus/sm8850 -m oneplus_15.xml --depth=1
# local manifest 去掉 kernel_platform/prebuilts/asuite 与 kernel_platform/tools/tradefederation/prebuilts（同 canoe）
repo sync -c --no-tags
O=https://github.com/oppo-source
git fetch --depth=1 $O/android_kernel_modules_and_devicetree_oppo_sm8850 db64638e91408deb09e9bd10d0341b5ebf7f064e && git checkout FETCH_HEAD
git -C kernel_platform/common fetch --depth=1 $O/android_kernel_common_oppo_sm8850 250ce37cf76c9e1739664548bd2b90b293d49ab0 && git -C kernel_platform/common checkout FETCH_HEAD
git -C kernel_platform/soc-repo fetch --depth=1 $O/android_kernel_oppo_sm8850 7f0bd69a5395b5015ce65e4b09be51508ccfef63 && git -C kernel_platform/soc-repo checkout FETCH_HEAD
ln -s ../soc-repo/kleaf-scripts/msm_kernel_extensions.bzl kernel_platform/build/msm_kernel_extensions.bzl
patch -p1 < <OPAirDrop>/kernel/packs/x9u-kmi6/source/0001-opairdrop-passthru-sm8850.patch
patch -p1 < <OPAirDrop>/kernel/packs/x9u-kmi6/source/0002-wonder-opairdrop-sm8850.patch
for p in <OPAirDrop>/kernel/packs/x9u-kmi6/source/fixes-*.patch; do patch -p1 < "$p"; done

cd kernel_platform
./tools/bazel --host_jvm_args=-Xmx6g run --jobs=12 --local_resources=memory=20000 --ignore_missing_projects \
    //vendor/qcom/opensource/wlan/qcacld-3.0:canoe_perf_peach-v2_modules_dist -- --dist_dir=OUT/wlan
# OPPO 公开的 kernel_platform/oplus/bazel/oplus_modules_dist.bzl 是空函数，没有 canoe_perf_oplus_wifi_dist，
# 直接编 wonder，产物在 bazel-bin/vendor/oplus/kernel/wifi/wonder/wonder.ko
./tools/bazel --host_jvm_args=-Xmx6g build --jobs=12 --local_resources=memory=20000 --ignore_missing_projects \
    //vendor/oplus/kernel/wifi:wonder
prebuilts/clang/host/linux-x86/clang-r547379/bin/llvm-strip --strip-debug <ko> -o <out>
gzip -9 -n -c <out> > kernel/packs/x9u-kmi6/<name>.ko.gz
# x9u-kmi6a17 由 x9u-kmi6 的 qca 生成，wonder 相同：
python3 tools/kernel/patch_crc.py qca.ko qca.a17.ko cfg80211_inform_bss_frame_data a8c56d7b bc699095
```

## ABI 核对

手上没有 Find X9 Ultra 的原厂模块，只能做这些对比：

| 对比 | 结果 |
| --- | --- |
| `x9u-kmi6` qca 与 `op15-kmi6` qca（同为 6.12.58 / KMI 6） | `x9u-kmi6` 的 613 个导入都在 `op15-kmi6` 里，CRC 全部一致；`op15-kmi6` 多 3 个，见下 |
| `x9u-kmi6a17` qca 与上游 6.12.69 模块（`origin/sm8850:kernel/qca_cld3_peach_v2.ko.gz`，原始字节 `1aa18d7f…`，PMA120 / Android 17 实测过） | 613 个导入都在上游模块里，名字与 CRC 全部一致；没有上游没有的导入，没有 CRC 不同的导入；上游多 3 个，见下 |
| `x9u-kmi6` qca 与 `canoe`（同为 144V，KMI 5） | 613 个共有导入里 337 个 CRC 不同：KMI 5 与 6 的二进制不能混用 |
| wonder 与 `op15-kmi6` wonder | 97 个导入名字与 CRC 全部一致 |
| wonder 与上游 6.12.69 wonder | 共有的 95 个 CRC 全部一致；多出的 `of_device_is_available`、`of_find_compatible_node` 来自 `0002` 的 DT 节点检测，与 `op15-kmi6` 相同，CRC 与 `common/gki/aarch64/abi.stg` 冻结的 KMI 一致 |

`op15-kmi6` 和上游模块多出的 3 个导入，X9U 的源码不会用到：

- `__hrtimer_get_remaining`（`wlan_dp_lapb_handle_frame`）、`ip_send_check`（`wlan_dp_lapb_handle_app_ind`）：都属于 LAPB，X9U 的 defconfig 关掉了 `CONFIG_WLAN_SUPPORT_LAPB`；
- `__put_task_struct`：137C 的 `qdf_thread_join`，144V 不用（`canoe` 也没有这个导入）。

导入只少不多，预检只会更容易通过。

**参数**：qca 的 131 个模块参数、wonder 的 4 个，与 `canoe` 逐个相同；`awdl-stack.sh` 用到的 57 个参数全部存在。

真正的判定在手机上：预检的 `awdld modcheck` 拿已加载的原厂模块做参照。上述核对通过，不能证明结构体布局、KCFI 和固件行为都没问题。
