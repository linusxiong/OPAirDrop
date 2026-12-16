# 驱动包 `op15-*`：一加 15（PLK110 / CPH2745 / CPH2747 / CPH2749，SM8850）

驱动包的整体设计见 [`docs/DRIVER-PACKS.md`](../../../docs/DRIVER-PACKS.md)。15T 的包是 [`canoe`](../canoe/README.md)。

> **没有实机验证。** 这三个包都是按一加公开的源码编的，维护者手上没有一加 15。安装前，App 会把驱动要用的每个接口和手机上已加载的原厂模块逐个比对（`awdld modcheck`），对不上就在动 Wi-Fi 之前停下，所以装不上不会断网。能装上之后的收发表现，要等一加 15 用户反馈。

## 为什么一加 15 要三个包

一加 15 和 15T 的平台、SoC、Wi-Fi 芯片都一样（canoe + peach-v2），但原厂 Wi-Fi 模块不同：

- 一加 15 的 qcacld 是 `5.2.1.137C`，15T 是 `5.2.1.144V`；
- 两边 cnss2 的 TSF 接口不一样；
- 内核与 cfg80211 头文件不一样。

所以两款手机的驱动不能互相通用，驱动包靠 `match.model` 分开。一加 15 自己又分三种系统：

| 包 | 系统版本 | 内核 | 源码快照 |
| --- | --- | --- | --- |
| `op15-kmi5` | 国行 PLK110 16.0.7.207 ～ 16.0.10.502；海外 16.0.7.201 ～ 16.0.9.400 | `6.12.23-android16-5` | modules `102eb4a`（PLK110 16.0.10.502）+ common `a1608e0` + soc-repo `fc30e54`（9.400，没有更新的 KMI 5 快照） |
| `op15-kmi6` | 海外 16.0.10.601 | `6.12.58-android16-6` | modules `4c03af1` + common `4f5102f` + soc-repo `d56830f`（CPH 16.0.10.601） |
| `op15-kmi6a17` | ColorOS 17（Android 17），实测样本 `6.12.69-android16-6` | `6.12.*-android16-6` | 与 `op15-kmi6` 同一份二进制，只改了一个导入 CRC，见下 |

`op15-kmi6` 与 `op15-kmi6a17` 的机型和内核代数都一样，App 两个都解到手机上，脚本预检时用 `awdld modcheck` 挑和本机原厂模块对得上的那个（`select_pack_by_abi`）。

**16.0.5.701 及更早的系统靠 provider，未实测。** 那时原厂还没有 Google Wonder：没有原厂 `wonder.ko`，cnss2 也不导出 `cnss_set_vendor_wonder_priv_data`。对照一加公开的 4 个老快照（0.204 ～ 5.701），`op15-kmi5` 的 qca 要用的 cnss2 导出只缺这一个。所以 `op15-kmi5` 是 `factory_wonder: auto` 并带上 `opairshare_wonder_provider.ko`（与上游相同的约 100 行模块，构建见 [canoe/README.md](../canoe/README.md#provider16058701-及更早的系统)）：`/proc/kallsyms` 里查不到这个钩子时，先加载 provider 补上它，并建出 Wonder 要绑的平台设备。provider 导出的 CRC（`0x263061b2`）与 qca 导入的、新系统 cnss2 导出的完全相同。其余接口在老系统上对不对得上，由预检的 `awdld modcheck` 判定，对不上就以 `rc=21 system too old` 停下，提示先升级系统。新 qcacld 配老固件能不能正常收发，只能等老系统用户实测。

### `op15-kmi6a17` 改的那个 CRC

一加公开的源码只到 6.12.58（16.0.10.601）。6.12.69 的系统（ColorOS 17）里，原厂 cfg80211 导出的 `cfg80211_inform_bss_frame_data` CRC 是 `0xbc699095`，按公开源码编出来是 `0xa8c56d7b`。其余 615 个导入的 CRC，与上游 OPAirDrop 给 6.12.69（OPPO PMA120，Android 17）编的模块逐个一致。

上游在 cf77c19 里把这一个 CRC 改成了 `0xbc699095`，并在 PMA120 上实测发送 90 MB/s。这里用 `tools/kernel/patch_crc.py` 做同样的修改（`__versions` 与 `__version_ext_crcs` 两张表都改，并核对旧值），改完后与上游模块的 616 个导入名字和 CRC 全部相同。

CRC 改成一致，并不能证明背后的类型布局没变：如果 `struct cfg80211_inform_bss` 在 ColorOS 17 里真的改了，驱动会按旧布局传参。这是上游的取舍，这里照用，并且只在其余导入都和手机对得上时才会被选中。

## 补丁

- **`source/0001-opairdrop-passthru-op15.patch`**：canoe 包的 `0001`（基于 15T 的 144V）移植到一加 15 的 137C，三个包共用（`102eb4a` 与 `4c03af1` 的 wlan 源码相同）。直接套用时只有三处对不上：
  - `dp_be_rx.c`：变量声明的上下文不同，照原意补上 `scatter_ext`；
  - `wlan_policy_mgr_api.h`：四个 `policy_mgr_opairshare_*` 声明换了位置；
  - `dp_rx_mon_dest_1.0.c`：137C 的 `dp_rx_mon_check_n_drop_mpdu()` 是旧写法（没有 drop 上下文参数），按原意重写——本 MAC 没有监听信道时，不丢弃属于另一个有监听 vdev 的 MAC 的 MPDU；三个审计计数点照搬。

  另外，`pld_pcie_get_tsf_gpio()` 在 `DRIVER_PASSTHRU_MODE` 下不再调用 `cnss_get_wlan_tsf_gpio()`：ColorOS 17 与 15T 的 cnss2 都不再导出它，导入它会让模块以 `Unknown symbol` 被拒。拿不到引脚时，TSF GPIO 同步自己关掉（`wlan_hdd_tsf_plus_init` 打一行日志就放弃），AWDL 用不到它。
- **`source/0002-wonder-opairdrop-op15.patch`**：与 canoe 的 `0002` 内容相同。一加 15（16.0.7.201 起）与 15T 的原厂 Wonder 源码逐字节一致。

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
# 之后的 bazel / strip / gzip 与 canoe 相同；op15-kmi6a17 由 op15-kmi6 的 qca 生成：
python3 tools/kernel/patch_crc.py qca.ko qca.a17.ko cfg80211_inform_bss_frame_data a8c56d7b bc699095
```

## ABI 核对

手上没有一加 15 的原厂模块，只能做这些对比：

| 对比 | 结果 |
| --- | --- |
| `op15-kmi6` qca 与上游 6.12.69 模块 | 616 个导入名字相同，615 个 CRC 一致，只差 `cfg80211_inform_bss_frame_data` |
| `op15-kmi6a17` qca 与上游 6.12.69 模块 | 616 个导入名字与 CRC 全部一致 |
| `op15-kmi6` wonder 与上游 6.12.69 模块 | 共有 95 个导入 CRC 全部一致 |
| `op15-kmi6` qca 与 canoe（15T，KMI 5） | 615 个共有导入里 337 个 CRC 不同：KMI 5 与 6 的二进制不能混用 |

真正的判定在手机上：预检的 `awdld modcheck` 拿已加载的原厂模块做参照。
