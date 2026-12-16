# 驱动包 `pad-kmi6a17`

OPPO Pad 5 Pro（OPD2511）、一加 Pad 3 Pro（OPD2513）、一加 Pad 4（OPD2514），ColorOS 17（`6.12.69-android16-6` 这类比已公开源码更新的系统）。**没有实机验证。** 二进制由 `pad-kmi6` 的 qca 改一个导入 CRC 得到（`cfg80211_inform_bss_frame_data` `0xa8c56d7b` → `0xbc699095`），wonder 与 provider 相同。原因、来源、ABI 核对与风险见 [`pad-kmi6/README.md`](../pad-kmi6/README.md)。
