# 驱动包 `pad-*`：OPPO Pad 5 Pro / 一加 Pad 3 Pro / 一加 Pad 4（OPD2511 / OPD2512 / OPD2513 / OPD2514，SM8850）

驱动包的整体设计见 [`docs/DRIVER-PACKS.md`](../../../docs/DRIVER-PACKS.md)。

> **没有实机验证。** 这个包是按 OPPO / 一加公开的平板源码编的，维护者手上没有这几台平板。安装前，App 会把驱动要用的每个接口和平板上已加载的原厂模块逐个比对（`awdld modcheck`），对不上就在动 Wi-Fi 之前停下，所以装不上不会断网。能装上之后的收发表现，要等用户反馈。和 [`n6-kmi5`](../n6-kmi5/README.md) 一样，这里的 Google passthru 代码不是原厂自带的，是从 15T 16.0.8.300 搬过来的，这一点在实机上更需要验证。

## 目标设备

| 包 | 机型 | 系统 | 内核 |
| --- | --- | --- | --- |
| `pad-kmi6` | OPPO Pad 5 Pro `OPD2511`（OPPO 规格页写 `OPD2512`，两个都写进了 `match.model`）、一加 Pad 3 Pro `OPD2513`、一加 Pad 4 `OPD2514` | 第 6 代内核、与公开源码同代的系统（公开快照为 16.0.6.103，`6.12.58-android16-6`） | `6.12.*-android16-6*` |

平板公开源码的 wlan 是 Find N6 的 `5.2.1.140W`，存档的平板 16.x 固件原厂驱动是 `5.2.1.144V`，17 也是 144V。所以平板的 144V 系统先用 Find X9 Ultra 的包：16.x 用 [`x9u-kmi6`](../x9u-kmi6/README.md)（平板的内核源码树与 Find X9 Ultra 相同，`match.model` 写了三款平板），17 用 [`x9u-kmi6a17`](../x9u-kmi6a17/README.md)；本包留给 140W 的平板系统。以前的 `pad-kmi6a17` 在离线核对里永远排在 `x9u-kmi6a17` 后面，已经删除。

### 这三台平板确实是 SM8850 + WCN7851（peach-v2，`17cb:110e`）

三份公开源码的 modules 树完全相同：

- OPPO `oppo-source` `oppo/sm8850_b_16.0_pad_5_pro` `9c00d760`，提交信息 "OPD2511_16.0.6.103(CN01)"；
- 一加 `OnePlusOSS` `oneplus/sm8850_b_16.0_pad_3_pro` `8be53e8b`（"OPD2513_16.0.6.103(CN01)"）与 `oneplus/sm8850_b_16.0_pad_4` `07ca84e6`（"OPD2514_16.0.6.103(EX01)"）。

树里有两种平板：

- `iceland`：canoe（SM8850），project-id 25926 / 25927 / 25978；
- `ivy`：alor，另一颗 SoC，project-id 25928 / 25929 / 25980。

依据：

- **机型对应。** `kernel_platform/qcom/opensource/devicetree/oplus/platform_map.bzl` 把 `iceland-25926/25927/25978` 列在 `canoe` 下，`ivy-*` 列在 `alor` 下。只有 `iceland` 的 overlay 引用 `oplus_pogo_kb/iceland-oplus-pogopin-kb.dtsi`，它的键盘名依次是 "OPPO Pad 5 Pro"、"OnePlus Pad 3 Pro"、"OnePlus Pad 4"，内部名 "iceland" / "iceland-O" / "iceland-O"，对应三个 overlay 的 model：25926 `iceland`、25927 `iceland-O`、25978 `iceland-O EU/IN`。这与 OPD2511（OPPO，国行）、OPD2513（一加，国行）、OPD2514（一加，海外）对得上。三款都是 canoe。
- **Wi-Fi 芯片。** `wlan-devicetree/oplus/tablet-canoe-peach-cnss-overlay.dts` 的 `oplus,project-id` 包含上述 6 个 id，它 include `canoe-peach-cnss.dts`，节点是 `wlan_peach: compatible = "qcom,cnss-peach"`。cnss2 里 `"qcom,cnss-peach"` 对应 `PEACH_DEVICE_ID`，即 `0x110E`（`cnss_utils/cnss_common.h`）。qcacld 对 canoe 编的就是 `canoe_perf_peach-v2`，与手机相同。

## 载荷

| 包 | 文件 | 原始字节 sha256（strip 后、gzip 前） | 说明 |
| --- | --- | --- | --- |
| `pad-kmi6` | `qca_cld3_peach_v2.ko.gz` | `282e733b04a898b1c5342898998730ca945bbf92ee5e36bfef8fec28acc0fbed` | 平板的 qcacld + `source` 的 `0001`、`0002` + `fixes-*` 的 qca 部分 |
| `pad-kmi6` | `wonder.ko.gz` | `cdcbd0a50a14e13041f7a46e20c65cbeb085f47e0e93a4ef4545811134d37e02` | 15T 的 Google Wonder + `0005` + `fixes-0006`、`fixes-0009` |
| `pad-kmi6` | `opairshare_wonder_provider.ko.gz` | `aad4cd07e10c56d94ccb7a65b78d57fab3ce69c86ff93d2b45f0ce0d95982004` | 与 `canoe` 的 provider 同一份源码 |

gz 字节已登记在 `kernel/PAYLOAD.sha256`。vermagic 为 `6.12.58-android16-6-o-gf2684f691d2d-4k SMP preempt mod_unload modversions aarch64`。

`factory_wonder: auto`，带 provider，原因与 `n6-kmi5` 相同：

- cnss2 不导出 `cnss_set_vendor_wonder_priv_data`；
- DT 里没有 Wonder 节点。

平板源码里虽然有一份 `vendor/oplus/kernel/wifi/wonder`，但它自成一个 bazel 包，没有在 `oplus_local_modules.bzl` 里注册。它的版本表也接不住我们的 qca：qca 以 `WONDER_VERSION_1_4_1` 注册，这份 wonder 在 1.5.1 下只认 1.4 和 1.5。所以用的是 15T / Find X9 Ultra 的那一份。平板系统若真带了原厂 `wonder.ko`，`auto` 会把它换下来。

## 源码与补丁

| 项目 | 路径 | commit |
| --- | --- | --- |
| `android_kernel_modules_and_devicetree_oppo_sm8850` | `./` | `9c00d76025550b3e60b25ea1e210cf3160540f6c` |
| `android_kernel_common_oppo_sm8850` | `kernel_platform/common` | `f2684f691d2d585064cdb3aa5c1087b53943b946`（6.12.58，`KMI_GENERATION=6`；源码树与 Find X9 Ultra 的 `250ce37c` 相同） |
| `android_kernel_oppo_sm8850` | `kernel_platform/soc-repo` | `6e9dd7c9bc953b000eca61447debd4ac1350fae1` |

wlan：qcacld `36dcb08935`、cmn `92c4c04ab3`。它就是 Find N6 的 wlan 再加 OPPO 的四处小改动：

- `wma_features.c` 每日唤醒统计；
- 扫描日志；
- defconfig 去掉 LAPB；
- `dp_be_rx.c` 的 `rx_pkt_vdev_map` 循环修正。

这四处都与补丁不重叠。同样没有原厂 Google passthru。

所以补丁就是 [`n6-kmi5`](../n6-kmi5/README.md#补丁) 的那一套，做法、取舍与冲突处理都见那里，只有 `0004` 不同：

- `0001`、`0002`、`0003`、`0005`、`0006`：用 `n6-kmi5/source/` 的同名文件，在平板源码上零偏移、零 fuzz；
- **`source/0004-wonder-from-16.0.8.300-pad.patch`**：删掉平板自带 wonder 的 `BUILD.bazel` 与 `oplus_local_modules.bzl`，把 `debugfs.c`、`main.c` 换成 15T 的版本（`wonder` 目录整体等于 `bd5f07cb`），并在 `oplus_local_modules.bzl` 里照 Find X9 Ultra 注册 wonder。

按顺序打完这六个补丁，结果与构建用的树逐字节相同（在干净的 `9c00d760` 上验证过）。之后再打 `n6-kmi5/source/fixes-0001`～`0010`（所有包通用的修复，见 [`canoe`](../canoe/README.md#源码)），同样零偏移、零 fuzz，改动的 10 个文件与构建用的树逐字节相同。provider 没有变。

## 构建

与 `n6-kmi5` 相同（见 [n6-kmi5/README.md](../n6-kmi5/README.md#构建)），换成上表的三个 commit，`0004` 用本目录的那一个：

```bash
N=<OPAirDrop>/kernel/packs/n6-kmi5/source
for p in $N/0001-*.patch $N/0002-*.patch $N/0003-*.patch \
         <OPAirDrop>/kernel/packs/pad-kmi6/source/0004-wonder-from-16.0.8.300-pad.patch \
         $N/0005-*.patch $N/0006-*.patch $N/fixes-*.patch; do patch -p1 < "$p"; done
# bazel / strip / gzip 同 n6-kmi5
```

## ABI 核对

手上没有平板的原厂模块。平板的内核源码树与 Find X9 Ultra 的完全相同，所以拿 `x9u-kmi6` 对比：

| 对比 | 结果 |
| --- | --- |
| `pad-kmi6` qca 与 `x9u-kmi6` qca（内核源码树相同） | 613 个导入，名字与 CRC 全部相同，包括 `cnss_set_vendor_wonder_priv_data` `0x263061b2` |
| `pad-kmi6` qca 与 `op15-kmi6` qca | 613 个都在 `op15-kmi6` 里，CRC 全部一致；`op15-kmi6` 多同样的 3 个 |
| qca 定义的 passthru / OPAirDrop 相关函数与 `x9u-kmi6` | 152 个，完全相同 |
| qca 模块参数 | 131 个，与 `canoe` 完全相同；`awdl-stack.sh` 用到的 57 个都在 |
| wonder 与 `x9u-kmi6` wonder | 97 个导入，名字与 CRC 全部相同 |
| provider | 11 个导入的 CRC 都在 `common/gki/aarch64/abi.stg`（冻结的 KMI 6）里；其中 9 个也与 `x9u-kmi6`、`op15-kmi6` 或上游模块的同名导入一致，`component_add`、`component_del` 只有 provider 用 |

真正的判定在平板上：预检的 `awdld modcheck` 拿已加载的原厂模块做参照。上述核对通过，不能证明结构体布局、KCFI 和固件行为都没问题；搬过来的原厂 passthru 在平板的老代码和固件上能否正常工作，只能实机验证。
