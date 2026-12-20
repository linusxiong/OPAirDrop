# 驱动包（driver packs）：一个 APK 适配多种机型

> **本分支（SM8850 版）只带 SM8850（`canoe` 平台）的包**：发布的 APK 只适用于 SM8850，SM8750 请用上游原版。现有 7 个包，覆盖一加 15、15T，OPPO Find N6、Find X9 Ultra，OPPO Pad 5 Pro、一加 Pad 3 Pro、Pad 4，以及真我 GT8 Pro 的 17，见下表；只有 `canoe` 在一加 15T 上实机验证过。`sun` 包在本分支里已经删除，下文提到它只是为了说明机制。

## 为什么要有驱动包

以前 APK 只带一套 SM8750 模块，"这台手机能不能用、该装哪几颗"写死在三处：

- `tools/awdl-stack.sh`：预检只认 `sun`，模块文件名固定；
- `BootModuleManager`：开启开机自动加载前，按 `SM8750` + `6.6.x-android15` 校验；
- 开机模块的 `service.sh`：守卫逻辑与上一条相同。

可是同一颗 WCN7851 也出现在别的 SoC 上，例如一加 15T：SM8850、`6.12-android16` GKI、`WLAN.GNG.2.0` 固件。这些机型需要：

- **按自己的 vendor 源码编出的模块。** vermagic、KMI 和导入符号的 CRC 都不同，SM8750 的 `.ko` 根本 `insmod` 不进去。
- **不同的加载步骤。** 例如 SM8850 原厂已经自带 Google Wonder 栈：开机时 `wonder.ko` 已经加载，cnss2 从 DT 建好了 provider，mac80211 自带 minstrel。所以这类机型只换 qca 和 wonder 两颗，还要先卸掉原厂 wonder，退出时再装回。

驱动包把"一种平台 + 一套模块 + 加载方式"做成一个目录，要达到三个目标：

1. 一个 APK 同时带多套模块，每台手机只解压、只加载自己那套；
2. 加机型只需加一个目录，不改 Java 和脚本；
3. 挑包规则只有一份。App、脚本、开机模块三处读的是同一份 `pack.json` 生成的描述。

## 目录布局

```
kernel/packs/<id>/
├── pack.json              # 描述：匹配规则、模块、加载方式
├── qca_cld3_peach_v2.ko.gz
├── wonder.ko.gz
├── source/                # 可复现构建用的补丁（相对该机型官方源码）
└── README.md              # 目标设备、构建命令、ABI 核对结果、实机记录
```

本分支现有的包（都是 SM8850 / `canoe` + WCN7851）：

| id | `match.model`（为哪些机型编的） | 内核 | `driver_version` | 模块 | 实机验证（`devices.verified`） | 说明 |
| --- | --- | --- | --- | --- | --- | --- |
| `canoe` | 一加 15T（PLZ110）、OPPO Find N6（PLP110 / PLP120 / CPH2765） | `6.12.*-android16-5*` | 5.2.1.144V | provider、qca、wonder | 一加 15T | 见 [`kernel/packs/canoe/README.md`](../kernel/packs/canoe/README.md)；N6 未实测 |
| `n6-kmi5` | OPPO Find N6、一加 15T | `6.12.*-android16-5*` | 5.2.1.140W | provider、qca、wonder | — | N6 公开源码；也给 15T 的 140W 老系统（16.0.5.70x） |
| `op15-kmi5` | 一加 15（PLK110 / CPH2745 / CPH2747 / CPH2749）、真我 GT8 Pro（RMX5200 / RMX5210） | `6.12.*-android16-5*` | 5.2.1.137C | provider、qca、wonder | — | 按官方源码编译 |
| `op15-kmi6` | 一加 15、真我 GT8 Pro | `6.12.*-android16-6*` | 5.2.1.137C | qca、wonder | — | 一加 15 的 16.0.10.601、真我 GT8 Pro 的 16.0.9.404 |
| `x9u-kmi6` | OPPO Find X9 Ultra（PMA110 / PMA120 / CPH2841）、一加 15T、三款平板（OPD2511 / OPD2512 / OPD2513 / OPD2514） | `6.12.*-android16-6*` | 5.2.1.144V | qca、wonder | — | Find X9 Ultra 公开源码（平板的内核源码树相同），见 [`kernel/packs/x9u-kmi6/README.md`](../kernel/packs/x9u-kmi6/README.md) |
| `x9u-kmi6a17` | 已知的全部 SM8850 机型（一加 15、15T，Find N6、Find X9 Ultra，三款平板，真我 GT8 Pro） | `6.12.*-android16-6*` | 5.2.1.144V | qca、wonder | — | ColorOS / OxygenOS 17 的 144V 驱动，改一个 cfg80211 CRC，见 [`kernel/packs/x9u-kmi6a17/README.md`](../kernel/packs/x9u-kmi6a17/README.md) |
| `pad-kmi6` | OPPO Pad 5 Pro（OPD2511 / OPD2512）、一加 Pad 3 Pro（OPD2513）、一加 Pad 4（OPD2514） | `6.12.*-android16-6*` | 5.2.1.140W | provider、qca、wonder | — | 平板公开源码，给 140W 的平板系统，见 [`kernel/packs/pad-kmi6/README.md`](../kernel/packs/pad-kmi6/README.md) |

以前还有 `op15-kmi6a17` 与 `pad-kmi6a17`（137C / 140W 的 qca 改同一个 CRC）。离线核对里所有 Android 17 固件都是同一个 ABI 类、原厂驱动都是 144V，`x9u-kmi6a17` 对得上并且总排在它们前面，它们永远不会被选中，所以删掉了；CRC 的来龙去脉留在 `x9u-kmi6a17` 的 README。从 1.0.7.1 升级时，若本次开机加载的还是被删的包：`state/pack-chosen` 指向不存在的包会被忽略，已加载模块的指纹不属于任何现有的包，下次安装先换回原厂驱动再重新挑包；`stop` 按模块名卸载、按原厂文件装回，不需要被删的包的文件；开机模块 payload 里它的模块与 env 在下次部署时清掉。

除 `canoe` 在一加 15T 上之外，所有组合都**没有实机验证**；它们的开机自动加载都要先手动装成功一次。

**2026-12-20 的驱动（[`kernel/packs/fixes`](../kernel/packs/fixes/README.md) 的 0001-0010，未实机验证）。** 七个包的 qca 和 wonder 都换成了各自源码树打上这十个修复编出来的版本，provider 没变；补丁在各包 `source/fixes-*`，哈希在各包 README。导入的名字与 CRC 与上一版逐个相同，所以下面离线核对的选择与判定不变。行为上的差别：

- 停不下来的停止、清理不了的启动都由驱动保留，可以重试（`opairshare_teardown_retry`），不再崩溃或在旧的上下文上再分配一个；脚本按失败的停止处理：本次开机标记，不删接口、不卸模块。
- **35 个存档的第 5 代内核构建（一加 15、15T、真我 GT8 Pro 的 16.0.5.70x 及更早，清单在 fixes README 的 0006 一节）**：原厂 `mac80211.ko` 没有编进任何速率控制算法，之前的 wonder 在这些系统上注册失败（`Failed to select rate control algorithm`，`ieee80211_register_hw` -2）。现在 wonder 在 -ENOENT 时改用 `HAS_RATE_CONTROL` 重新注册（速率本来就由 qca 定）。它们选到的包（`op15-kmi5`，15T 为 `n6-kmi5`）因此应当能装上，**没有实机验证**：帧头 duration 由谁填、A-MSDU 上限固定在 4095 的影响都还要实测。wonder 的只读参数 `rate_control` 读出 `mac80211` 或 `driver`，脚本把它写进 `DRIVER_SWAP_DONE` 行和诊断；调试时 `WONDER_RATE_CONTROL=driver` 让有 minstrel 的手机也走这条路径。
- tap 的开始和停止不再改手机已经允许 5745 的国家（以前每次都设成 CN，6 GHz 上的 STA 会被断开）；6 GHz 从 5935 MHz 算起。

上游的 `sun`（SM8750）包把模块留在 `kernel/` 根目录（`payload_dir: "../.."`），APK 里的文件名不变，所以已装用户覆盖升级不受影响。

## `pack.json`

```json
{
  "schema": 1,
  "id": "canoe",
  "title": "Snapdragon 8 Elite Gen 5 (SM8850 / canoe) + WCN7851",
  "match": {
    "board": ["canoe"],
    "soc_model": ["SM8850"],
    "model": ["PLZ110"],
    "kernel": "6.12.*-android16-5*",
    "wifi_pci": "17cb:110e"
  },
  "driver_version": "5.2.1.144V",
  "devices": { "verified": ["PLZ110"] },
  "payload_dir": ".",
  "staged_names": "suffixed",
  "modules": { "qca": "qca_cld3_peach_v2.ko.gz", "wonder": "wonder.ko.gz" },
  "factory_wonder": "replace",
  "qca_params": ""
}
```

| 字段 | 含义 |
| --- | --- |
| `id` | `[a-z0-9][a-z0-9_-]*`，全局唯一。多个包同时命中时都是候选，按下文「挑包顺序」排好，由预检比对接口后挑 |
| `match.board` | 与 `ro.board.platform` 比较（也接受 `ro.vendor.qti.soc_name`）；与下一项命中其一即可 |
| `match.soc_model` | `ro.soc.model` 以它开头即算命中（不区分大小写） |
| `match.model` | 可选。这个包是为哪些机型（`ro.product.model`，不区分大小写，整串相等）编的。**只决定先后，不拦人**：写了本机机型的包是「本机包」，排在前面；平台与内核对得上、却没写本机机型的包是「兼容包」，排在后面，而且只有原厂模块逐个接口比对通过才装（见下文「兼容包」）。一加 15 与 15T 平台、SoC、Wi-Fi 芯片都一样，原厂 Wi-Fi 模块却不同（qcacld 137C 与 144V），所以为一台编的模块在另一台上只能当兼容包试。没写 `match.model` 的包对任何机型都是兼容包 |
| `devices.verified` | 在哪些机型（`ro.product.model`）上用**这个包**实测过。只对这个包、这个包的内核算数：15T 在 `canoe` 里测过，不等于它在别的包上也测过。开机自动加载只直接加载列了本机型的包（见下文「开机自动加载」）；`[]` 表示谁都没测过 |
| `driver_version` | 可选。包里 qca 是从哪个 qcacld 版本编的，例如 `5.2.1.144V`（qca 模块的 `.rodata` 里就有这个串，原厂模块也是）。本机包与兼容包两档里，各自与本机原厂驱动版本相同的排在前面。现有的包都写了，并与模块里的串核对过；不写就按 id |
| `match.kernel` | `uname -r` 的 shell glob（只支持 `*` 与 `?`）。平台命中但内核不符时不加载，这样 OTA 换了 GKI 也不会去 `insmod` 不兼容的模块。glob 要写到 KMI 代数（如 `6.12.*-android16-5*`）：`android16-5` 与 `android16-6` 的符号 CRC 有三百多个不同，一代编的模块另一代装不上 |
| `match.wifi_pci` | 说明性字段。目前所有包都是 WCN7851，芯片校验仍由预检统一完成 |
| `modules` | 按角色列出模块：`qca`、`wonder` 必填，`provider`、`mac80211` 选填，缺省表示用原厂的或不需要 |
| `payload_dir` | 模块所在目录，相对 `pack.json`，默认 `.` |
| `staged_names` | `suffixed`（默认）时，模块在 APK 里叫 `<模块>.<id>.ko`，几个包可以并存；`plain` 时保留原名，只给 `sun` 用于兼容 |
| `factory_wonder` | `none`：原厂没有 wonder；`replace`：加载前先 `rmmod` 原厂 wonder，`stop` 和恢复原厂时再装回；`auto`：系统里有原厂 `wonder.ko` 就按 `replace` 办，没有就不换。配合 `modules.provider`：cnss2 不导出 `cnss_set_vendor_wonder_priv_data`（`/proc/kallsyms` 里查不到）时先加载 provider 补上这个钩子，与上游 49cb087 的判断相同。15 / 15T 的 16.0.5.701 及更早系统靠这条路 |
| `qca_params` | 追加到 qca `insmod` 的参数（空格分隔），用于该平台固件需要的不同默认值 |

`insmod` 按 `.modinfo` 里的模块名加载，与文件名无关。所以 `wonder.canoe.ko` 加载后仍然是 `wonder`，脚本里的 `/sys/module/...` 路径不用改。

## 运行时流程

1. **构建时**，由 `android/app/build.gradle` 的 `stageKernelAssets` 完成：
   1. 读每个 `kernel/packs/*/pack.json`，校验字段；
   2. 把模块解压为 APK 里的文件名；
   3. 为每个包生成 `assets/kernel/pack-<id>.env`（给脚本）和一行 `assets/kernel/packs.tsv`（给 App）；
   4. 把所有包的模块导入的符号名去重排好，写进 `assets/kernel/pack-symbols.txt`（给 `awdld abidump`，见下文「没有合用包的手机」）；
   5. 最后统一写进 `SHA256SUMS`。

   文件名冲突、缺模块、id 重复、字段里有引号或换行时，构建直接失败。
2. **App 侧**，由 `KernelPayload.candidatesForDevice()` 读 `packs.tsv`，按下文「挑包顺序」找出本机的全部候选包并排好，不需要 root：
   - `DriverSetup.unpack()` 只解压候选包的 `.ko`，别的包的模块不落盘，以前留下的也会清掉；
   - "有新驱动"的指纹按候选包的 qca + wonder 计算，脚本选中其中任何一个都算最新；
   - 首页「芯片」一行按 `KernelPayload.support()` 分五种说法：不是 SM8850（本版只适用于 SM8850）；是 SM8850 但这一代内核还没有包（报出内核，例如 `6.12-android16-7`）；有本机包（支持）；只有兼容包（可尝试，安装前先和系统比对）；有候选、但启动时已以 root 比对过、一个都对不上（不适配，见下文「没有合用包的手机」）；
   - 开机自动加载前的校验、以及开机模块 `service.sh` 的守卫，都由全部包生成。没有命中任何包时，模块自行禁用；命中的包都没在本机型上实测过时见下文「开机自动加载」。
3. **脚本侧**，`awdl-stack.sh` 遍历 `$BASE/pack-*.env`，用同一规则找候选包（`matching_packs`），然后设置 `KO_QCA`、`KO_WONDER`、`KO_PROVIDER`、`KO_MAC`。预检的最后一步 `select_pack_by_abi` 按顺序再按接口挑一次：
   - 对每个候选包跑 `awdld modcheck`：包里每个模块导入的每个符号，CRC 必须和手机上**已加载**的原厂模块导入同一符号时的 CRC 一致（已加载说明内核认它），而且符号必须存在（`/proc/kallsyms`、原厂模块或包里别的模块提供）。这正是 `insmod` 时内核要查的东西，只是提前在动 Wi-Fi 之前、只看文件就查完；
   - 取第一个通过的包，记进 `state/pack-chosen`，同一次开机里 `stop`、`status` 都用它；日志里是 `PACK_SELECTED <id> tier=named|compat`；
   - 有包对不上：`rc=21`，detail 以 `driver interface mismatch:` 开头，写明每个包第一个对不上的符号；
   - 本机包判不了（没有 `awdld`、没有可比的原厂模块）：退回第一个本机包，和以前一样；兼容包判不了一律不装，见下文；
   - 只剩兼容包、又都判不了：`rc=21`，detail 以 `driver interface unverified:` 开头，写明每个包为什么没法确认；
   - `PACK=<id>` 可以强制指定，被强制的包按本机包处理；
   - 目录里一个 env 都没有（手动 push 模块调试）时，按旧的 SM8750 文件名处理；
   - 有 env 但没有一个命中时，预检失败，并列出平台、SoC、机型、内核和现有包，例如 `PREFLIGHT_FAILED rc=22 no driver pack for this phone: board=canoe soc=SM8850 model=PMA120 kernel=6.12.80-android16-7-…`。App 对 SM8850 手机说「这一代内核还没有适配的驱动」，不说「不是 SM8850」。

### 挑包顺序

App（`KernelPayload.candidates`）、脚本（`matching_packs`）和开机守卫（`BootModuleManager.packGuard`）用同一条规则：

1. 候选 = 平台（`board` 或 `soc_model`）与内核 glob 都对得上的全部包。机型不再拦人；
2. 写了本机机型的包（本机包）在前，其余（兼容包）在后；
3. 每一档里，`driver_version` 与本机原厂 qca 的 qcacld 版本相同的在前。于是有四组：本机包 + 同版本、其余本机包、兼容包 + 同版本、其余兼容包。原厂版本由脚本在预检时从原厂 `qca_cld3_peach_v2.ko` 文件里读（`factory_driver_version`，只读文件、不需要模块已加载）；读不到，或 App 侧（App 读不了 `/vendor_dlkm`），就按 id；
4. 每一组内按 id。

例：140W 系统（15T 的 16.0.5.70x）上 `n6-kmi5` 排在 `canoe` 前，144V 系统上反过来；ColorOS 17 的一加 15（144V）上 `x9u-kmi6a17` 排在 `op15-kmi6` 前；144V 的平板 16.x 上 `x9u-kmi6` 排在 140W 的 `pad-kmi6` 前。开机自动加载的规则不受顺序影响。

### 兼容包

兼容包是为别的机型编的，平台、内核代数对得上不等于能用。所以它比本机包多三道关，全在动 Wi-Fi 之前：

- **原厂驱动必须是已加载的 `qca_cld3_peach_v2`（WCN7851）。** `/vendor_dlkm` 里可能同时有 `kiwi_v2`（WCN7850）、`wcn7750` 等别的变体，那是别的芯片，驱动包解决不了：都不合时 `rc=22`，detail 是 `unsupported Wi-Fi driver loaded (expected qca_cld3_peach_v2; loaded=qca_cld3_kiwi_v2)`，App 会说出芯片型号。原厂驱动没加载时没有东西可比，也不装；
- **`awdld modcheck` 必须明确说合用（退出码 0）。** 没有 `awdld`、包的模块缺失（2）、没有可比的原厂模块（3）都算判不了，不装；
- **开机自动加载只在手动装成功过之后**（见下；这一条对没实测过的本机包也一样）。

`modcheck` 只看导入符号的 CRC。结构体布局、kCFI、固件接口它都看不到，所以兼容包通过比对也只是「可以试」：首页标「可尝试」，README 里没有实测的机型都标「未实测」。

**没有列在任何包里的 canoe / SM8850 设备、第 5 代内核（`6.12.*-android16-5*`）**：候选是 `canoe`（144V）、`n6-kmi5`（140W）、`op15-kmi5`（137C）三个兼容包，`pad-kmi6` 与 `x9u-*` 是第 6 代内核的包，不在其中。顺序按上面的规则：与原厂 qca 同一 qcacld 版本的那个在前（读不到版本时 `canoe`、`n6-kmi5`、`op15-kmi5`）。决定权在兼容包的关卡：已加载的原厂驱动得是 `qca_cld3_peach_v2`（WCN7851），然后按顺序第一个 `modcheck` 明确合用的包被选中；都不合用是 `rc=21`，detail 列出每个包第一个对不上的符号；原厂驱动是别的变体则是 `rc=22`。开机自动加载在这台设备上手动装成功之前不会装。没有一个候选合用时（root 授权过后台的 `survey` 一个 `ok` 也没有，或安装预检 `rc=21` / `rc=22`），这台设备会经崩溃报告的设备上报（`DeviceReport`，见下面「没有合用包的手机」）带着 `survey` 报上来，据此再决定要不要为它单独编包。机型名、ROM 名都不是判据：移植系统的平板可能报出别家的机型号，却是另一颗芯片。

### 开机自动加载

开机时没人看着，装坏了只能等人发现 Wi-Fi 没了。所以开机自动加载只直接加载**在本机型上实测过的包**（这个包的 `devices.verified` 列了本机型）；别的包——不论是本机包（写了本机型、但没实测过，例如现在的 `op15-*`）还是兼容包——都要**同一个包已经在同一个内核版本（`uname -r`）和同一个系统版本（`ro.build.fingerprint`，取不到时 `ro.build.display.id`）上手动装成功过**，才会在开机时加载：

- 手动安装（首页、功能页、或打开接收时自动装）装成功、AWDL 接口起来以后，脚本的 `record_install` 写一行 `pack=<id> kernel=<uname -r> build=<fingerprint>`：写进本次的 `state/manual-install`、开机模块的 `payload/state/manual-install`（模块已存在时；App 部署或重新部署模块时也会从自己的 state 拷过去），以及 App 能读的 `files/manual-install`；
- 开机模块的 `service.sh`：命中的包里有本机型实测过的、或者那一行与本机此刻一字不差的，照常加载；否则在 `boot.log` 写 `autoload pending: …; nothing loaded` 后什么都不做地退出——不自禁，手动装成功后下次开机就能加载；
- 没有 Root 模块管理器时的兜底（解锁后的 `BootDriverJob`）用同一条规则（`KernelPayload.autoloadAllowedForDevice`），并以 `BOOT_AUTOLOAD=1` 调脚本；
- 脚本自己在开机路径（`BOOT_AUTOLOAD=1` 或 `BASE` 在开机模块目录里）也再查一遍：没实测过又没手动装成功过的包不会被选中；只剩这种包时以 `rc=25`（`autoload pending:`）退出，不写回执；
- 开机模块的 payload 只放开机能加载的那（几）个包的模块——本机型实测过的，和手动安装记录里的那个（`BootModuleManager.moduleSyncScript` 部署时按 `KernelPayload.autoloadPacks` 放；手动安装改了记录后，脚本的 `sync_boot_payload` 当场换上）。App 自己的目录照旧放全部候选。开机时模块不在 payload 里的包直接跳过，日志写 `autoload skipped: its modules are not in this payload`，不算故障；预检也不再因为第一个候选的模块不在而报 `rc=20`。

系统 OTA 之后内核或 fingerprint 变了，那一行就不再匹配，开机时又什么都不做，直到再手动装成功一次。功能页「开机自动加载驱动」那一行此时写「等一次手动安装」。

**从 1.0.7.1 及更早版本升级**：那时为本机型编的包（例如一加 15 的 `op15-*`）开机就会加载。现在它们没有实测记录，升级后第一次开机不会自动加载，要先手动装一次；开启时的提示和功能页都会这么说。

### 开机自动加载的崩溃守卫

驱动要是在开机加载时让内核崩溃，下次开机会再来一遍，手机就进了重启循环。所以开机路径（模块与解锁后兜底两条都走脚本 `cmd_boot`）在换驱动之前写一个记号（本次开机的 boot id，`sync` 落盘到 `state/autoload-loading`），换驱动按普通方式失败（原厂驱动已装回）时立即清掉，成功时由一个脱离的后台进程（`awdl-stack.sh crash-hold`）在**加载后 240 秒**清掉，并把计数归零。

下次开机加载前若发现别的开机留下的记号，说明那次开机加载了驱动、却没撑过这 240 秒，这次就不加载（`rc=25`，日志 `AUTOLOAD_SKIPPED`，不写回执），并按开机原因（`sys.boot.reason`，取不到时 `ro.boot.bootreason`）计数：

- 原因里有 panic、watchdog、hw_reset 之类：直接停用；
- 是有人要求的重启或关机（`userrequested`、`shell`、`adb`、OTA、recovery、bootloader、`shutdown,*`）：不计数，只跳过这一次；
- 其他（空、光秃秃的 `reboot`、硬冻屏后长按开机的冷启动）：计一次，**连续两次**就停用。中间只要有一次加载后撑过了 240 秒，计数就归零。

ColorOS 对内核崩溃和电源菜单的重启都只写一个光秃秃的 `reboot`。所以开机原因说不清时，再看系统自己的记录：每次由系统执行的关机或重启（`ShutdownThread`），都会在 `/data/system/shutdown-checkpoints` 里留一个文件，每个请求一行 `Shutdown request from … for reason <原因> at …`；内核崩溃和看门狗复位不经过它，什么都不写。加载时记下那里已有的文件名（`state/autoload-loading.ckpt`），下次开机若有加载之后新写的文件、而且里面每个请求的原因都是有人要求的那几种，就按「有人要求的重启」处理：不计数，仍跳过这一次。没有新文件、请求没写原因、或原因是 RescueParty 之类，都照旧计数；开机原因点名 panic 时照旧直接停用。App 因唤醒连续失败而重启驱动栈时写的是同一个记号，按同样的办法判断。这种文件格式只在 AOSP 源码里看过，还没有在 ColorOS 上实测：文件里要是没有 `for reason`，就和以前一样。

停用时脚本写 `state/autoload-stopped`（原因一行），此后开机都不再加载；App 启动时读到它，会关掉「开机自动加载驱动」并移除开机模块，功能页那一行写明原因。人确认后在那里重新打开，`enableWithCheck` 会清掉这几个记账文件，重新计数。

为什么是 240 秒、两次：驱动加载引发的崩溃都在这段时间里报出来——软锁死 20 秒、RCU 停滞 21 秒（GKI 默认值），qca 可能触发的 WLAN 固件 / SSR 看门狗几十秒，挂起任务（ROM 若设成挂起即 panic）在 120 秒超时后的第一次检查，最晚 240 秒。窗口再长，落在里面的正常重启就更多。两次是为了不让一次普通的重启（开机原因又没写清楚）永久关掉自动加载：最坏只少一次开机自动加载；而真的崩溃循环，最迟在第二次崩溃后停下。

## 现有固件的离线核对

`tools/check-stock-builds.py` 对存档的原厂固件逐个回答「这台手机会装哪个包」，用的是真代码：把 `awdl-stack.sh` 当库加载，跑它自己的 `preflight_check`（`matching_packs`、`factory_driver_version`、`select_pack_by_abi`），调真的 `awdld modcheck`，读 `./gradlew stageKernelAssets` 生成的真实 `pack-*.env` 与模块。每个固件准备的替身：

- `getprop`：平台 `canoe`、SoC `SM8850`、固件的机型；`uname -r`：固件的内核版本；
- `/proc/modules`：固件 `modules.load` 里的模块加上它的 Wi-Fi 模块；
- `modcheck` 读的参照模块：每个 vendor_dlkm / system_dlkm 模块一个小 ELF，里面正是固件模块导入的 CRC 与导出的名字（modcheck 读的那两张表）；
- 预检找的原厂模块：固件真实的 `qca_cld3_peach_v2.ko`、`wonder.ko`（有的话）、`mac80211.ko`；PCI 上一个 WCN7851。

```sh
cargo build --release -p opairdrop-awdl --bin awdld        # 宿主机上的 awdld
(cd android && ./gradlew stageKernelAssets)                 # 真实的 pack-*.env 与模块
tools/check-stock-builds.py --builds /path/to/stock-modules --markdown
```

**看不到的**：固件镜像里没有 `/proc/kallsyms`，所以离线时任何原厂模块都没导入、也没导出的符号只算「无法核对」，不会被判「缺失」；手机上完整的 kallsyms 仍可能因此拒绝（16.0.5.701 的 cnss2 Wonder 钩子就是这样），`provider_needed` 也只能按「有没有原厂 wonder.ko」判断。已加载的模块是按 `modules.load` 估的。也没有真的加载：结构体布局、kCFI、固件接口、内核 `insmod` 时的检查都看不到（手机上的 modcheck 同样看不到）。「开机自动加载」一列按没有手动安装记录算（只看 `devices.verified`）。

2026-12-16 对存档的全部 130 个固件（dash 与 mksh 跑出的结果逐字相同）汇总如下。每个固件都有包可装，选中的包都与原厂驱动同一个 qcacld 版本：

| 设备 | 型号 | 系统版本 | 内核 | 原厂 qcacld | 原厂 wonder | 选中的包 | 开机自动加载 | 固件数 |
|---|---|---|---|---|---|---|---|---|
| 一加 15 | CPH2745 / CPH2747 / CPH2749 / PLK110 | 16.0.0.208 ～ 16.0.5.703 | `6.12-android16-5` | 5.2.1.137C | 无 | `op15-kmi5`（本机包） | 手动装成功一次后 | 25 |
| 一加 15 | CPH2745 / CPH2747 / PLK110 | 16.0.7.201 ～ 16.0.10.502 | `6.12-android16-5` | 5.2.1.137C | 有 | `op15-kmi5`（本机包） | 手动装成功一次后 | 14 |
| 一加 15 | CPH2745 / CPH2747 | 16.0.10.601 | `6.12-android16-6` | 5.2.1.137C | 有 | `op15-kmi6`（本机包） | 手动装成功一次后 | 2 |
| 一加 15 | CPH2745 / CPH2747 / PLK110 | 17.0.0.102 ～ 17.0.2.301 | `6.12-android16-6` | 5.2.1.144V | 有 | `x9u-kmi6a17`（本机包） | 手动装成功一次后 | 10 |
| OPPO Find N6 | CPH2765 / PLP110 / PLP120 | 16.0.10.500 | `6.12-android16-5` | 5.2.1.144V | 有 | `canoe`（本机包） | 手动装成功一次后 | 3 |
| OPPO Find N6 | CPH2765 / PLP110 / PLP120 | 17.0.0.101 ～ 17.0.2.301 | `6.12-android16-6` | 5.2.1.144V | 有 | `x9u-kmi6a17`（本机包） | 手动装成功一次后 | 9 |
| 一加 15R | CPH2769 | 17.0.0.106 ～ 17.0.2.300 | `6.12-android16-6` | 5.2.1.144V | 有 | `x9u-kmi6a17`（兼容包） | 手动装成功一次后 | 3 |
| OPPO Find X9 Ultra | CPH2841 / PMA110 / PMA120 | 16.0.8.304 ～ 16.0.10.500 | `6.12-android16-6` | 5.2.1.144V | 有 | `x9u-kmi6`（本机包） | 手动装成功一次后 | 5 |
| OPPO Find X9 Ultra | CPH2841 / PMA110 / PMA120 | 17.0.0.101 ～ 17.0.2.300 | `6.12-android16-6` | 5.2.1.144V | 有 | `x9u-kmi6a17`（本机包） | 手动装成功一次后 | 11 |
| 一加 Pad 3 Pro | OPD2513 | 16.0.9.402 ～ 16.0.10.500 | `6.12-android16-6` | 5.2.1.144V | 有 | `x9u-kmi6`（本机包） | 手动装成功一次后 | 2 |
| 一加 Pad 3 Pro | OPD2513 | 17.0.0.105 ～ 17.0.2.300 | `6.12-android16-6` | 5.2.1.144V | 有 | `x9u-kmi6a17`（本机包） | 手动装成功一次后 | 3 |
| 一加 Pad 4 | OPD2514 | 16.0.7.220 ～ 16.0.10.501 | `6.12-android16-6` | 5.2.1.144V | 有 | `x9u-kmi6`（本机包） | 手动装成功一次后 | 4 |
| 一加 Pad 4 | OPD2514 | 17.0.0.101 ～ 17.0.1.200 | `6.12-android16-6` | 5.2.1.144V | 有 | `x9u-kmi6a17`（本机包） | 手动装成功一次后 | 2 |
| 一加 Ace 6T | PLR110 | 16.0.10.500 | `6.12-android16-5` | 5.2.1.144V | 有 | `canoe`（兼容包） | 手动装成功一次后 | 1 |
| 一加 Ace 6T | PLR110 | 17.0.0.101 ～ 17.0.2.300 | `6.12-android16-6` | 5.2.1.144V | 有 | `x9u-kmi6a17`（兼容包） | 手动装成功一次后 | 3 |
| 一加 15T | PLZ110 | 16.0.7.200 ～ 16.0.10.500 | `6.12-android16-5` | 5.2.1.144V | 有 | `canoe`（本机包） | 直接加载 | 5 |
| 一加 15T | PLZ110 | 16.0.5.701 ～ 16.0.5.703 | `6.12-android16-5` | 5.2.1.140W | 无 | `n6-kmi5`（本机包） | 手动装成功一次后 | 2 |
| 一加 15T | PLZ110 | 17.0.0.106 ～ 17.0.2.301 | `6.12-android16-6` | 5.2.1.144V | 有 | `x9u-kmi6a17`（本机包） | 手动装成功一次后 | 4 |
| 真我 GT8 Pro | RMX5200 / RMX5210 | 16.0.0.295 ～ 16.0.5.704 | `6.12-android16-5` | 5.2.1.137C | 无 | `op15-kmi5`（本机包） | 手动装成功一次后 | 8 |
| 真我 GT8 Pro | RMX5200 / RMX5210 | 16.0.7.205 ～ 16.0.9.402 | `6.12-android16-5` | 5.2.1.137C | 有 | `op15-kmi5`（本机包） | 手动装成功一次后 | 5 |
| 真我 GT8 Pro | RMX5200 / RMX5210 | 17.0.0.105 ～ 17.0.1.202 | `6.12-android16-6` | 5.2.1.144V | 有 | `x9u-kmi6a17`（本机包） | 手动装成功一次后 | 4 |
| 真我 GT8 Pro | RMX5210 | 16.0.9.404 | `6.12-android16-6` | 5.2.1.137C | 有 | `op15-kmi6`（本机包） | 手动装成功一次后 | 1 |
| 真我 Neo 8 | RMX8899 | 16.0.9.410 ～ 16.0.10.500 | `6.12-android16-5` | 5.2.1.144V | 有 | `canoe`（兼容包） | 手动装成功一次后 | 2 |
| 真我 Neo 8 | RMX8899 | 17.0.0.106 ～ 17.0.1.200 | `6.12-android16-6` | 5.2.1.144V | 有 | `x9u-kmi6a17`（兼容包） | 手动装成功一次后 | 2 |

- **与收集者自己的核对一致。** 存档目录自带的 `check-packs.sh`（另一套实现：Python 直接读 `abi.json.gz`）对同样 7 个包给出的结论，与本工具里每个固件、每个候选包的 modcheck 结论逐一相同：455 个（固件 × 内核匹配的包）组合里 171 个合用、284 个不合用，没有一处不同；它额外用原厂模块的导出 CRC 做的更严格的核对，在这 171 个合用组合里也没有发现不同。
- 一加 Pad 3 Pro / Pad 4 的 16.x 原厂驱动是 144V，`x9u-kmi6`（平板的内核源码树与 Find X9 Ultra 相同）写了平板机型，排在 140W 的 `pad-kmi6` 前；`pad-kmi6` 只留给 140W 的平板系统，存档里还没有这样的固件。**OPPO Pad 5 Pro 没有核对过**：拿不到它的固件；公开源码写的是 OPD2511，OPPO 规格页写的是 OPD2512，两个都写进了平板所在的包。
- 删掉 `op15-kmi6a17` 与 `pad-kmi6a17` 之前，带着它们对当时的 127 个固件跑过一遍：两个包一次都没被选中。
- 真我 GT8 Pro（RMX5200 / RMX5210）的 16.x 与一加 15 同一类（第 5 代内核 137C；RMX5210 的 16.0.9.404 是第 6 代 137C），按 CRC 与 `op15-kmi5` / `op15-kmi6` 对得上，这两个包与 `x9u-kmi6a17` 都写了这两个机型。
- **没测过的额外情况：平台名同为 `canoe` 的一加 15R（CPH2769）、一加 Ace 6T（PLR110）、真我 Neo 8（RMX8899）。** 它们多半是骁龙 8 Gen 5（SM8845），不是 SM8850（收集者没有核实），Wi-Fi 芯片与 ABI 类相同。挑包只看平台与内核，所以它们会拿到兼容包，上表就是结果；这与别的兼容包一样受 modcheck、「先手动装成功一次」和崩溃守卫的约束。没有写进任何包的 `match.model`；App 里芯片一行显示它们自己的 SoC，任何文字都不会把它们叫作 SM8850，上报的事件标题也写它们自己的 SoC。

## 没有合用包的手机：自动上报与离线核对

为了不再找机主要截图，没有合用包的 SM8850 手机会通过崩溃报告（GlitchTip）自己报上来（`crash/DeviceReport.java`）：

- **什么时候**：都不用人按安装——启动时 App 自己的候选检查就是空的（`no-pack`）；或者有候选，而 root 已经授权过、我们的驱动没在内核里、这个（ROM 版本号 + App 版本 + 随包的包）还没比对过时，启动后在后台以 root 跑一次 `survey`，没有一个候选的结论是 `ok`（`mismatch`）。比对过就记下，同一个组合不再跑；它的结论也用在首页「芯片」那一行（「不适配」），开关关着时也比对，只是不发。此外安装时预检 `rc=22`（没有合用的包）、`rc=21`（有候选但接口都对不上或无法确认）也报。只报 SM8850 与平台名是 `canoe` 的手机（后者包括多半是 SM8845 的一加 15R、Ace 6T、真我 Neo 8，事件标题写它们自己的 SoC）；没 root、另一个驱动操作在跑、要求重启的情况不报；
- **报什么**：不要 root 的基本字段（机型、ROM 版本号、Android 版本、`uname -r`、SoC 与平台、随包的包和本机候选）；Root 已经授权过时再加 `awdl-stack.sh survey` 的结果：Wi-Fi 的 PCI id、已加载的原厂 qca 模块、它的 qcacld 版本与 vermagic、原厂 `wonder.ko` 在不在、cnss2 是否导出 `cnss_set_vendor_wonder_priv_data`、每个包的比对结论（`modcheck --list` 列出所有对不上与缺失的符号），以及**接口表**；
- **接口表**：`awdld abidump --names pack-symbols.txt`，随包所有模块导入的每个符号，在手机已加载的原厂模块里是什么 CRC（或 `conflict`、`present`、`absent`、`unknown`）。约 665 个符号、19 KB，首行带版本、末行带行数与 CRC-32，截断或被改动一眼就能看出来；事件里按 8 KB 切成 `abi_table_1…N` 几个附加字段，不截断。没有 Root 时写 `abi_table=missing`，以后有了 Root 会再补一条完整的；
- **限流与隐私**：同一个（ROM 版本号 + App 版本 + 随包的包集合）最多一条基本、一条完整报告，只有服务器收下才记为已发；照旧受每天上限约束。设置里的「崩溃报告」关掉时什么都不采、不发。不带序列号、IMEI、MAC、SSID、账号、设备名、对端名、文件名，也不带运行日志；全部过 `Scrub`。归组按「机型 + KMI 代数 + 种类（no-pack / mismatch）」，ROM 版本号与内核是标签。

维护者拿到一条事件后，把 GlitchTip 里事件的 JSON 存下来，对仓库里所有包离线核对：

```sh
tools/abi-check.py event.json                    # 默认核对 kernel/packs 下的每个包
tools/abi-check.py --packs /path/to/packs event.json
GLITCHTIP_TOKEN=… tools/abi-check.py --fetch <事件 JSON 的 URL>
```

它按与 `awdld modcheck` 相同的规则给出每个包 `ok`、`fail`（列出每个 `differ <符号> want=… have=…` 和 `missing <符号>`）或 `noverdict`，最后一行 `fits: …`。表被截断或改动时直接拒绝（退出码 2），不给结论。新编的包放进 `--packs` 指向的目录就能先对着真实用户的系统验一遍，再决定发不发。

别的崩溃报告不带 `survey`；只有驱动没装起来的那几种（`driver-failed`、`driver-partial`、`driver-no-receipt`）带一份不含接口表的，为一次界面崩溃跑几秒 `su` 不值。

在自己手机上看同样的东西：`su -c 'BASE=/data/data/com.oshare.airdrop.sm8850/files/kernel sh $BASE/awdl-stack.sh survey'`（只读：不拿锁、不装卸模块、不碰 Wi-Fi）。导出的诊断包里也有这一节。

## 加一个新机型

前提：Wi-Fi 是 **WCN7851**（PCI `17cb:110e`，原厂驱动 `qca_cld3_peach_v2.ko`）。

1. 拉该机型的官方内核与模块源码（一加/OPPO/真我在 OnePlusOSS 的 `kernel_manifest` 下），确认原厂 qcacld 版本与手机上 `/vendor_dlkm`（或 `/vendor/lib/modules`）里的模块一致。
2. 把 `kernel/source/` 的改动三方合并进去。base 是 SM8750 原始树，theirs 是 SM8750 + overlay，ours 是新机型的树。原厂已有同样的 Google passthru 代码时，保留原厂版本。合并时要留意：
   - 固件差异，例如 GNG2.0 要求 vdev start 前已有 BSS peer、第 7 个 TDLS peer 会触发固件断言；
   - 原厂是否已带 wonder、provider、minstrel。
3. 编出 `qca_cld3_peach_v2.ko` 和 `wonder.ko`，然后做 ABI 核对：用 `tools/kernel/module_abi.py` 对比手机上原厂模块的 `__versions`。共有符号的 CRC 必须全部一致；新增的导入，要在原厂其他模块或 `abi.stg` 里找到相同的 CRC。拿不到原厂模块、但有那台机器的上报事件时，用 `tools/abi-check.py` 对它的接口表核对；都没有时，`awdld modcheck` 会在用户手机上做同样的核对，对不上就不装。
4. 处理并登记模块：
   1. `llvm-strip --strip-debug`；
   2. `gzip -9 -n`，放进 `kernel/packs/<id>/`；
   3. 把 gz 的 sha256 登记进 `kernel/PAYLOAD.sha256`。`tools/verify-payload.sh` 会拒绝未登记的包模块。
5. 写 `pack.json` 和 `README.md`。`match.model` 写这个包是为哪些机型编的，`driver_version` 写包里 qca 的 qcacld 版本（可选，但写了能让手机在同一档里先挑和原厂驱动同版本的包），`devices.verified` 只写真机测过的机型。写完跑一遍 `tools/check-stock-builds.py`，看存档的固件都选中了什么。README 要包含：设备与固件、源码基线、构建命令、ABI 核对结果、实机记录。
6. 实机验证以下各项：
   - 安装驱动；
   - 与 iPhone 互相发现；
   - 双向收发；
   - `stop` 后原厂 Wi-Fi 恢复；
   - 重启后开机自动加载。

## 包放在哪里：主仓库、独立仓库，还是运行时下载

这些 `.ko` 会以 root 身份进入内核。谁能替换它们，谁就拥有内核级的任意代码执行能力，所以分发方式优先考虑可审计：

- **默认：放在主仓库。** 每个包随 PR 审阅：
  - 字节登记在 `PAYLOAD.sha256`，有 CI 门禁；
  - 源码补丁和构建命令都在包目录里，可以复现；
  - APK 签名覆盖全部载荷。

  每个包约增加 6 MB（qca 占绝大部分），几个包以内不成问题。
- **社区或私有包：独立仓库，构建时合入。** 布局与 `kernel/packs` 相同，构建时用 `./gradlew -PextraDriverPacks=/path/to/packs[:/another]` 合进 APK。这样出的是自己签名的 APK，由构建者负责。包成熟后，以 PR 合入主仓库。
- **运行时按需下载（暂不做）。** 等包多到明显影响 APK 体积时再做：APK 只登记每个包的 sha256 和下载地址，下载后校验 hash，与 APK 里的登记不一致就拒绝加载。这样信任链仍然落在 APK 签名上，不需要额外的签名基础设施。

## 限制

- 驱动包解决的是"同一颗 WCN7851、不同 SoC 或内核"的问题。WCN7850（`kiwi_v2`，`17cb:1107`）等其他芯片，要先把 passthru/AWDL 改动移植到对应驱动，这不是加一个包能解决的。
- 匹配粒度是平台加内核 glob，机型只决定先后。兼容包靠 `modcheck` 把关，而 `modcheck` 只看导入符号的 CRC：结构体布局、kCFI、固件接口不在它眼里，所以兼容包是「可以试」，第一次手动安装就是实测，开机自动加载也要等它成功过一次（没实测过的本机包同样）。
- 同一机型、同一 KMI 代数下，系统版本不同也可能让厂商模块的接口变化：例如 15T 的 `PLZ110_16.0.5.701` 还没有原厂 Wonder，cnss2 里缺 `cnss_set_vendor_wonder_priv_data`。这类情况由脚本的预检兜住（`factory_wonder: replace` 的包要求系统里有原厂 `wonder.ko`，否则 rc=21 `system too old`），内核真的拒绝加载时，原因（`unknown symbol …`）会写进回执。
