# 驱动包 `x9u-kmi6a17`

OPPO Find X9 Ultra（PMA110 / PMA120 / CPH2841）与一加 15T（PLZ110），ColorOS 17（`6.12.69-android16-6` 这类比 OPPO 已公开源码更新的系统）。**没有实机验证。** 二进制由 `x9u-kmi6` 的 qca 改一个导入 CRC 得到（`cfg80211_inform_bss_frame_data` `0xa8c56d7b` → `0xbc699095`），wonder 相同。原因、来源、ABI 核对与风险见 [`x9u-kmi6/README.md`](../x9u-kmi6/README.md)。
