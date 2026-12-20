# 驱动包 `op15-*`：一加 15（PLK110 / CPH2745 / CPH2747 / CPH2749，SM8850）

驱动包的整体设计见 [`docs/DRIVER-PACKS.md`](../../../docs/DRIVER-PACKS.md)。15T 的包是 [`canoe`](../canoe/README.md)。

> **没有实机验证。** 这两个包都是按一加公开的源码编的，维护者手上没有一加 15。安装前，App 会把驱动要用的每个接口和手机上已加载的原厂模块逐个比对（`awdld modcheck`），对不上就在动 Wi-Fi 之前停下，所以装不上不会断网。能装上之后的收发表现，要等一加 15 用户反馈。

## 为什么一加 15 要两个包

一加 15 和 15T 的平台、SoC、Wi-Fi 芯片都一样（canoe + peach-v2），但原厂 Wi-Fi 模块不同：

- 一加 15 的 qcacld 是 `5.2.1.137C`，15T 是 `5.2.1.144V`；
- 两边 cnss2 的 TSF 接口不一样；
- 内核与 cfg80211 头文件不一样。

所以两款手机的驱动不能互相通用，驱动包靠 `match.model` 分开（现在只决定先后，见 `docs/DRIVER-PACKS.md`）。一加 15 自己又分两种第 16 版系统：

| 包 | 系统版本 | 内核 | 源码快照 |
| --- | --- | --- | --- |
| `op15-kmi5` | 国行 PLK110 16.0.7.207 ～ 16.0.10.502；海外 16.0.7.201 ～ 16.0.9.400 | `6.12.23-android16-5` | modules `102eb4a`（PLK110 16.0.10.502）+ common `a1608e0` + soc-repo `fc30e54`（9.400，没有更新的 KMI 5 快照） |
| `op15-kmi6` | 海外 16.0.10.601 | `6.12.58-android16-6` | modules `4c03af1` + common `4f5102f` + soc-repo `d56830f`（CPH 16.0.10.601） |

一加 15 的 ColorOS / OxygenOS 17 原厂驱动已经是 `5.2.1.144V`，用 [`x9u-kmi6a17`](../x9u-kmi6a17/README.md)。以前的 `op15-kmi6a17`（本包的 qca 改一个 CRC）在离线核对里永远排在它后面，已经删除。

**16.0.5.701 及更早的系统靠 provider，未实测。** 那时原厂还没有 Google Wonder：没有原厂 `wonder.ko`，cnss2 也不导出 `cnss_set_vendor_wonder_priv_data`。对照一加公开的 4 个老快照（0.204 ～ 5.701），`op15-kmi5` 的 qca 要用的 cnss2 导出只缺这一个。所以 `op15-kmi5` 是 `factory_wonder: auto` 并带上 `opairshare_wonder_provider.ko`（与上游相同的约 100 行模块，构建见 [canoe/README.md](../canoe/README.md#provider16058701-及更早的系统)）：`/proc/kallsyms` 里查不到这个钩子时，先加载 provider 补上它，并建出 Wonder 要绑的平台设备。provider 导出的 CRC（`0x263061b2`）与 qca 导入的、新系统 cnss2 导出的完全相同。其余接口在老系统上对不对得上，由预检的 `awdld modcheck` 判定，对不上就以 `rc=21 system too old` 停下，提示先升级系统。新 qcacld 配老固件能不能正常收发，只能等老系统用户实测。

## 补丁

- **`source/0001-opairdrop-passthru-op15.patch`**：canoe 包的 `0001`（基于 15T 的 144V）移植到一加 15 的 137C，两个包共用（`102eb4a` 与 `4c03af1` 的 wlan 源码相同）。直接套用时只有三处对不上：
  - `dp_be_rx.c`：变量声明的上下文不同，照原意补上 `scatter_ext`；
  - `wlan_policy_mgr_api.h`：四个 `policy_mgr_opairshare_*` 声明换了位置；
  - `dp_rx_mon_dest_1.0.c`：137C 的 `dp_rx_mon_check_n_drop_mpdu()` 是旧写法（没有 drop 上下文参数），按原意重写——本 MAC 没有监听信道时，不丢弃属于另一个有监听 vdev 的 MAC 的 MPDU；三个审计计数点照搬。

  另外，`pld_pcie_get_tsf_gpio()` 在 `DRIVER_PASSTHRU_MODE` 下不再调用 `cnss_get_wlan_tsf_gpio()`：ColorOS 17 与 15T 的 cnss2 都不再导出它，导入它会让模块以 `Unknown symbol` 被拒。拿不到引脚时，TSF GPIO 同步自己关掉（`wlan_hdd_tsf_plus_init` 打一行日志就放弃），AWDL 用不到它。
- **`source/0002-wonder-opairdrop-op15.patch`**：与 canoe 的 `0002` 内容相同。一加 15（16.0.7.201 起）与 15T 的原厂 Wonder 源码逐字节一致。
- **`source/fixes-0001` ～ `fixes-0010`**：所有包通用的修复，与 [`canoe`](../canoe/README.md#源码) 的同名文件逐字节相同，两个包都在 `0001`、`0002` 之后按编号打。在两棵树（`102eb4a`、`4c03af1` + 本包补丁）上都零偏移、零 fuzz，改动的 10 个文件与各自构建用的树逐字节相同。

| 包 | qca 原始字节 sha256（strip 后、gzip 前） | wonder 原始字节 sha256 |
| --- | --- | --- |
| `op15-kmi5` | `109d8d70fab8f53fa96d31b53f324187b12384ab4d4e1ced628d280907fa1e94` | `ad3c23509a9fcb76a83ad141f3360f66804498a6b7cb31d1dab720d72a7cf975` |
| `op15-kmi6` | `462ddf055a903d07ca646036e513ec1bff976b151e36aaab4b3375f960b671f6` | `975eb66117c0be84473956b1feeddf5cb8640f61483df9122ef93a546f1446c2` |

  gz 字节已登记在 `kernel/PAYLOAD.sha256`。qca 是 137C + `0001` + `fixes-*` 的 qca 部分，wonder 是原厂 Wonder + `0002` + `fixes-0006`、`fixes-0009`。

## 构建

与 canoe 相同（见 [canoe/README.md](../canoe/README.md#构建)），换成 `oneplus_15.xml`，并把三个一加仓库切到上表的快照：

```bash
repo init -u https://github.com/OnePlusOSS/kernel_manifest -b oneplus/sm8850 -m oneplus_15.xml --depth=1
repo sync -c --no-tags
# op15-kmi5 才需要：切到 16.0.10.502 快照
git -C kernel_platform/common fetch --depth=1 origin a1608e093685137d892677791249c301014bc79f && git -C kernel_platform/common checkout a1608e09
git -C kernel_platform/soc-repo fetch --depth=1 origin fc30e54174d254ff7f33622a9278e4435f6718d2 && git -C kernel_platform/soc-repo checkout fc30e541
git fetch --depth=1 origin 102eb4ac5748c129df89e0226e9089f9534e4b38 && git checkout 102eb4ac
patch -p1 < <OPAirDrop>/kernel/packs/op15-kmi6/source/0001-opairdrop-passthru-op15.patch
patch -p1 < <OPAirDrop>/kernel/packs/op15-kmi6/source/0002-wonder-opairdrop-op15.patch
for p in <OPAirDrop>/kernel/packs/op15-kmi6/source/fixes-*.patch; do patch -p1 < "$p"; done
# 之后的 bazel / strip / gzip 与 canoe 相同
```

## ABI 核对

手上没有一加 15 的原厂模块，只能做这些对比：

| 对比 | 结果 |
| --- | --- |
| `op15-kmi6` qca 与上游 6.12.69 模块 | 616 个导入名字相同，615 个 CRC 一致，只差 `cfg80211_inform_bss_frame_data` |
| `op15-kmi6` wonder 与上游 6.12.69 模块 | 共有 95 个导入 CRC 全部一致 |
| `op15-kmi6` qca 与 canoe（15T，KMI 5） | 615 个共有导入里 337 个 CRC 不同：KMI 5 与 6 的二进制不能混用 |

真正的判定在手机上：预检的 `awdld modcheck` 拿已加载的原厂模块做参照。
