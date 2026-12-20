# 驱动包 `x9u-kmi6a17`

ColorOS / OxygenOS 17（`6.12.69-android16-6` 这类比 OPPO 已公开源码更新的系统）上的 `5.2.1.144V` 驱动。离线核对过的 17 固件（一加 15、15T，OPPO Find N6、Find X9 Ultra，一加 Pad 3 Pro、Pad 4，真我 GT8 Pro）都是同一个 ABI 类、原厂 qcacld 都是 `5.2.1.144V`，所以 `match.model` 写了已知的全部 SM8850 机型：一加 15（PLK110 / CPH2745 / CPH2747 / CPH2749）、15T（PLZ110）、Find N6（PLP110 / PLP120 / CPH2765）、Find X9 Ultra（PMA110 / PMA120 / CPH2841）、OPPO Pad 5 Pro（OPD2511 / OPD2512）、一加 Pad 3 Pro（OPD2513）、一加 Pad 4（OPD2514）、真我 GT8 Pro（RMX5200 / RMX5210）。平台名同为 `canoe` 的一加 15R、Ace 6T、真我 Neo 8（多半是 SM8845）没有写进来，它们只能把本包当兼容包。`driver_version` 是 `5.2.1.144V`，在原厂驱动也是 144V 的系统上，它排在同一档里别的版本的包前面。**没有实机验证**（`devices.verified` 为空），开机自动加载要等一次手动安装成功。 二进制由 `x9u-kmi6` 的 qca 改一个导入 CRC 得到（`cfg80211_inform_bss_frame_data` `0xa8c56d7b` → `0xbc699095`），wonder 相同（两者都带 `source/fixes-*`，哈希记在那里）。原因、来源、ABI 核对与风险见 [`x9u-kmi6/README.md`](../x9u-kmi6/README.md)。

## 改的那个 CRC

OPPO 与一加公开的源码只到 6.12.58（例如一加 15 的 16.0.10.601、Find X9 Ultra 的 16.0.x）。6.12.69 的系统（ColorOS / OxygenOS 17）里，原厂 cfg80211 导出的 `cfg80211_inform_bss_frame_data` CRC 是 `0xbc699095`，按公开源码编出来是 `0xa8c56d7b`。其余导入的 CRC，与上游 OPAirDrop 给 6.12.69（OPPO PMA120，Android 17）编的模块逐个一致：本包 qca 的 613 个导入都在上游模块里，名字与 CRC 全部相同。

上游在 cf77c19 里把这一个 CRC 改成了 `0xbc699095`，并在 PMA120 上实测发送 90 MB/s。这里用 `tools/kernel/patch_crc.py` 做同样的修改（`__versions` 与 `__version_ext_crcs` 两张表都改，并核对旧值），二进制其余字节不变；wonder 与 `x9u-kmi6` 相同：

```bash
python3 tools/kernel/patch_crc.py qca.ko qca.a17.ko cfg80211_inform_bss_frame_data a8c56d7b bc699095
```

CRC 改成一致，并不能证明背后的类型布局没变：如果 `struct cfg80211_inform_bss` 在 17 里真的改了，驱动会按旧布局传参。这是上游的取舍，这里照用，并且只在其余导入都和手机对得上时才会被选中。

## 为什么只留这一个 a17 包

以前还有 `op15-kmi6a17`（一加 15，137C）与 `pad-kmi6a17`（平板，140W），做法相同，只是基于各自的 qca。离线核对（`tools/check-stock-builds.py`，存档的 114 个固件）里，所有 Android 17 固件都是同一个 ABI 类、原厂驱动都是 144V，本包对得上，而且按「同档里与原厂驱动同版本的在前」总排在它们前面，那两个包永远不会被选中，所以删掉了。从 1.0.7.1 升级、正在用 `op15-kmi6a17` 的一加 15：下次安装时脚本发现已加载的模块不属于任何现有的包，先换回原厂驱动，再按现在的规则重新挑包。
