# kernel：随 APK 一起装进手机的驱动

这个分支只带 **SM8850（canoe）** 一套驱动：

| 文件 | 作用 |
| --- | --- |
| `packs/canoe/` | SM8850 驱动包：`qca_cld3_peach_v2`（Wi-Fi 芯片驱动）和 `wonder`（AWDL 虚拟网卡驱动），以及源码补丁、编译方法和实测记录，见 [packs/canoe/README.md](packs/canoe/README.md) |
| `wonder-ven` | 给 `wonder0` 下发厂商命令的小工具（设置信道、速率等） |
| `PAYLOAD.sha256` | 上面这些二进制的 SHA-256 登记表。`tools/verify-payload.sh` 会逐个核对，没登记的驱动打不进 APK |
| `source/` | 上游 SM8750 驱动的改动（overlay）。SM8850 的补丁就是从这份改动三方合并出来的，留作对照 |

驱动包的组织方式见 [docs/DRIVER-PACKS.md](../docs/DRIVER-PACKS.md)。
