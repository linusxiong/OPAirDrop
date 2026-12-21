# OPAirDrop 更新日志

## 1.0.7.2-sm8850（2026-12-21，只适用于 SM8850）

从 1.0.7.1-sm8850 起可以直接覆盖安装。这一版换了驱动：所有驱动包的 qca 和 wonder 都重新编过，还多了四个驱动包。实机只验证了一加 15T（PLZ110，ColorOS 16.0.10.500），其余的包按公开源码编译、和存档的原厂固件逐个核对过驱动要用的接口（名字和 CRC），没有在真机上测过。

**驱动（所有驱动包的 qca 和 wonder 都换了；实机只验证了一加 15T 的 16.0.10.500）**

- **停不下来的驱动不再拖垮手机**：驱动停止 AirDrop 链路时帧迟迟回不来、或者启动失败后自己清理不干净，以前可能内核崩溃，或在旧的现场上再建一个、之后再也卸不掉。现在驱动把现场保留下来，可以重试；App 这一侧按「本次开机驱动停不下来」处理：不删接口、不卸驱动，提示重启手机，手动停止时再让驱动重试一次。
- **唤醒一直失败（`EALREADY`）**：一次没收尾的会话之后，以后每次唤醒都会被拒，直到重启。驱动现在会在确认相关的 vdev 已删之后放掉那个标记。
- **16.0.5 及更早的一加 15、15T、真我 GT8 Pro**：这些系统的原厂 mac80211 没有速率控制算法，之前的驱动装不上（`Failed to select rate control algorithm`）。新驱动会改用由驱动定速率的方式注册，应当能装上，还没有实测。
- **不再改手机的 Wi-Fi 国家**：以前每次 AirDrop 链路开始和停止都把 Wi-Fi 国家设成 CN，美版设置下连在 6 GHz 上的 Wi-Fi 会被断开。现在国家已经允许 AirDrop 信道时保持不变（一加 15T 上看到驱动沿用了手机自己的国家码）。
- 从上游取来的停止加固；修了一处空指针。

**驱动包**

- **更多机型（都未实测）**：OPPO Find X9 Ultra（`x9u-kmi6`）；OPPO Find N6，以及 16.0.5.70x 老系统的一加 15T（`n6-kmi5`；Find N6 的 16.0.10.500 用 `canoe`）；OPPO Pad 5 Pro、一加 Pad 3 Pro、一加 Pad 4（`pad-kmi6`；原厂驱动是 144V 的平板 16.x 用 `x9u-kmi6`）；ColorOS / OxygenOS 17 上已知的全部 SM8850 机型（`x9u-kmi6a17`）；一加 15 的两个包也用于真我 GT8 Pro（RMX5200 / RMX5210）。哪个系统版本用哪个包，见 README 的机型表。
- 1.0.7.1 里的 `op15-kmi6a17` 删掉了：ColorOS / OxygenOS 17 的一加 15 改用 `x9u-kmi6a17`。正在用 `op15-kmi6a17` 的一加 15，下次安装时会先换回原厂驱动，再按现在的规则重新挑包。
- **没有专用包的 SM8850 机型也能试**：同一代内核的包都是候选，装之前逐个比对接口，对得上才装。
- **没有合用驱动的 SM8850 手机会上报它需要什么**（崩溃报告打开时），用来决定下一个适配谁。平台名同为 `canoe` 但不是 SM8850 的手机（一加 15R、Ace 6T、真我 Neo 8）按它们自己的芯片称呼。

**开机自动加载**

- 只直接加载在本机型上实测过的包；其余的要先在同一个内核和系统版本上手动装成功一次。
- 开机加载后手机没撑过 4 分钟就重启：跳过下一次开机的自动加载；连续两次（或系统记下是内核崩溃）就关掉这个开关，功能页写明原因。
- 开机原因只写了 `reboot`（ColorOS 就是这样）时，再看系统自己的关机记录：是有人要求的重启就不计数。这一点还没在 ColorOS 上实测。

**唤醒失败时自己恢复**

- 连续两次唤醒以同样的方式失败，App 会把驱动栈整个重启一次（每次开机最多一次；传输中、驱动停不下来之后、崩溃守卫生效时都不做）；还是不行才暂停自动唤醒，并上报第一次失败时的内核日志和驱动报告的失败阶段。
- 等不到驱动锁的唤醒不算失败；链路从任何途径恢复都会清掉失败计数。
- 重启驱动栈时帧还在固件里：重启推迟，链路照常睡着，下一次唤醒把它拉起来，也不占掉这次开机的那一次重启。唤醒时帧还在固件里不算「同样的失败两次」。
- 唤醒碰上停不下来的驱动，不再记作唤醒失败、不再叠一份「自动唤醒已暂停」的报告；不再自动唤醒，功能页提示重启手机。
- 驱动栈重启期间打开接收或发送页、重启又没成功时，会马上再唤醒一次。
- 唤醒里转去重装驱动的那种情况，也算进每次开机最多一次的重启，并受崩溃守卫约束。看护进程在接收开着、链路不见了时跑的那次安装也一样；它只重建链路，从不顺手换成新版驱动。
- 唤醒失败后「30 秒后再试」现在写明：到时候还需要隔空投送才会再试；失败计数在链路下一次起来时清掉。
- Wi-Fi 固件刚重启、Wi-Fi 还在重连时唤醒被拒，说成「Wi-Fi restarted, reconnecting」，不算「同样的失败两次」，不会为此重启驱动栈（实机上下一次重试都成功了）。驱动刚重新加载过（包括我们自己的停止和安装）时也一样不重启，说成「the Wi-Fi driver was reloaded」。
- 唤醒的那几行写出每一步花了多少毫秒（建链的每个阶段、tap 初始化、加入网络、守护进程、唤醒后的收尾），awdld 也写出它那几步，方便查唤醒变慢。
- awdld 自己发起的唤醒、休眠和唤醒后的收尾不再每次都匹配一遍驱动包，调 TCP 时也不再重复读写：每次少一半以上的进程启动。
- 更新 App 之后，还在跑的旧版守护进程（awdld）会在第一个安全的时机换成新版：链路睡着、没有传输时马上换，否则在下一次休眠时换。以前要等卸载再安装或者重启手机。诊断快照写明守护进程是不是当前版本，以及它是什么时候启动的。
- awdld 的状态行写出它跟着的主节点、主节点的 metric 和 counter、离主节点几跳、主节点多久前听到过、两秒内听到了几台设备，方便查身边有别的 AWDL 设备时发现慢的问题（见下面的「已知问题」）。
- 更新 App 后第一次启动时，脚本和守护进程不会在改写到一半时被运行：每个文件先写到临时文件，再整个换上去。
- 每次唤醒记下 Wi-Fi 当时的链路（几条、哪些在用、哪些停用，只有频率），写进唤醒那一行和诊断快照。
- 报告和诊断包多一行本次开机的 Wi-Fi 固件重启：几次、最近一次的时间（只有 ramdump 的文件名和时间，不带文件本身），以及证明重启的那几行内核日志和每次断言前 2 秒的建链日志（地址照常脱敏）。只列真正的固件重启（以断言 / SSR 行为准，正常停止、卸载驱动时也会出现的那几行不算）；重启已经滚出内核日志时，写一行说明。
- 随机化（本地管理）的 MAC 地址脱敏后一段都不留；只有全球唯一的地址留下厂商前缀。每个遮住的地址带一个短标记，只在同一份诊断包（或同一条报告）里通用，用来看出两行说的是同一个设备。
- 诊断包和报告的脱敏补上了驱动自己打了一半星号的 MAC（例如 `MAC:aa:bb:cc:**:**:dd`，原来露出 6 段中的 4 段）和紧跟在 `MAC:` 这类键后面的完整 MAC，都按上一条遮住；驱动「Connecting to <网络名> …」「SSID <网络名> auth type」两行里的 Wi-Fi 网络名也会去掉。
- 运行了很久的手机上，休眠、停止和唤醒失败不再反复读整段内核日志（一次就要 0.15 秒）：驱动自己报告停止结果时不再读，唤醒失败时只读一次。

**停止与 Wi-Fi**

- 驱动的停止失败之后，不再删接口、卸驱动（2026-12-16 那次 15T 内核崩溃就是这样来的）；帧还在固件里时只是「稍后再试」，不算失败。
- 驱动后来自己报告停止已经完成（例如别处触发了它的重试）时，下一次安装、休眠、唤醒会解除「本次开机停不下来」的标记并照常进行，功能页不再要求重启，自动安装也不再为这次开机放弃。
- 停止时还原的是你自己设的 Wi-Fi 开关，不是链路建立那一刻的旧状态；关掉又打开 Wi-Fi 之后再停止或重装驱动，Wi-Fi 不会再被我们关掉。读 Wi-Fi 开关只看写明开关的那一行，别的行里出现「disabled」不再被当成 Wi-Fi 关了。
- 传输中停止、休眠或安装碰上帧还在固件里时（这时不做停止），链路会重新加入 AirDrop 的网络并确认连上，才说「保持唤醒」；连不上就让链路睡下，下一次唤醒重建；安装这时也不说「已就绪」。

**Wi-Fi 国家码与 6 GHz**

- **设 Wi-Fi 国家码、打开 6 GHz 频段不在本 App 里**：这是手机 Wi-Fi 配置的事（Wi-Fi 配置文件和系统命令），不需要改驱动。从测试版覆盖安装时，测试版留下的这两项选择和文件会清掉；它在本次开机设过的国家码也清一次（只清它自己设的，而且只在系统现在还是那个国家码时；别人设的不动）。
- 功能页的「Wi-Fi 国家码」一行只读：写出当前的国家码，以及 AirDrop 用的 149 信道（5745 MHz）在这个国家码下能不能用；不能用时直说隔空投送无法工作——不管国家码是怎么设的。只在已经知道有 root 授权时才去读，打开功能页不会为此弹授权；没有 root 或读不到时写明读不到，不一直停在「正在读取」。自动上报的报告里不带国家码。
- Wi-Fi 多链路的 5 GHz 和 6 GHz 两条都在用时隔空投送目前唤醒不了：唤醒失败的说明、自动唤醒暂停的提示和报告会这样说，也不会为此重启驱动。隔空投送醒着时 Wi-Fi 可能退回一条链路、不用 6 GHz；唤醒那一行和诊断快照写出已连接但停用的 6 GHz 链路。
- 诊断快照多一行：隔空投送醒着、Wi-Fi 正在用的链路在 6 GHz 上时写明。只是诊断信息，页面上还不提示。

**从上游合入**

- `awdld`：ADDBA 唤醒帧在对端的时间窗里发；外发传输停住之后才重新放宽信道；对端在 6 GHz 上的时隙不再当成我们的 149 信道；两份对端时隙表在我们信道上的部分一致就算一致；只有对端发给我们的数据才算对端在信道上。
- 上传帧正好 64 KiB；第一次打开发送面板时等链路起来，不会一直空着；接收的文件并行落盘。
- Wi-Fi 关着、开着飞行模式时不再把 `wlan0` 拉起来；刚开的热点马上关掉时不再误弹「关掉 AirDrop 才能开热点」；Wi-Fi 7 多链路时按真正和 AirDrop 分时的那条链路判断。
- 诊断包带上 ColorOS 自己存的内核崩溃日志；锁屏时看护进程不再把手机当成已卸载；链路完好时不再重建；按名字找 wonder 无线设备。
- 新增西班牙语、阿拉伯语、法语、德语、俄语、印地语界面。

**修复**

- 接收落盘：并行处理时被中断、或某个文件出了严重错误，不再留下系统相册里看不见的半成品、不再漏记；零拷贝移动超时后不再把已经移好的文件截断。
- 接收落盘出严重错误时，不再删掉已经存进相册或下载目录的文件、零拷贝搬过去的文件；零拷贝的回答丢了时先核对目标文件的大小，不全就不当作已存好。

**已知问题**

- **身边有别的 AWDL 设备（别人的 iPhone、Mac、Apple TV 等）时，一开始可能很久才发现对方。** awdld 跟着最先听到的那台设备的时钟，它常常不是你要传的那台 Mac；只要它每两秒出现一次就一直跟着，直到下一次唤醒。2026-12-20 在一加 15T 上测 Mac→手机：Mac 同时看到 2～3 台别的 AirDrop 设备时，要 24～26 秒才发现手机，有一次一直没发现；没有或只有 1 台别的设备时 2～4 秒。手机→Mac 也有过 45 秒内没列出 Mac 的情况。这几次重试时都很快发现了对方。正在处理。
- **传输时 Wi-Fi 保持连接、和隔空投送共用射频，两个方向都慢**：2026-12-20 在一加 15T 上测，Mac→手机约 2 MB/s，手机→Mac 很慢或超时。Wi-Fi 连在和隔空投送冲突的 5 GHz 信道上时，≥50 MB 的文件 App 会在传输期间临时断开 Wi-Fi（功能页的「大文件独占 5G」，默认打开），不受这个影响；Wi-Fi 连在 6 GHz 上时 App 还不这样做，所以这时隔空投送很慢。正在处理。
- **Wi-Fi 以多链路（MLO）连接时，隔空投送启动偶尔会让 Wi-Fi 固件就地重启**：一加 15T 上两条链路（5 GHz + 6 GHz）、这一版的驱动，大约 20 次启动里出现过 1 次；一台一加 15（2.4 GHz + 5 GHz）的用户报告看起来是同一种情况。Wi-Fi 和隔空投送会在半分钟左右自己恢复；这一版让固件重启之后的下一次唤醒能成功，并把它记进诊断。原因还不清楚。
- **Mac→手机的速度不稳定**：开头的 BlockAck 握手第一次被拒、或者没建起来时，那一次就慢。2026-12-20 在一加 15T 上两次 200 MB：一次 19.9 MB/s，一次 7.6 MB/s。

## 1.0.7.1-sm8850（2026-12-16，只适用于 SM8850）

从 1.0.6.3-sm8850 起可以直接覆盖安装。这一版合并了上游 [cyan-lamp/OPAirDrop](https://github.com/cyan-lamp/OPAirDrop) 里对我们有用的 App 侧改动；驱动没有变。

- **修复连续两次传输之间抢信道**（上游 27dd448）：「大文件独占 5G」在一次传输结束后要等 2.5 秒才恢复 Wi-Fi，期间下一次传输开始就取消恢复，不会出现 Wi-Fi 刚连上又被断开、两边来回抢信道的情况；大文件传输中途手机自动连回冲突的 5G 时也能发现并处理。
- **开机自动加载后立即休眠**（上游 6a93886）：开机模块装好驱动后马上让 AirDrop 链路休眠，重启后还没解锁的那段时间不再一直占着无线唤醒锁耗电；解锁打开 App 时自动接管，驱动卡片显示「启动中」。
- **诊断更全**（上游 90af74c / 0e557d5 / 6f1612e / 7e3b34e）：导出的诊断包和崩溃报告里多了收包和 BA 计数、权限与 SELinux 状态、上次开机原因、模块依赖、开机模块日志。崩溃报告里的 Root 模块只记数量和有冲突的那几个，不带全部模块名。
- **App 内更新不推预发布版**：以后为单一机型发的测试版不会自动推给所有人。
- **界面**（上游 7b4da24）：选项以外的对话框点外面不会误关；更新进度条更清楚。

## 1.0.7-sm8850（2026-12-16，只适用于 SM8850）

从 1.0.6.3-sm8850 起可以直接覆盖安装。

- **崩溃报告带上足够查问题的现场**：以前报告里只有几行驱动、射频的状态日志，很多问题看不出原因。现在每份报告都带上出错前驱动、射频、开机这几个子系统的运行日志（最多 600 行；收发文件、对端名字所在的行是自由文本，脱敏规则抹不干净，所以不上传）；发送时再采一次现场，和「导出日志」的诊断包用同一套探测：设备与驱动状态快照、过滤后的内核日志、AirDrop 守护进程和看护脚本的日志、pstore、配置（未授权 root 时只带快照，没网时先不采）。原生崩溃、卡死这类进程已经没了的情况，从日志文件里取出事前半小时的同类行。
- **驱动运行时内核崩溃也会上报**：驱动出问题最坏是整机重启，那一刻什么都来不及报。现在重启后会读系统存下的上一次内核日志，如果是内核崩溃、而且当时我们的驱动在跑，就上报一份，附上崩溃点前后的内核日志（出错的函数、调用栈）。用 12 月 14 日那次真实的 `dp_rx_sg_create` 崩溃日志验证过。
- **报告压缩上传**：一份带现场的报告约 50 KB，压缩后上传只有几 KB。
- **报告脱敏更严**：共享存储里的文件路径一直抹到行尾（以前文件名里有撇号或括号时会漏出后半截），接收暂存目录、配置里的接收目录和名字、带空格的 Wi-Fi 名称、安装路径里的随机串都会抹掉。
- **报告更可靠**：上报线程出错不会再连累 App；没网时先不发、不采现场；启动后先发掉上次留下的报告（启动就崩的情况以前一直发不出去）；服务器不收压缩包时退回不压缩重发。
- **修复**：报告里的长日志以前会被先截掉结尾（脱敏前按开头截断），现在保留的是最后、最有用的那一段。

驱动安装的修复（由 Fable 5.2 审查发现，1.0.6.5 起就有）：

- **拆掉旧驱动后预检被拒，Wi-Fi 会停在关闭状态**：现在会把 Wi-Fi 重新打开。
- **候选驱动坏了反而可能被选中**：某个候选包的模块缺失或读不了，以前会被当成「判断不了」而选中，换驱动时才失败；现在直接排除。找不到原厂模块做比对时，才退回第一个候选。
- **一加 15 会被误判「有新驱动」**：开机自动加载选中的驱动包没告诉 App，App 会把正在正常运行的驱动拆掉重装一遍；现在按已加载驱动的指纹认出它是哪一个包。
- **读不到内核符号表时误加载 provider**：权限受限的临时 root 读不了 `/proc/kallsyms`，以前会在本来就有 Wonder 钩子的系统上加载 provider 而失败；现在改看有没有原厂 Wonder。
- **偶发失败不再「本次开机不再自动安装」**：只有系统、内核、机型不对，或者内核点名拒绝加载这类必然失败才这样处理；HAL 占着、内存碎片这类偶发失败只隔 10 分钟再试。驱动装好后清掉这个标记。
- **15T 的驱动包限定 PLZ110**：同一平台的其他手机（例如 OPPO 的 SM8850 机型）从 1.0.6.5 起不会再拿 15T 的驱动去试，会提示暂不支持。

## 1.0.6.5-sm8850（2026-12-16，只适用于 SM8850）

从 1.0.6.3-sm8850 升级可以直接覆盖安装（包名和签名都没变）。1.0.6.4-sm8850 只打了标签、没有单独发布，它的崩溃上报也包含在这一版里（见下一节）。

- **支持一加 15（PLK110 / CPH2745 / CPH2747 / CPH2749），未实机验证**：按一加公开的源码编了三份驱动，覆盖第 5 代内核（国行 16.0.7.207 ～ 16.0.10.502、海外 16.0.7.201 ～ 16.0.9.400）、第 6 代内核（海外 16.0.10.601）和 ColorOS 17（6.12.69，照上游改了一个 cfg80211 接口校验码）。维护者手上没有一加 15，装上之后的表现要等用户反馈。
- **装驱动前先比对接口**：驱动要用的每个内核接口，都先和手机上已加载的原厂模块逐个比对（`awdld modcheck`），对不上就在动 Wi-Fi 之前停下，提示「这个系统版本暂不支持」。以前要等原厂驱动卸掉、Wi-Fi 断开后，才被内核拒绝。同一台手机有几份候选驱动时，用对得上的那份。
- **驱动包按机型区分**：一加 15 和 15T 芯片一样，但原厂 Wi-Fi 模块不同，驱动不能混用。
- **老系统也能试**：15 / 15T 的 16.0.5.701 及更早系统，原厂还没有 Wonder 组件，以前会换驱动失败（rc=12）。现在照上游的做法，系统缺这个钩子时先加载一个约 100 行的 provider 模块补上它（未实测）；如果别的接口也对不上，就在安装前提示先升级系统（15T 实测可用的是 16.0.10.500），不会动 Wi-Fi。
- **内核代数不对时说清楚是哪一代**：例如「这个系统的内核（android16-6）还没有适配的驱动」。
- **装不上时显示内核给的原因**：例如 `unknown symbol cnss_set_vendor_wonder_priv_data in qca_cld3_peach_v2`，截图就能看出问题。
- **修复失败后反复重试**：自动安装在同一次开机里确定装不上（预检不过、内核拒绝加载）后，不再每次打开 App 都重试——每次重试都会让 Wi-Fi 断一下（有用户 36 分钟里被重试了 13 次）。重启手机、更新 App 或在功能页手动点「安装」会再试。
- **来自上游的两项检查**：有别的 Root 模块自带同名 Wi-Fi / wonder 驱动时拒绝安装（rc=24）；卸载原厂驱动被系统拒绝时明确提示是权限问题（rc=18）。
- **崩溃报告**：驱动装不上的系统（内核代数、系统版本对不上）也会上报一次（每 6 小时最多一次），用来决定下一步适配哪些版本；装不上的报告按内核给的原因分组。

## 1.0.6.4-sm8850（2026-12-16，只适用于 SM8850）

从 1.0.6.3-sm8850 升级可以直接覆盖安装（包名和签名都没变）。

- **崩溃与严重故障上报（GlitchTip）**：App 崩溃、卡死（ANR）、原生库崩溃（含 Rust panic 的原因和代码位置），以及驱动装不上、AWDL 连续唤醒失败被暂停、`awdld` 在链路还在时退出这几类严重故障，会自动发一份脱敏报告给维护者，方便定位问题。不发使用统计、会话、性能数据，不带任何设备或用户 ID（GlitchTip 会记下脱敏后的来源 IP，这是服务端行为，客户端关不掉）；附带的日志只取驱动、射频、开机这些子系统的状态行，并抹掉文件名、设备名、MAC、IP、Wi-Fi 名称。设置 → 崩溃报告可以关闭。实现是几百行自带代码，没有引入第三方 SDK。
- **崩溃也写进本地日志**：以前 App 崩溃只出现在 logcat 里，导出的诊断包里找不到；现在会写进运行日志。
- **正式版构建不再混淆类名**：R8 仍然裁剪和优化代码，但保留类名、方法名和行号，崩溃报告里的堆栈可以直接读。

## 1.0.6.3-sm8850（2026-12-15，只适用于 SM8850）

**这一版换了包名和签名，从 1.0.6.2-sm8850 及以前升级需要先卸载旧版**（步骤见 README「从旧版升级」）。

- **新包名 `com.oshare.airdrop.sm8850`、新的正式签名**：可以和上游原版装在同一台手机上，不会再互相覆盖、也不会装失败。但两者共用驱动与 `awdld`，**不能同时运行**，只留一个。
- **正式版构建**：开启 R8 混淆，不再是可调试（debuggable）的安装包。
- **迁移保护**：
  - 新版会清理旧包名留下的开机模块 `opairdrop_boot`（旧版卸载后它不会自清，会在每次开机继续装旧驱动）；
  - 首页检测到旧版 SM8850 还装着时，提示去卸载；
  - App 内更新只安装包名与自己相同的安装包。
- **开机模块**改名为 `opairdrop_sm8850_boot`，不再与上游原版的模块互相覆盖。
- **LSPosed 提示更清楚**：检测不到时说明要重新打开 App（作用域含系统框架时需重启手机）。
- 包含 1.0.6.2-sm8850 的全部改动（发往 Mac 偶尔 2 MB/s 的修复、控制中心面板修复、空闲让路 Wi-Fi 等）。

## 1.0.6.2-sm8850（2026-12-15，只适用于 SM8850）

**只适用于骁龙 8 至尊版 Gen 5（SM8850 / canoe）+ WCN7851 + 6.12-android16 内核，实测机型一加 15T。**

- **修复发往 Mac 偶尔只有约 2 MB/s**：传输开始时 `awdld` 会重新商量一次"打包发送"（A-MPDU 聚合），驱动里的自动修复紧跟着又来一次，两次互相打断后就再也恢复不了，几乎每帧都单独发。现在一次商量还没出结果时，自动修复会等着；对方拒绝时按 2 → 4 → 8 → 10 秒退避重试。日志里能看到每次商量的真实结果（`OPAIRSHAREBARESULT`）。
- **修复 1.0.6.1 的槽位回退**：走快速路径的传输不会再被当成"空闲"先挤掉驱动槽位。
- **发视频更省 CPU**：一个数据块要能省下 4% 以上才算"可压缩"，视频这类压不动的内容试几块就直接原样发送，传输格式不变。
- **没人发文件时自动让路给 Wi-Fi**：接收开着、亮屏，但 60 秒没有隔空投送请求，且家里 Wi-Fi 正和 AirDrop 分时共用无线电时，AirDrop 主动休眠 2 分钟。解锁、打开 App、动接收开关会立刻恢复。功能页可以关闭。
- **诊断**：`awdld` 状态行新增接收丢包、乱序、重传计数和发送循环负载；驱动新增发送路径分布统计（`opairshare_dp_tx_hist`）。批量收包（用户态 GRO）的代码已经就位，默认关闭。
- **修复控制中心展开面板选了不生效**：在磁贴的详细面板里选「所有人 / 接收关闭」，App 正被 ColorOS 后台冻结时，指令会被系统扣住；等 App 因别的事解冻，积压的旧指令才送到，还会把你后来的操作改回去。现在面板直接绑定 App 里的服务送指令，系统会立刻解冻 App；兜底的广播带时间戳，超过 5 秒的旧指令一律丢弃。
- **首页「环境」显示芯片**：直接显示本机 SoC（例如 `SM8850 · canoe`），以及随包驱动是否适用。
- **关于页**：原开发作者保持不变，新增「维护」一栏（SM8850 分支维护者）。
- **问题反馈改到 GitHub Issues**：设置页的「加入群聊」换成「问题反馈」，直接打开本仓库的 Issues。
- **构建**：缺少原生库时直接构建失败，不会再打出一打开就闪退的安装包。
- 实测（Mac 没连家用 Wi-Fi）：Mac → 15T 1 GB 随机数据 15.7 秒，平均 60 MB/s，中途锁屏不掉速；15T → Mac 约 68–81 MB/s；打开接收后 3–5 秒被 Mac 发现。

## 1.0.6.1-sm8850（2026-12-15，本分支首个版本，只适用于 SM8850）

**只适用于骁龙 8 至尊版 Gen 5（SM8850 / canoe）+ WCN7851 + 6.12-android16 内核，实测机型一加 15T。** SM8750 请用上游原版。

- **支持一加 15T**：随包带 SM8850 驱动（以原厂 `5.2.1.144V` 为基础移植）。原厂已自带的 Google Wonder 栈直接复用，只替换 qca 和 wonder 两个模块。
- **接收不再卡顿**：`awdld` 的收包缓冲从 4 KB 加到 16 KB（之前 iPhone 发来的大帧被截断，接收只有 0.1–0.4 MB/s）；`awdld` 不再每秒卡一下。
- **苹果设备连着家用 Wi-Fi 时接收更快**：对方要离开 AirDrop 信道之前先"关小水龙头"（TCP 零窗口），回来再打开，避免它每轮都超时重来。实测 Mac → 15T 从约 7 MB/s 提到约 26 MB/s。
- **正在传文件的设备优先拿到驱动槽位**：附近苹果设备多的时候，iPhone 不再因为抢不到槽位而只有几十 KB/s。
- **驱动更稳**：修掉一处会导致整机重启的接收崩溃，Wi-Fi 7 多链路下也能正确识别信道。
- **体验**：打开接收时如果驱动还没装，会自动安装，并在首页显示进度。
- **更新**：App 内更新只检查本分支的发布页，并且只下载文件名带 `sm8850` 的安装包。
- 实测（Mac 没连家用 Wi-Fi）：Mac → 15T 1 GB 平均约 60 MB/s，15T → Mac 约 72–76 MB/s。

## 1.0.6（2026-12-15）

### 内核驱动与纯驱动无线共存
- **根治 `opairshare_aux_stop()` 释放 `rtnl_lock` 死锁与 `wonder.ko` 全面加固**：修复 `qca_cld3_peach_v2.ko` 在持 `rtnl_lock` 期间误调 `rtnl_unlock()`/`rtnl_lock()` 导致与 `cfg80211`/`iw dev wonder0 del` 交错死锁（根治 Wi-Fi 断流与扫描卡死）；重编 `wonder.ko` 收敛 `wonder_configure_filter()` 支持掩码消除 `dmesg` 刷屏，并同步补齐 `wondertap_ops_rwsem` 读写锁、`wonder_top_filter_policy` netlink 策略、`dev_get_by_name()` 判空 + `strscpy()`、`rcu_read_lock()` 与 `skb` 判空保护。
- **纯驱动层 4G/5G 蜂窝共存升级**：修复 `WMI_PDEV_PARAM_MWSCOEX_4G_ALLOW_QUICK_FTDM` 极性反转（传输活跃期置 `0` 禁用 4G 快速 FTDM、空闲恢复 `1`），默认启用 `passthru_coex_modem_mode=2`，并在 `wma_mgmt.c` 屏蔽 `QDF_PASSTHRU_MODE` 虚拟 BSSID 误报 `STA kickout`；彻底移除应用层断数据依赖，保持移动数据开启即可满速接收。
- **开机自启老版本自动迁移与加急调度修复**：`BootModuleManager` 在覆盖升级或启动时自动将老版本（`1.0.4` 及以前）残留的 `mode=job` 迁移为零挂载开机模块 `opairdrop_boot` 并接管开机状态；兜底 `BootDriverJob` 升级为 `setExpedited(true)` 加急调度（失败回退 `PRIORITY_HIGH`），解决 ColorOS 16 / Android 16 开机延后 1–2 分钟挂载驱动的问题；`tools/awdl-stack.sh` 修正 `guard` 启动顺序并重定向 `stdin`，`choose_radio()` 在 `wifi_before=0` 时不再白等 20 秒 Wi-Fi 状态超时。

### 全量批量零拷贝落盘、收发并发与交互优化
- **消除接收 100% 落盘卡顿**：`Publish.save()` 重构为 `tryBatchFastMove()` 三阶段批量同卷原子 `mv` 零拷贝落盘（取消 16 MiB 下限，任意大小与实况合成图全部走零拷贝，每 64 个文件合并为 1 次 `su` 调用，还原精确属主/权限/SELinux 标签后提交 `IS_PENDING=0`，异常无缝回退 512 KiB 流式拷贝；实机 9.36 GB 单文件约 102 ms 落盘）；保持流体云「n 个文件 · …」文案自然过渡至完成卡；debug 留副本 `keepStaged()` 增加 50 MiB 上限避免大文件二次拷贝。
- **后台接收时发送面板保活与页面回弹修复**：修复后台正在接收文件时打开发送面板导致在线对端被误清理的问题（`SendActivity` / `RadioSession`）；修复功能页卡片无法垂直滑动及一屏内从可点击行起拖无法触发纵向橡皮筋回弹的问题（`BounceScrollView`）。

### 诊断导出与兼容性
- **脱敏诊断包并行提速与内核崩溃留证**：`DiagSanitizer` / `DiagBundle` 升级并行脱敏与快速打包（10+ MB 多日日志约 1–2 秒导出完成），`dmesg` 过滤补充 `WARNING:` / `BUG:` / `Oops` / `Call trace:` / `hung_task` / `soft lockup` / 模块格式与符号不匹配等关键内核现场；`OshareIdentity` 统一改用 `Su.suBinary()` 兼容非标准 `PATH` 临时 Root。

## 1.0.5（2026-12-14）

### 内核驱动、唤醒与无线稳定性
- **根治 RX 热路径 `qcom_rx_wakelock` 异常唤醒**：移除 `dp_rx_packet_cbk_passthru()` 中冗余的逐包 `cds_host_diag_log_work()` 与 `qcom_rx_wakelock` 持锁（`wlan_passthrough` 已在 `wonder0` 存活期全程持锁），消除百万级热路径 PM 锁争用与耗电（实机 >4.6 GiB 接收期间 `qcom_rx_wakelock` 计数归零，息屏 10 秒后唤醒锁完整归零释放）。
- **修复 RX BA `rc=16` 竞态与长开机碎片化装驱动失败**：拦截 PASSTHRU AWDL RX ADDBA/DELBA 帧避免 `dp_rx_tid.ba_status` 竞态；`mac80211.ko` 将 `local->cvars` 由 `kcalloc()` 改为 `kvcalloc()`/`kvfree()`（允许回退 `vmalloc`），消除长开机内存碎片化导致的 `wonder.ko` 注册 `-ENOMEM`（`rc=16`）；`wonder` 修正 `configure_filter` 掩码；`awdl-stack.sh` 在拆除 `wonder0` 前先优雅退出 IBSS。
- **双 LMAC RXDMA 恢复与保守 5G 失明自愈守卫**：驱动在 `opairshare_aux_stop()` 恢复后无条件重建双 LMAC 常规 STA RXDMA 环并补齐 `powersave` 恢复；新增低开销保守 `heal-5g` 留证自愈守卫与 `5g-blind.log` 诊断采集。
- **后台接收多核与 cgroup 保护**：`awdld` 升级 `RX_DRAIN=48`、立即排空 `awdltun0` ACK、传输期自动将接收进程提权至 `top-app` 与根 `blkio` 并在唤醒后重设 `rps_cpus=fe`，切后台接收稳定保持 **65–67.5 MB/s**。

### 开机自动加载驱动与后台保活
- **零挂载点开机自动加载模块 + 三重硬件/内核安全校验**：新增 `BootModuleManager`，开启前强制校验处理器（`SM8750`/`sun`）+ 内核（`6.6.x-android15`）+ Wi-Fi 芯片（`WCN7851`）。检测到持久化 Root 管理器（Magisk / KernelSU / APatch）时自动部署零挂载点标准模块 `/data/adb/modules/opairdrop_boot/`（无任何分区挂载点，不干扰手动装卸，支持 OTA 换内核自动自禁、卸载 App 自动自清、覆盖升级自动增量同步载荷）；无管理器或临时 Root 自动降级为 `BootDriverJob` 广播兜底；修复休眠态误醒问题。
- **划掉任务卡片收发不断传**：`KeepAlive` 新增 `OplusAthenaAmManager.notifyAppKillReason`、`Process.killProcess` 与 `Process.killProcessGroup` 钩子，拦截 ColorOS 17 划卡触发的 `o-kill(40)` 软杀，传输途中划掉后台任务卡片不再中断传输。
- **发送面板秒级发现、取消即时销卡与流体云计数修复**：发送结束新增 15 秒暖窗并去重并发 recall（冷唤醒实测 **1.4 秒**显示对端）；`AwdlPower` 休眠态自动对账链路防空转；点击「取消接收」先降级前台再移除通知实现即时销卡零残留；修复传输中途关闭发送页导致流体云卡显示「0 个文件」的问题；`DriverSetup.unpack()` 报错补全文件名、异常类型与剩余空间。

### 多风格个性化与界面体验
- **三套界面风格与深度个性化**：设置页新增「个性化」，支持 **璃光 / COUI / Material 3** 三套界面风格、深浅色与颜色模式、悬浮/固定底栏切换、全局实时模糊、Material 3 动态取色与主题色板，以及跟随系统主题的适配桌面图标。
- **开屏与交互细节精修**：冷启动在窗口放大进场过程中即刻同步起绘双环；重构功能页「驱动」「传输与设备」与关于页「开源项目」合并卡片，重排开源许可阅读页；统一全页圆角箭头、行内垂直居中与弹窗/行按压圆角高亮。

## 1.0.4（2026-12-13）

### 吞吐与无线稳定性
- **HE80 256 帧聚合与零拷贝批量直投**：Wi-Fi 6 对端升级 256 帧 TX BA 与高优先级批量零拷贝发送路径（11ac 老机型自动保持 VHT80 + 64 帧兼容），实机稳态 **L3 69.8 MB/s / 纯 TCP 66.3 MB/s**，零丢包零重传。
- **窄频 5G Wi-Fi（20 MHz）接收提速**：恢复窄频 5G 冲突检测并默认开启「大文件临时断开 5G Wi-Fi」，收到 ≥50 MiB 文件请求即提前避让并重同步信道，20 MHz 5G Wi-Fi 环境下接收大文件稳态达 **68–71 MB/s**，传完自动重连。
- **根治接收期 6–20 MB/s 周期锯齿**：收发大文件期间自动暂停高频 BLE 刷新并将 BLE 广播降档至低功耗模式，驱动层补齐 ADDBA 去重与旧 REO 状态清理，8.7 GiB 连续接收恢复 **70–80.8 MB/s** 满速稳态。

### 界面材质、多语言与交互
- **全应用 5 语种适配**：支持 **简体中文、繁體中文、English（默认兜底）、日本語、한국어**，自动跟随系统语言并支持 Android 13+ 单应用语言切换，覆盖全部页面、通知、流体云、磁贴与系统级仲裁浮窗。
- **流体云进度条零延迟实时绘制**：移除系统流体云进度条 5 秒缓动动画并为应用豁免通知限频，刷新率提至 `20 Hz`、精度提升至千分位，进度条紧贴实时传输推进。
- **ColorOS 17 原生材质与动效统一**：
  - 关于页、开源许可页、发送面板返回按钮、系统级仲裁浮窗、应用内浮窗及卡片按钮全面采用 ColorOS 17 原生模糊、边光/内阴影与按压形变弹簧动效；
  - 底部导航栏采用原生描边与滑动跟手高亮；选项浮窗补齐橡胶跟手位移、胶囊追踪与跨项微震动；
  - 发送面板新增顶部透明 GPU 模糊层与双态上滑回弹（设备区柔性回弹、整面板高阻尼刚性上滑回弹）。
- **页面精简与新入口**：设置页「运行日志」一键导出脱敏诊断包，新增「群聊」入口；功能页精简「无线共存」「省电策略」「保存位置」单行文案。

### 包体瘦身、后台保活与可靠性
- **APK 体积直降 5.37 MB**：剥离 `mac80211.ko` 冗余调试符号（驱动压缩包体积从 5.93 MB 降至 0.56 MB），内核驱动同时完成多处无锁化、防卸载竞态与 16 槽位 TDLS 30 秒空闲 LRU 淘汰加固。
- **后台保活与唤醒体验优化**：`KeepAlive` 拦截非前台 `ReceiveService` 空闲停服并保护进程优先级；手动装驱动完成后自动按需休眠；进程重建时保留 5 秒 BLE 交接窗避免对端 iPhone 闪掉；修复冷启动「root 权限」偶发卡在「检测中」的问题。
- **全栈安全与诊断增强**：加固 `bplist` / `zip` 解码边界、JNI 异常清理、系统级广播调用方鉴权及脚本原子锁回滚；脱敏诊断包新增 `pstore` 上次崩溃日志采集，优化硬件预检防误判与应用内中文失败提示。

## 1.0.3（2026-12-12）

- **接收端剩余存储空间预检（对齐一加互传口径）**：在 `crates/ffi/src/serve.rs` 的 `Store::upload()` 拿到对端总大小（`TotalBytes` / `/Ask` 全量大小 / `Content-Length`）后、落盘写首字节前通过 `statvfs` 检查目标分区可用空间（`available < total`），空间不足时立即中止 `/Upload` 并由 `Explains.readable()` 弹出「隔空投送失败」流体云卡（附原因「本机存储空间不足，无法接收」）。
- **ColorOS 17 控制中心 2×1 / 2×2 磁贴副标题实时 `mm:ss` 倒计时**：新增 `TileUiHook`（复用 `FluidModule` 的 `com.android.systemui` 作用域，无需额外勾选），Hook `OplusQSHighlightTileViewLabelTextHandler.handleSpecialCases*` 放行 `AirdropTile` 的 `secondaryLabel`，并 Hook `OplusQSResizeableTileViewTwoXOne/TwoXTwo.updateLabelDescText*` 对跳秒中的 `mm:ss` 改用 `TextSwitcher.setCurrentText()` 原地更新 + `tnum` 等宽数字，消除整串闪烁；`AirdropTile` 仅在控制中心展开时按秒刷新，收起即停。
- **驱动 `link_up` 遇到 `EINVAL` 自动全量重绑**：`tools/awdl-stack.sh` 在 `ip link set wonder0 up` 报 `EINVAL` 时触发完整重绑恢复。
- **应用层无线共存精细化（`RadioSession`、`SendActivity`、`Listener`、`CoexArbiter`、`HotspotState`、`FeaturePage`）**：
  - 发送端开启「异频 5G 传输期独占射频」后，由点击设备即断网改为对端同意 `/Ask`、真正进入 `/Upload`（`Native.Progress.SENDING`）再断网，拒绝/超时零断网；
  - 收发两端新增 **10 MiB** 门限，`< 10 MiB` 小文件直接走驱动层 MCC 共存不触发 2–4 秒 Wi-Fi 断网重连；
  - 接收端在字节收完 `meter.close()` 后即提前释放传输期独占，早 1–3 秒恢复 Wi-Fi（不等 `Publish.run()` 搬运与实况封装）；
  - `HotspotState` 广播回调中的 `CoexArbiter.isHotspotHardConflict()` 全部异步化至 `CoexArbiter.IO`，消除主线程同步 `su -c iw dev` 阻塞；`RadioSession.isDown()` 优先无 root 直读 `/sys/class/net/wlan0/flags` 并清理残留死代码 `pollShareSettled()`。
- **AWDL 睡眠唤醒与 BLE 省电策略升级（`AwdlPower`、`BleWakeScanner`、`Peers`、`FeaturePage`）**：
  - `AwdlPower` 新增 `BluetoothAdapter.ACTION_STATE_CHANGED` 监听，关蓝牙再重开蓝牙后自动恢复 BLE 硬件过滤省电待机并补发广播；
  - `BleWakeScanner` 新增 **RSSI ≥ -78 dBm** 近距离门限（减少公共场所远距陌生 Apple 设备误唤醒）与 **15 秒低延迟分段降档**（亮屏/开接收/重开蓝牙前 15 秒 `SCAN_MODE_LOW_LATENCY`，之后自动降回 `SCAN_MODE_BALANCED`）；
  - 活跃传输与打开发送页期间自动暂停 BLE 扫描；收完文件后将剩余唤醒窗收敛至 15 秒；BLE 待机到期改用 300 ms 快睡；唤醒时与 `awdl-stack.sh wake` 并行拉起 BLE 广播；发送页空列表 mDNS 查询 10 秒后由 300 ms 自动退避至 1000 ms；省电策略文案统一改为「Apple 设备」。
- **临时 Root `su` 路径自动探测与诊断增强（`Su`、`DriverSetup`、`RootInfo`、`Diagnostics`）**：`Su.suBinary()` 在默认 `PATH` 找不到 `su` 时自动探测常见临时 root / KSU / APatch / Magisk 绝对路径；`Diagnostics` 改走 `Su.sh()` 并在无 root 时显式输出失败明细。
- **驱动板块全面加固（临时 Root / 软重启 / 安装前预检 / 失败干净回滚，`awdl-stack.sh`、`DriverSetup`、`BootDriverJob`、`StackState`）**：
  - 临时 Root 兼容：`DriverSetup` 在装驱动前重置 `su` 缓存并在非零退出且无脚本输出时显式提示「Root 授权未通过或已失效」；`awdl-stack.sh` 新增 `insmod_safe()` 在 SELinux 拒绝私有目录加载时自动暂存 `/data/local/tmp/opairdrop-ko/` 重试并清理；
  - 软重启适配：`BootDriverJob` 校验 `awdltun0` 存活状态（`boot_id` 不变但隧道已死时自动走短路径重建），`cmd_boot` 短路径补齐 `ensure_tun_route`，`waitForWlan0()` 兼容收紧 `/sys` 权限的 ROM；
  - 预检与干净后撤：动 Wi-Fi / `rmmod` 前校验 `.ko` 完整性（`rc=20`）、GKI KMI `vermagic` 兼容性（`rc=21`）以及硬件平台 `sun` + WCN7851 PCI ID `17cb:110e`（`rc=22`），并动态定位原厂模块路径；`restore_drivers()` 改为 best-effort 回滚确保必定恢复 HAL 与 Wi-Fi；`wifi_wait`/`load_stack` 失败补齐 Wi-Fi 恢复与 `guard`/锁清理，`cmd_guard` 自动清理死 PID 残留的 `boot-running` 并在检测到 App 卸载时主动停 `awdld` 退出；脚本 5 个 root 入口固定输出 `STACK_SCRIPT_BEGIN` 供 `DriverSetup` 精准判定 Root 失败。
- **实时诊断日志与电源状态机重构（`DriverSetup`、`FeaturePage`、`Diagnostics`、`Log`、`AwdlPower`）**：
  - `DriverSetup` 逐行实时落盘驱动脚本输出（保留每步真实时间戳），`dump_radio_snapshot()` 补充 `DIAG_STA`（STA 频段/速率/标准/MLO），导出诊断快照自动附带过滤后的最近 20 行驱动 `dmesg`；日志默认保持 `debug` 且不做单日体积封顶（保留最近 7 天自动清理）。
  - `AwdlPower` 收敛为单锁 `State` 枚举状态机（`AWAKE / SLEEPING_OUT / SLEEPING / WAKING`）并剥离 `needAwake()` 的 `BleWakeScanner.sync()` 副作用，消除多线程竞态；冷启动 `install()` 按 `awdltun0` 与驱动就绪态自动对齐 `SLEEPING`/`AWAKE` 并异步裁决，修复进程重启后内存态停留在 `AWAKE` 导致开个人热点误弹仲裁窗的问题；`HotspotState` 反向仲裁判据收敛为真实业务活跃态（接收运行/开关、活跃收发、发送面板打开），不再把休眠防抖尾巴误判为活跃。
- **`awdld` 零 `su` 休眠/唤醒控制通道与内核脚本去重（`awdld.rs`、`awdl-stack.sh`、`DriverSetup`、`tools/kernel/`）**：
  - `awdld` 复用 `--ctl` `inotify` 监听 `files/power-req`（`sleep <seq>` / `wake <seq>`）并回写 `files/power-state`，在进程内完成接口拆建（`sleep-iface` / `wake-iface` / `post-wake`）与纯阻塞休眠 `poll([ctl_fd], -1)`，免去每次亮息屏/BLE 唤醒 fork `su`（守护未运行时自动回退 `su`），实测休眠 `~489 ms`、唤醒 `~1.39 s`。
  - 合并 3 份重复 `wondertap.h` 与 `tools/kernel/` 构建脚本为单一源头，`awdld.rs` 新增 CLI/控制协议单元测试。
- **修复接收 iPhone 实况照片播放无声（`QuickTimePcm`、`MotionPhoto`、`VideoMirror`）**：
  - 根因：iPhone 原生实况 `.MOV` 常带 QuickTime v2 `lpcm` 线性 PCM 音轨，Android `MediaExtractor` 将其报成 `application/octet-stream` 导致重封装与前置翻转均丢弃音轨。
  - 新增 `QuickTimePcm` 纯字节解析 `lpcm`/`sowt`/`twos`/`in24`/`in32`/`fl32`/`raw ` 并经 `MediaCodec` 编码为 AAC-LC（128 kbps）混流进 MP4（原生 AAC 仍零重编码直通），同时覆盖后置重封装与前置翻转链路并补齐单元测试（含真实 `apple.mov` 样本）。
- **工程结构整理与线程池统一（`AppExecutors`、`PeerProber`、`OshareIdentity`、`SendIntents`、`tools/dev/`）**：
  - 新增 `AppExecutors` 统一命名 daemon 线程池，收拢 14 个类中的 25 处零散 `new Thread(...)`；从 `Peers.java` 拆出 `PeerProber` 与 `PortProbe.warm()`（减 670 行），从 `SendActivity.java` 拆出 `OshareIdentity` 与 `SendIntents`（减 ~250 行）。
  - 归档开发/抓包脚本至 `tools/dev/`，删除不参与编译的 `kernel/source/driver/legacy/`，精简 `DriverSetup` 重复解析逻辑并补充 `DriverSetupTest` / `AwdlPowerTest` / `QuickTimePcmTest`（Android 单元测试增至 120 项）。
- **控制中心磁贴展开面板与移除常驻通知（`TileUiHook`、`AirdropTile`、`ReceiveModeReceiver`、`ReceiveService`、`AwdlPower`、`StackKeeper`）**：
  - 控制中心「隔空投送」磁贴支持展开切换接收模式（接收关闭 / 所有人 10 分钟），行内字号字重（`15sp` / `13sp` 常规）、配色（`#E6FFFFFF` / `#8AFFFFFF`）、分隔线（`0.33dp` / `#33FFFFFF`）及右侧 `24dp` 单选圆环（选中 `#FF1A8CFF` 实心圆 + `6dp` 白芯、未选中 `9.2dp` 半径 / `1.3dp` 描边 `#4DFFFFFF`）完全对齐一加互传原生 `layout_oshare_inline_view` 规格，并与首页实时同步；
  - 移除接收服务常驻通知，保持通知栏清爽（邀请、传输进度与结果流体云/通知不受影响）；
  - 功能页新增「通知管理 → 流体云自动关闭」开关（默认关闭），开启后发送/接收完成卡弹出 5 秒自动销卡，手动关闭或覆写时自动取消旧定时器。
- **首页图标重绘与发送面板交互精修（`IconView`、`HomePage`、`SendActivity`、`SendPanel`、`SendViews`、`GlassDialog`）**：
  - 重绘首页 11 枚矢量图标，优化首页与发送面板文案、返回按钮左对齐与分隔线；
  - 移除发送面板窗口级 `FLAG_DIM_BEHIND` 全屏压暗，改为仅在毛玻璃内部叠加 35% 自适应罩层（浅色 `0x59F2F3F5` 灰白亮罩、深色 `0x59000000` 黑色暗罩），同步增强「本设备：…」文字对比度；删除文件数量/大小副标题行，选择已删/失效文件时弹出「无效文件，请重新选择」Toast 并自动关闭；
  - 浅色模式发送面板顶缘升级为双层边界（外侧 `0.75 dp` 暗描边 + 内侧 `1.0 dp` 白高光，沿顶角淡出）并配单次高斯柔化外阴影（`EdgeShadow`，`clipOutPath` 挖空内部无多层色带）；返回按钮新增跟随 `BevelCircle` 上下光效淡化的单层柔护外阴影（`BevelHalo`），深色模式保持不变；设备列表区域顶部与分隔线视觉间距增至 2 倍（`ScrollView` 顶部留白 `8 dp`，总视觉间距由 `8 dp` 增至 `16 dp`）。
- **发送面板防闪烁根治与 AWDL 睡眠唤醒全链路提速（`LivenessState`、`PeerProber`、`Peers`、`SendActivity`、`AwdlPower`、`SendSession`、`Announcer`、`Listener`、`awdl-stack.sh`）**：
  - 针对 iOS 接收端 ~20 s 硬换班机制，将二次 BLE 补敲由依赖探测回调改为独立 **480 ms** 定时器并将事件冷却降至 **350 ms**，`VERIFY_WINDOW_MS` 压回 **1,500 ms**（锁屏/离场不可达 2 次 ~1.0 s 快退），实测连续换班 **233–234 ms 无感唤醒、0 闪烁**；
  - 修复关闭 Wi-Fi 时的休眠/唤醒异常及息屏时发送面板未释放导致的 AWDL 不休眠；
  - `awdl-stack.sh` 唤醒热路径跳过 `settings get`（省 ~300–500 ms）与 `wait_sta` 并异步化 `post-wake` 杂项；`Peers` 增加刚切上 `awdltun0` 前 2 秒 `deaf` 冷同步保护；`AwdlPower` 增加亮屏/解锁 **8 秒预热唤醒** 与关闭发送面板 **5 秒 BLE 扫描交接窗口**（消除关面板瞬间先睡发撤回再被对端敲醒导致的 iPhone 侧闪掉）。
- **一键导出脱敏诊断包与运行日志压缩导出（`DiagSanitizer`、`DiagBundle`、`Diagnostics`、`SettingsPage`、`.github/ISSUE_TEMPLATE/bug_report.md`）**：
  - 新增 `DiagSanitizer` 与 `DiagBundle`，在设置页「日志与诊断包」提供**一键导出脱敏诊断包**（`opairdrop-diag-YYYYMMDD-HHmmss.zip`），单次 Root 探测打包脱敏环境快照（含硬件平台/PCI ID/`lsmod`/`passthru_*`/`stack-state`/路由）、过滤后内核 `dmesg.log`、`daemon/` 守护日志（`awdld.log`/`guard.log` 及可选 `hans.log`/`netfix.log`）、脱敏 `settings.conf` 与全部留存运行日志（纯 `.log` 后缀，杜绝 `.log.txt` 双重后缀），无 Root 时仍优雅降级完成导出。
  - 「导出日志」升级为单包 ZIP 压缩导出（`opairdrop-logs-YYYYMMDD-HHmmss.zip`，保留多日纯 `.log` 原始日志），与脱敏诊断包共用毛玻璃完成弹窗并支持「立即分享」；单日志导出 `MediaStore` MIME 修正为 `application/octet-stream` 防止系统追加 `.txt`。
  - 补充 GitHub Bug Report Issue 模板与 `DiagBundleTest` 单元测试（Android 单元测试增至 125 项）。
- **复核加固：诊断隐私、驱动栈互斥与唤醒退避（`awdl-stack.sh`、`DriverSetup`、`AwdlPower`、`Diagnostics`、`DiagSanitizer`、`ReceiveModeReceiver`）**：
  - `DIAG_STA` 只取连接状态、频率、Wi-Fi 标准、RSSI、速率和是否 MLO，不再把 SSID、BSSID、MAC、IP 写进日志；「复制诊断」整段经过 `DiagSanitizer`，并补上 `connected to "<SSID>"` 与 config key（`"<SSID>"wpa2-psk`）两种写法的脱敏（用本机真实 `cmd wifi status` 输出验证无残留）。
  - `ReceiveModeReceiver` 要求发送方持有 `STATUS_BAR_SERVICE`（只有 SystemUI 有），其他 App 不能再用一条广播把接收打开成「所有人」。
  - `awdl-stack.sh` 新增驱动栈互斥锁：boot / stop / sleep / wake 以及 `awdld` 调用的 sleep-iface / wake-iface 同一时刻只跑一个，拿不到锁以 `rc=23`（`STACK_BUSY`）退出、不写回执；guard 在锁被占用时不再 revive；`link_up` 每个失败出口写明原因。`awdld` 已应答的 power-req 超时后不再回退 `su`，序号以 `power-req` / `power-state` 里已有的值为下限。`awdld` 的 sleep-iface 失败（如被锁拒绝）后，下一次 sleep 请求会重做 sleep-iface，不再直接回「sleeping」而让 wonder0 一直开着。
  - `AwdlPower` 唤醒连续失败按 30 秒、2 分钟退避，第 3 次后暂停自动唤醒，直到手动打开接收、打开发送页或重装驱动；`su` 回退的 wake/sleep 逐行写入日志。
- **修复接收期 BA 误重协商、老机型 TX TID 5 掉聚合与接收期发送面板掉设备（`qca_cld3_peach_v2.ko.gz`、`dp_tx.c`、`awdl-stack.sh`、`awdld.rs`、`PeerProber.java`）**：
  - **消除接收期 TCP ACK 误触发 TX BA 重协商（`dp_tx.c`）**：接收文件期间回传的 ~100 B 稀疏 TCP ACK 天然为单帧 PPDU，此前会每 10 秒触发 `opairshare_dp_u_unaggr_streak >= 64` 执行 `DELBA + 10ms + ADDBA`（83 秒内触发 11 次）拖慢接收。现仅对 `tx_len >= 1024` 载荷帧计入未聚合连击，实测 iPhone XS Max → 一加 13 接收稳定 **53.3–61.8 MB/s**（`OPAIRSHARERAWDROP=0`）。
  - **TX 默认切至 `TID 0`（BE），修复 802.11ac 老机型发送不聚合（`awdl-stack.sh`、`awdld.rs`）**：实测 iPhone XS Max 忽略 `TID 5` 上的 TX Block Ack（21.8 万帧 `aggr_ppdus=0`、仅 ~1 MB/s），切至 `TID 0` 后立即开启硬件聚合（单 PPDU 均 38.6 帧、峰值 57 帧，3 秒发出 9.17 万帧 ≈ 45 MB/s）。同步修改 `awdl-stack.sh`（`TUNE_INSMOD` 与 `TUNE_RUNTIME`）及 `awdld.rs` `ADDBA_PARAM`（`"all:5"` → `"all:0"`）。
  - **修复接收期打开发送面板掉对方设备（`PeerProber.java`）**：iOS 向本机发送文件期间会主动关闭自身 `8770` 端口；`recallOne()` 遇到 `host.isBusy() && PortProbe.refused(why)` 时不再把 `ECONNREFUSED` 判为离场而是继续展示为可达，`verifyStep()` 标 `gone=true` 前在锁内复核 `host.isBusy()`。
- **修复 iPhone → 一加 13 接收偶发掉速、TLV 12 动态偏移嗅探与同频窄带宽共存漏判（`qca_cld3_peach_v2.ko.gz`、`dp_rx.c`、`wma_opairshare_awdl_target.h`、`RadioSession.java`）**：
  - **消除满载 1541 B 原始 802.11 帧误丢（`dp_rx.c`）**：`opairshare_pas_raw_admit()` 此前线性长度上限硬减 `7` 字节（`1664 - 120 - 7 = 1537`），导致合法满载 `1541 B` 帧偶发触发 `OPAIRSHARERAWDROP: why=lin_len` 并引发 TCP 瞬时塌缩（`52.7 → 4.0 MB/s`）。改为读取真实 `l3_pad`（`hal_rx_msdu_end_l3_hdr_padding_get()`）并与 `qdf_nbuf_len + qdf_nbuf_tailroom` 精确校验。
  - **修复 AWDL TLV 12 对端 HE 能力动态偏移解析（`wma_opairshare_awdl_target.h`）**：`opairshare_awdl_sniff_peer_he()` 不再硬编码 `body[13..14]`，改为按 TLV 12 `flags` 位图动态推进偏移（兼容 47 B 真实 Apple 帧，准确识别 11ax `ext_flags=0x117d` 与 11ac `ext_flags=0x107d`），首次识别或变更时输出 `OPAIRSHAREHECAP` 诊断日志。
  - **异频 5G Wi-Fi 传输期独占精调（`RadioSession.java`、`FeaturePage.java`）**：不限制带宽，仅针对非 149 信道 5G Wi-Fi（含 DFS，`5000–5954 MHz`）触发按需独占，放行 2.4G / 6G / 149 信道 Wi-Fi（任何带宽）；大文件触发门限由 `10 MiB` 提升至 **`50 MiB`**，并精简功能页「无线共存」行副标题、细化浮窗 Wi-Fi 说明文案。
- **TX 满血 Wi-Fi 6 HE80 默认启用、按对端 MAC 动态兼容老机型、TCP 缓冲调优与接收期发送面板防掉线（`qca_cld3_peach_v2.ko.gz`、`wma_opairshare_awdl_target.h`、`wma_mgmt.c`、`wma_utils.c`、`awdl-stack.sh`、`Peers.java`）**：
  - **HE80 默认开启与老机型自动兼容**：补齐 `16 µs` PE padding（`DEFPE=4` / `peer_ppet=0x38e38`）、`1x LTF + 0.8µs GI`、`32BITBA=1` 与 `fake_bss` 对齐后，`passthru_awdl_tx_he` 默认升为 `3`（实测最高 **112 MPDU/PPDU** 聚合，一加 13 → iPhone 15 Pro 稳定 **55.5–56.9 MB/s**、峰值 **67.8–81 MB/s**，→ iPhone 13 稳定 **54.1 MB/s**、硬件丢包 `0.0186%`）；同时驱动被动嗅探对端 AWDL TLV 12（`Data Path State`）能力位并按 MAC 缓存，Wi-Fi 6+ 机型自动协商 HE80、802.11ac 老机型（iPhone XS/XR/X/8/7 等）自动回退 VHT80。
  - **TCP 发送缓冲与 TUN 队列调优**：`tools/awdl-stack.sh` 在 `cubic + fq` 基础上持久化 `net.core.wmem_max=16777216`、`net.ipv4.tcp_wmem="524288 2097152 16777216"` 与 `awdltun0 txqueuelen 1000`，停止栈时完整还原原值。
  - **修复接收文件后发送面板瞬间掉设备**：`Peers` 在活跃传输期间暂停 `deaf` 重开 mDNS 套接字，并在传输结束时刷新在册设备存活时间戳与探测计数，避免接收刚结束时附近 iPhone 被误判过期移除。
- **内核驱动 7 项吞吐、稳定性与 Wi-Fi 6 TX 协商优化（`qca_cld3_peach_v2.ko.gz`、`dp_tx.c`、`wma_opairshare_awdl_target.h`、`wma_opairshare_pas_mgmt.h`、`wlan_hdd_opairshare_aux_rx.h`、`wlan_hdd_opairshare_awdl_rx_dedup.h`、`wlan_hdd_wondertap.c`）**：
  - **TX BA 掉聚合自动自愈**：持续单播发送连续 `>= 64` 个未聚合 PPDU 时自动调度工作队列执行 `DELBA + ADDBA(buf=64)`（每 peer 10 s 冷却，支持 `passthru_awdl_ba_auto_reneg` 实时开关），自愈偶发 BA 未建成导致的发送掉速。
  - **TX 协商速率升级（实验开关 `passthru_awdl_tx_he`）**：远端 AWDL peer 关联新增运行期可写参数 `passthru_awdl_tx_he`（默认关闭走满血 VHT80，实测一加 13 → iPhone 15 Pro 发送 **55.3 MB/s**、硬件丢包 `0.0018%`、平均 37 MPDU/PPDU；设为 `1` 可测试 `11AX_HE80` + 2×2 MCS 0–11，待后续补齐 PE padding / fake BSS 对齐后再评估默认开启）。
  - **TX/RX 热路径减负**：稳态 `NATIVE_WIFI` DP TX 跳过冗余 `cds_packet_alloc(~10 KB)` 与二次全帧拷贝，`opairshare_target_learn()` 增加已学习 peer 快速返回；RX 去重缓存由 147 KB 关中断全包拷贝重构为 2.5 KB L1 友好紧凑键表且仅 Retry 帧查表。
  - **生命周期与容量加固**：修复 `opairshare_aux_inject_mgmt()` RCU 卸载竞态与 `opairshare_pas_rx_auto_start()` 失败时的辅助监听泄漏；AWDL 目标 peer 槽位由 8 扩至 16 并新增 `full=`/`ba_reneg=`/`tx_he=` 状态诊断。

## 1.0.2（2026-12-10）

### 吞吐突破（双向 45–65 MB/s 硬件 A-MPDU）
- **零固件修改打通 WCN7851 原厂 `amss20.bin` 硬件 TX A-MPDU（发送提速 2.5×–3×，从 ~17 MB/s 跃升至 47–51 MB/s）**：
  - **架构突破**：由 `AP RAW` 切换至 `STA (2) + TDLS (2) + NATIVE_WIFI (1)` 路径（TDLS 空口天然 `ToDS=0, FromDS=0` 且 `BSSID=00:25:00:ff:94:73`，与 Apple AWDL 帧头逐比特一致），在不修改任何固件字节的前提下激活 WCN7851 TQM 硬件 A-MPDU（实测单 PPDU 最大聚合 `139` 帧，硬件 ACK 率 **99.0%**）。
  - **两项核心驱动修复**：① 置 `passthru_sta_action_rx=0` 释放被主机监控环抢走的 `ADDBA_RESP`，让固件自主完成 TX Block Ack 协商；② 在 `wma_mgmt.c` 与 `wlan_hdd_opairshare_aux_rx.h` 中新增 `opairshare_aux_inject_mgmt()`，将 `WMI_MGMT_RX` 上送的 AWDL Vendor Action（`Category=127, OUI 00:17:f2`）补 16 B radiotap 头转发至 `wondertap0`，实现 BA 协商与 AWDL 发现双通。
  - **根治 `dp_tx=1` 绕过 `ackfilter` 导致的 RX 掉速**：`tools/awdl-stack.sh` 默认固化 `passthru_awdl_dp_tx=2`、`passthru_awdl_collect_us=0`、`passthru_awdl_ackfilter=1`，保留冗余 TCP ACK 过滤（避免 `awdld --burst 4` 4 倍 ACK 灌爆队列）同时跳过软件 A-MSDU 零延迟直交硬件 A-MPDU。
  - **实机验证（OnePlus 13 ↔ iPhone）**：2.4G DBS 发送 991.1 MB（20 文件）耗时 **20.8 s**（均速 **47.6 MB/s**、5s 持续 **49.5 MB/s**），关 Wi-Fi 发送 991.6 MB 耗时 **21.4 s**（均速 **46.4 MB/s**、5s 持续 **50.9 MB/s**）；接收 671.7 MiB 峰值 **64.8 MB/s**（2.4G DBS）/ **50.0 MB/s**（关 Wi-Fi）。
  - 完整逆向过程、证伪路线与参数归档至 [`docs/WCN7851-HW-AMPDU-REVERSE-ENGINEERING.md`](docs/WCN7851-HW-AMPDU-REVERSE-ENGINEERING.md)。
- **接收端稳定性与落盘修复**：
  - `RadioSession.isTransferring()` 联动 `Peers`，接收大文件期间同样暂停后台 8770 探活与单播催问，消除 RX 过程中偶发的短暂掉速。
  - `Publish.numbered()` 在 MediaStore 默认 32 次同名编号耗尽后追加短时间戳兜底候选名，避免重复接收同一文件时触发 `Failed to build unique file` 落盘失败。

### 发现与体验
- **彻底打通 OnePlus 13 ↔ PC `nekodrop`（Non-QoS 802.11 Data 帧）互见与高速互传**：
  - **根因**：PC `nekodrop` 发送的是 Non-QoS Data 帧（`FC=0x0008`，24 字节 802.11 头），而 iPhone 发送的是 QoS Data 帧（`FC=0x0088`，26 字节头）。`wondertap0` 收包时先由 `ptype_all` 给 `awdld` 的 `AF_PACKET` 套接字塞入共享线性缓冲区的 `skb_clone()`，紧接着 `wonder.ko`（`mac80211.c`）仅做了 `skb_share_check()` 未解克隆线性缓冲区便送入 `ieee80211_rx_ni()`；mac80211 的 `ieee80211_data_to_8023_exthdr()` 对 24 字节 Non-QoS 头在 `o+10..o+16` 原地写入 802.3 目的 MAC（本机 MAC），把共享缓冲区中的 `Address 2 (SA)` 覆写成本机 MAC，导致 `awdld` 将对端全部数据包误判为 `rx_echo` 丢弃（实测 10s 内 `+32` 帧 1:1 全部落入 `echo`）。
  - **修复**：在 `kernel/source/wonder/mac80211.c` 的 `wonder_rx_adhoc_handler()`（`wonder_fill_rx_status()` 之后）与 `wonder_rx_80211_frame()` 送入 `ieee80211_rx_ni()` 前，对 `skb_cloned(skb) && ieee80211_is_data(hdr->frame_control)` 调用 `skb_unclone(skb, GFP_ATOMIC)`，确保 mac80211 仅修改私有副本、零污染 `awdld` 抓包队列；同时在 `crates/awdl/src/link.rs` 新增 `note_data_peer()` 粘性保护，防止多设备同时在线时后台小包（mDNS / 探测 `< 512 B`）抢占活跃大流量对端的 AWDL 锚点。
  - **实机验证**：热替换 `wonder.ko.gz` 后，OnePlus 13 立即发现 PC `nekodrop`（`DESKTOP-0OSMHUV`），`awdld` `rx` 计数暴涨至 `43,194` 帧（`echo` 仅 3 帧），实测发送 **939.1 MB** 文件一次完成，峰值速率 **41.8 MB/s**。
- **根治 iPhone 轮换 AWDL MAC 或首次发现新设备时发送面板长达数十秒空白的 DMS ↔ `dp_tx` 建表死锁**：
  - 根因：`awdld` 开启 L2 DMS 后把出站 mDNS 查询封装为单播发往对端 MAC，但驱动 `opairshare_target_learn()` 此前仅识别 TCP（`next_header == 6`），导致无历史 TCP 连接的新 MAC 无法进入 `dp_tx`、被迫回退至 AP 模式 WMI 管理桥并被固件以 `status=1`（`DISCARD`）丢弃约 `83.7%`。
  - **双管齐下修复**：① 用户态 `crates/awdl/src/link.rs` 在向未建表的活跃 DMS 对端发送首个单播包前，主动发 1 个 60 字节无害 IPv6/TCP RST 预热帧（RFC 9293 §3.10.7，对端静默丢弃），兼容存量驱动在 ~4 ms 内拉起 `dp_tx`；② 驱动 `wma_opairshare_awdl_target.h` 同步放行单播 UDP mDNS（`next_header == 17` 且端口 `5353`）触发 `opairshare_target_reserve()`。实机轮换新 MAC 复测：WMI `status1` 丢包由 `29,521` 降至 **`0`**，对端唤醒 AWDL 后发现耗时由 **35.5 s** 缩短至 **~310 ms**。
- **彻底修复 iPhone 在发送面板偶发闪退回弹，并提速关闭 AirDrop 后的清屏响应**：
  - 根治 iOS 在「所有人（10 分钟）」下每 ~20.8 秒自然会话到期关闭 8770 并偶发 mDNS `TTL=0` goodbye 导致的 0.5–5 秒闪烁离场：`Peers.absorb()` `case "gone"`、`watch()` 与 `knock()` 首次 `ECONNREFUSED` 统一交由 `beginVerify()`——暂留上屏、0 ms 立即触发新 3 字节 tag 的 BLE reknock，并通过 `ScheduledExecutorService` 在 `1,150 ms` 复核窗口内每 `250 ms` 精准探测 8770（`LivenessState.verifyNextDelayMs()`，`PortProbe.VERIFY_TIMEOUT_MS=600 ms`），自然休眠 100% 无感唤醒（零闪烁），真正关闭 AirDrop 约 `1.2 s` 内确认并立刻清屏；同时修复 `Peers.ready()` 排除已隐藏对端，并收紧 `WATCH_EVERY_MS=250 ms` / `KNOCK_EVERY_MS=350 ms`。
  - `SendActivity` 事件驱动 `onPortRefused()` 后自动顺延周期性 `bleRefresh` 消除背靠背 BLE 停启抖动；最后一台设备离场回到雷达态时立刻将 BLE 轮换切回 `2.0 s` 空态快档（`BLE_REFRESH_EMPTY_MS`），加快关闭后重开 AirDrop 的回屏速度。
- **发送面板 5 类设备矢量图标重绘**：按统一立体高光与双色主题重绘 `ic_peer_{iphone,ipad,macbook,imac,other}`（`c5ea91d`），并修正 `SendActivity.preview(5)` 覆盖全部 5 种图标形态。

### 无线与共存
- **全栈省电与去 Shell 轮询架构升级（方案 C + D + E）**：
  - **去 Shell 化速率控制（`crates/awdl/src/bin/awdld.rs`）**：将原 `awdl-stack.sh ratewatch`（每秒约 10 次 fork/exec 的后台 shell 循环）收编进 `awdld` 进程内 `RateController`（直读 `/sys/class/net/awdltun0/statistics/{rx,tx}_bytes` 与内存 `peer_map`，仅在宽/窄带宽切换时调用一次 `wonder-ven` 并在退出时自动复位 `passthru_coex_modem_active=0`）；同时通过 Linux `inotify` 监听 `--ctl` 目录，取消 `awdld` 主循环 50 ms 固定空转上限，`start_daemon()` 唤醒轮询步进收紧至 `0.2 s`。
  - **休眠态零轮询（`awdl-stack.sh`、`StackKeeper.java`）**：`cmd_guard` 在检测到 `stack-sleeping` 时立即退出而不再每 2 秒轮询；`StackKeeper` 在 `AwdlPower.sleeping()` 期间挂起于 `wait()`，仅由 `nudge()` / `unwatch()` 唤醒。
  - **BLE 硬件敲门按需唤醒与待机降功耗（`BleWakeScanner.java`、`AwdlPower.java`、`BleRadio.java`、`FeaturePage.java`、`Notices.java`）**：功能页新增独立 **「省电策略 → BLE 按需唤醒（省电）」** 开关（默认打开，并将 `BLUETOOTH_SCAN` 合并进「附近设备」权限申请；无权限或关蓝牙时自动无缝退回亮屏常醒），亮屏接收待机时仅由蓝牙控制器硬件过滤扫描 Apple `0x004c / 0x05` 敲门广播、保持 5 GHz AWDL 与内核唤醒锁休眠，检测到附近 iPhone 打开分享面板时秒级拉起 AWDL（45 秒活跃窗口，自动续期）；接收端 BLE 广播 5 秒后自动退避至 `BALANCED / MEDIUM` 省电档。
- **覆盖升级一键更新驱动与交互细节统一（`DriverSetup.java`、`awdl-stack.sh`、`HomePage.java`、`FeaturePage.java`、`SendActivity.java`、`strings.xml`）**：
  - 换驱动成功写入 `.ko` SHA-256 指纹（`files/stack-ko-sha`），从 `v1.0.0`（`/data/local/tmp/opairdrop`）或 `v1.0.1` 覆盖升级到 `v1.0.2` 后首页与功能页自动提示 **「检测到新版内核驱动 / 更新驱动」**，点击一键自动卸旧装新并清理旧目录。
  - 控制中心磁贴与系统分享面板入口统一命名为 **「隔空投送」**；优化发送面板底部提示文案。
- **全场景无线共存升级（Phase 0 / Phase 1 / Phase 3 实机通过，Phase 2 驱动就绪，详见 [`docs/COEXISTENCE-MASTER-PLAN.md`](docs/COEXISTENCE-MASTER-PLAN.md)）**：
  - **Phase 0（休眠态零干扰）**：修复 `awdl-stack.sh cmd_sleep` 与 `wlan_hdd_wondertap.c` 错误清理路径（`session_added` / `mgmt_started` 保护），休眠时彻底拆除 `wonder0` 与 `opairsharerx0` 并归还 `policy_mgr` 会话，不残留 `PM_PASSTHRU_MODE` / `QDF_MONITOR_MODE`。
  - **Phase 1（关 Wi-Fi + 5G 蜂窝 MWS Coex 驱动级治理）**：新增运行时参数 `passthru_coex_modem_mode`（默认 `1`），在高速传输期动态下发 `WMI_MODEM_POWER_STATE_CMDID(OFF)` 临时暂停 WCI-2 退让、空闲/退出即恢复 `ON`；5G NR SA 关 Wi-Fi 接收实测消除 5–6s 锯齿掉速，峰值达 **64.0 MB/s**（708 MB 耗时 ~18 s）且通话/5G 驻网正常。
  - **Phase 2（驱动层全频段升级，待 160 MHz / 6 GHz / MLO AP 实测）**：新增 `passthru_sta_coexist=5`，放开 6 GHz 扫描与白名单、`policy_mgr_are_sbs_chan` SBS 引导及 Wi-Fi 7 MLO 多链路归并。
  - **Phase 3（2.4 GHz SAP 并发 + 5G/6G 热点双向系统级高斯模糊仲裁弹窗 + 双 WLAN / 双通道加速）**：
    - 驱动放开 `2.4 GHz SAP + 5G STA + 5745 MHz AWDL` 并发（修复 `policy_mgr_check_mon_concurrency` 放行 `opairsharerx0`）以及 ColorOS 双 WLAN 加速（5G + 2.4G）与双通道网络加速（WLAN + 蜂窝），均已实机验证收发正常。
    - `HotspotState` + `CoexArbiter` 升级为频段感知：2.4 GHz 个人热点直接共存无弹窗；5 GHz / 6 GHz 个人热点冲突在 **快捷磁贴、首页接收开关、发送面板（`SendActivity` 恢复纯雷达，开启前先拦截仲裁）以及反向开启/切换 5G 热点（兼容 `state=14` 失败与无 STA 时 `state=13` 已放行两条路径）** 统一由 LSPosed `CoexDialogHook` 在 `com.android.systemui`（`TYPE_SYSTEM_ERROR` 高于控制中心与通知中心）弹出居中 iOS 风格高半径（`84 dp`）实时高斯模糊毛玻璃弹窗（上下渐隐细高光、柔和外阴影、锁定空白点击防误关）。
    - 用户确认关闭隔空投送以启用 5G 热点时，先等待 `ReceiveService` 停稳并预留 `1000 ms` 让 `Responder.stop()` 发完 3 份 mDNS `TTL=0` 撤回包后再 `sleep`，确保 iPhone 分享面板即时撤掉本机不残留。
- **脱敏诊断日志与一键「复制诊断」增强（`Diagnostics` / `SettingsPage` / `awdl-stack.sh`）**：
  - 启动自动记录 1 行脱敏环境基线（App 版本、机型/ROM、Android API、内核版本、页大小 4K/16K、LSPosed 作用域）；
  - `awdl-stack.sh` 遇到驱动安装失败（`DRIVER_SWAP_FAILED`）时自动采集内核版本、页大小、`qca_cld3_peach_v2.ko` 字节与 SHA-256、`/vendor/lib/modules` 列表、`lsmod` 与最近 12 条相关 `dmesg` 拒载日志，建链成功时记录 1 行无线拓扑快照；
  - 设置页「运行日志」浮窗新增「复制诊断」胶囊按钮，且「导出日志」自动在最新日志头部附带完整脱敏诊断快照（含 Wi-Fi 世代/频段/信道/带宽/MLO 链路数、热点与蜂窝制式/双通道状态、驱动参数，绝不含 SSID/BSSID/MAC/IP/文件名）。
- **修复 5 GHz 同频↔异频漫游（如 `5745 ↔ 5220 MHz`）及异频重连后辅助监听接口 `opairsharerx0` 失明**：`wlan_hdd_opairshare_aux_rx.h` 的 `opairshare_aux_schedule_dbs_resync()` 由仅追踪 2.4G/5G 二态升级为追踪真实 `sta_freq`（`opairshare_aux_last_sta_freq`），任意 STA 信道变更（涵盖 2.4G DBS 进出、5G 同频 SCC ↔ 5G 异频 MCC 漫游及非 5745 信道重连）均在 300 ms 防抖后自动重调谐 `mon_vdev` 回 `5745 MHz` 并同步 LMAC，避免异频漫游后 `opairshare_aux_seen` 停滞与 `dms_peers` 为空。
- **修复退出 2.4 GHz DBS 时辅助监听接口失明导致丢失对端时隙表（`peer_map=none`）**：`wlan_policy_mgr_core.c` 在 `policy_mgr_update_hw_mode_conn_info()` 触发 `opairshare_coexist_sync_lmac()` 时，同步调用 `opairshare_aux_schedule_dbs_resync(hw_mode.dbs_cap ? 2437 : 0)`。无论是切入 2.4 GHz DBS（`lmac 0 -> 1`）还是退出 DBS 切回单 MAC（关闭 Wi-Fi 或切换至 5 GHz SCC/MCC，`lmac 1 -> 0`），均自动将 `opairsharerx0`（`mon_vdev=1`）重新调谐至 5745 MHz 并重绑 LMAC，消除退出 DBS 后收不到 iPhone PSF/MIF 时隙广播与 slot 8 盲发撞包的问题。

## 1.0.1（2026-12-07）

### 发现与协议兼容
- **AirDrop 开关秒显与瞬间消失（二层 DMS + RFC 6762 原生对齐）**：
  - `awdld` 新增二层 Directed Multicast Service（DMS），在保持三层 IPv6 目标为 `ff02::fb`（满足 iOS `mDNSResponder` 对 `TTL=0` goodbye 的防欺骗校验）的同时，二层封装为面向活跃 AWDL 对端 MAC 的 802.11 单播 QoS Data 帧走硬件 ACK 送达，彻底绕开 AP 模式 CABQ 组播丢弃；配合 `service-state` 双向递增非零 `sui`、50 ms 轮询实时触发 PSF/MIF 刷新，以及 `sleep`/`wake` 间持久化设备名（`boot-name`）与锁屏前 450 ms 撤回排空窗口。
  - `crates/mdns` 与 `crates/ffi/src/respond.rs` 对齐 iOS 原生报文布局：常规公告改为 `1/0/4`（共享 `PTR` 放 Answer，唯一 `SRV/TXT/AAAA/NSEC` 放 Additional 并置 RFC 6762 §10.2 Cache-Flush 位 `0x8001`）；撤回时发三层 `ff02::fb` 组播 `TTL=0` 全记录（全部置于 Answer）。
  - 修复发送面板与接收端共用 `5353` 时的回环自应答饿死与单播抢占问题：`Responder` 入口过滤本机地址并双向转发远端 mDNS 报文给 `Peers`，开启接收时强制轮换全新 3 字节 BLE tag 立即唤醒对端重查，关闭接收时若发送面板仍开则保留其 BLE 广播；`DriverSetup.wake()` 自动热同步包内 `awdld` 与 `awdl-stack.sh`。实测无论发送面板是否打开，关闭 AirDrop 接收后 iPhone 分享面板均**瞬间清除**本机，开启接收后 1–3 秒显示。
- **旧版 iOS（iOS 15 / 16）AirDrop 1.0 发送兼容与唤醒诊断**：默认继续走 AirDrop 2.0 `/Ask`；当旧版 iOS 接收端在 `< 500 ms` 内秒回 `401` 拒绝 AirDrop 2.0 字段时，自动换新连接以 AirDrop 1.0 格式（12 位小写十六进制 `SenderID`、省略 `TransferID`/`TransferType`/空 `Items`、逐文件 `ConvertMediaFormats`）重试（实测 iOS 15.8.8 收发通过，对现代 iOS 人工点拒绝无影响）。同步补充 `/Discover` 的 `IsAirDropable` 日志与 `AwdlPower` 休眠/唤醒失败的脚本尾部输出，便于排查外机 `wake failed`。
- **接收发现与弹窗响应优化**：缓存接收端设置解析与 HANS 检查并移出 `accept()` 非必要阻塞，加快来件弹窗速度。
- **iPhone 开闭 AirDrop 接收时的发送面板显隐提速与路由自愈**：
  - **修复 `PTR TTL=0` Goodbye 漏解与幽灵回弹**：`crates/mdns` 新增 `Record::ptr()` 并在 `crates/ffi/src/browse.rs` 正确解析 `PTR _airdrop._tcp.local` 的 `TTL=0` 实例名，收到 goodbye 后立即移出列表并立墓碑挡住滞留缓存；`Peers.heard()` 不再因同地址其他 mDNS 包或缓存应答清零 `knocks`/`gone`，端口恢复仅认真实 8770 TCP 接通，消除已关 AirDrop 的 iPhone 回弹闪烁。
  - **秒级回屏与快速离场**：补齐 `Peers.knock()` 与 `watch()` 测通 8770 复活对端时的即时 `feed.publish()`（消除端口已通仍白等 2–3 秒刷新的问题）；`watch()` 探测周期缩至 `400 ms` 并在收到 `ECONNREFUSED` 时立即转交 `knockNow()`、`KNOCK_EVERY_MS` 收紧至 `350 ms`、`MdnsLink` `SO_TIMEOUT` 降至 `150 ms`、`NAME_HOLD_MS` 收紧至 `800 ms`；`SendActivity` 将 BLE 唤醒 tag 轮换缩短为列表空态 `3.5 s` / 非空态 `6 s`（解决多设备时第二台新开 AirDrop 叫不醒的问题）；冷启动未绑 `awdltun0` 时按 `200 ms` 快检重绑并由 `AwdlPower.doWake()` 主动 `Peers.nudgeAwake()` 触发并发短超时 `recall()`（不再串行阻塞 `knocker`）。
  - **IPv6 策略路由自愈**：`tools/awdl-stack.sh` 新增 `ensure_tun_route()`，在每次 `wake`（含 `WAKE_ALREADY_UP`）与 `guard` 巡检中自动补齐 `pref 100 -> table 1087` 路由规则，配合 `AwdlPower.repairLink()` 根治系统网络切换冲掉策略路由后导致 8770 全量 `ENETUNREACH` 与 20 秒超时离场的问题。

### 实况照片与落盘
- **老款 iPhone 实况零转码兼容**：基于 `/Discover` 返回的 `ReceiverMediaCapabilities`（`VTMaxDecodeLevel < 180` 或 `VTIsHDRAllowedOnDevice = false`）自动识别老一代硬件解码机型（如 A12 机型）；仅对高像素大图（`> 8 MB`）或单关键帧长 GOP（`stss <= 1`）的 HLG 实况视频就地覆写 6 字节 `colr nclx`（BT.2020 HLG → BT.709），零转码解决长按播放透明问题，现代 iPhone 与普通分辨率实况完整保留原版 10-bit HLG HDR。
- **跨版本实况照片落库兼容**：`Publish.insert()` 捕获 MediaStore `Invalid column`（如部分 ColorOS / Android 版本缺失 `o_video_width`、`o_video_height` 等 Oplus 扩展列）时自动逐列降级重试并保留受支持列，避免已合成的 Motion Photo 落库失败。

### 界面与流体云
- **发送面板对齐一加互传 `IOSShareActivity` 与滚动兼容**：
  - **几何、材质与描边**：面板距顶 `40 dp`、顶部双角 `45 dp`、内部顶距 `10 dp`，通过 `ViewRootManager.setBlurParams(OplusBlurParam)` 套用 ColorOS 原生实时毛玻璃材质（`radius=100 dp`、`blurType=2`、`smoothCornerType=1`、`smoothCornerWeight=3.0`，深/浅色实时切换），移除外围亮白描边并改用窗口级 `FLAG_DIM_BEHIND` 柔和暗罩；拖动/滑入/滑出时仅对 `content` 子树启用硬件层，避免 `sheet` 脱离 SurfaceFlinger 实时模糊通道而发灰。
  - **设备列表滚动与本机副标题**：多设备超出可视区时支持上下滚动并在列表刷新时保留滚动位置，`SendPanel` 下滑手势在列表未滚回顶部时自动让行；标题下方「本设备」副标题对齐 `IOSShareActivity`（通过 `su -mm` 读取一加互传账号名 + 蓝牙/系统设备名，显示 `本设备：账号名（设备名）` 或 `本设备：设备名`）。
  - **发送面板设备分类图标**：按对端 `model`、设备昵称及 8770 端口 Apple CA TLS 证书链自动区分 `iPhone`、`iPad`、`MacBook`、`iMac` 与其他设备，采用圆形矢量徽章并适配浅色/深色模式。
  - **单独禁用发送面板浮窗分享**：LSPosed `system_server` 模块（`KeepAlive.hookSendNoZoom`）新增针对 `FlexibleWindowUtils.isSupportFlexibleWindow` 与 `OplusZoomWindowConfig.isSupportZoomMode` 的精确拦截，仅对 `com.oshare.airdrop/.SendActivity` 返回 `false`；即使系统开启「自由浮窗 → 浮窗分享」，发送面板仍以原生全屏底部面板打开，主界面及其他应用不受影响。
- **流体云进度刷新与动画提速**：将收发两侧进度节流由 `1000 ms` / `1600 ms` 调整为 `150 ms` 自适应刷新（含 2% 增量门槛与 500 ms 保底刷新），修复接收侧收尾计算未使用实际已绘百分比的问题；通过静态 `ValueAnimator` Hook 将 ColorOS 流体云确定进度条插值时长缩短至 `80 ms`（兼容 LSPosed Xposed API 调用保护）；收紧小文件进度卡切至终态完成卡的等待窗口（小文件 `220 ms`、大文件 `180–550 ms`），显著减少传输结束后的界面滞后。
- **导航栏交互、主界面功耗与全端毛玻璃体系升级**：
  - 修复首页快速上下滑动时底部导航栏胶囊 `scaleX` 累积拉伸出屏、变形半透明及切回后模糊截断问题；修复 `HomePage` 点击「root 权限」刷新时的整页重绘闪烁与残影，改用原地更新与首帧前 `scrollY` 恢复。
  - 修复 `RealtimeBlurView.Hub` 在 GPU 路径下未清零 `dirty` 且在 600 ms 跟帧分支里每帧自续期 `captureUntil` 导致主界面静止时持续 120 FPS 全屏重录烧电的死循环（实机静止 CPU 由 `50%` 降至 `0.0%`、GPU 由 `38%` 降至 `0%`）。
  - 统一全应用毛玻璃视觉语言：主界面顶部渐隐霜面、标题胶囊、底部导航胶囊与底部提示条统一 `26 px` 多级串联 GPU 高斯模糊消除慢滑文字/图标闪烁，关于页与开源许可页接入同款顶部渐隐霜面、圆形毛玻璃返回按钮（`70 px`）及单文件整合的开源许可展示（`res/raw/open_source_licenses.txt`），关于页新增「开发作者」板块与应用内自更新下载进度通知支持；所有应用内悬浮窗改用独占 `RenderNode` 的实时动态 GPU 高斯模糊（`96 px`）、统一 `28 dp` 大圆角、上下细高光与单层外阴影、同步缩放淡入淡出及触发行高亮随关动画、全圆角胶囊按钮与 10%/15% 透明内框底色，并修复后台恢复后 `RenderNode` display list 丢失导致模糊消失的问题。
- **5 GHz 异频（非 149）/ DFS 传输期按需独占射频（`ed2fbf7`, `fddc93e`）**：功能页新增「无线共存 → 异频 5G 传输期独占射频」（默认关闭，采用与设置页「日志级别」一致的毛玻璃下拉选项弹窗，静默生效无 Toast）。开启后，发现与空闲期仍保持 Wi-Fi 不断开；当收发文件（不限大小）开始时，若检测到 `wlan0` 处于非 149 信道的 5 GHz（含 DFS）网络，自动临时断开 `wlan0` 独占 5 GHz 射频提速，传输结束/取消后自动恢复 Wi-Fi 重连（2.4 GHz DBS 与 5 GHz 149 信道 SCC 不受影响）。
- **2.4 GHz DBS 真双频双向不可见根治（`6d58f80`）**：修复 `wlan0` 位于 2.4 GHz、`wondertap0` 位于 5 GHz `mac=1` 时，`opairshare_coexist_sync_lmac()` 传入 `0xff` 导致辅助监控接口 `opairsharerx0` 错绑在 2.4 GHz `lmac=0` 的缺陷；新增 `policy_mgr_opairshare_pas_mac()` 实时对齐 `PM_PASSTHRU_MODE` 所在硬件 MAC，实机确认 2.4 GHz DBS 下秒级互见与满速收发。
- **驱动冷启动防僵尸 `awdld` 竞态与 `-EOPNOTSUPP` / `wonder0` 丢失自愈（`512c757`）**：`tools/awdl-stack.sh` 在 `cmd_boot` 重建链路期间增加 `boot-running` 状态锁，并在冷启动或重建 `wonder0` 后强制清理旧 `awdld`；当系统 Wi-Fi 开关/HAL 重建 wiphy 清空 `wondertap` vendor ops 导致 `ip link set wonder0 up` 报 `Operation not supported on transport endpoint` 时，`cmd_boot` 与 `cmd_wake` 自动卸载旧栈并全量重绑（恢复原 Wi-Fi 开关状态），彻底根治重装驱动卡在「一半」（`stack partial`）的问题；`cmd_guard` 新增 `revive_link()`，监听期间若 `wonder0` 意外消失自动触发重建。
- **发送端全量零拷贝与大文件准备状态机（`d0522ee`）**：`ShareIntake` 不限文件大小优先通过 `ParcelFileDescriptor` + `/proc/self/fd/<fd>` 校验直读原文件（0 拷贝、0 额外缓存占用、传输与日志仅使用纯文件名不暴露本地目录），10 GB+ 视频可秒开即发；纯虚拟流/受限 URI 自动回退至独立会话子目录的 1 MiB 可取消流式拷贝；`SendActivity` 新增准备中进度提示与提前点击设备自动排队续发，关闭/重进面板时取消旧拷贝线程，彻底修复大视频拷贝期间点击发送误报「没有可发送的内容」及并发清空缓存目录的问题。

### 构建与工程
- **驱动运行目录迁入应用私有目录**：`DriverSetup` 与 `tools/awdl-stack.sh` 直接在 `/data/user/0/com.oshare.airdrop/files/kernel/` 下运行（不再向 `/data/local/tmp/opairdrop` 额外复制一份 38 MB 载荷），卸载应用即彻底清理无残留；首次升级运行时自动迁移历史 `state/` 并清理 `/data/local/tmp/opairdrop` 中的旧运行文件。
- **纯应用侧「开机自动加载驱动」（`2354aaa`）**：功能页新增「开机自动加载驱动」（默认关闭，统一改为毛玻璃下拉选项弹窗，不依赖 APatch / KernelSU / Magisk 开机脚本）。开启并允许应用自启动后，系统首次解锁投递 `BOOT_COMPLETED` 时由 `BootReceiver` 调度短时 `BootDriverJob`（延迟等待 `wlan0` 就绪后后台静默执行 `DriverSetup.boot`），加载完成立即交由 `AwdlPower` 按需休眠释放内核唤醒锁，兼顾开机即用与零额外待机耗电。
- **CI 与代码规范收口**：适配分包后的 `crates/ffi/jvm/check.sh` 路径检查，规范化 GitHub Actions 中 Android 17（API 37）`source.properties` 并跳过 AGP 8.9 对 `libxposed` `CheckAarMetadataTask` 的误报，全部通过 `rustfmt` 与全平台 `clippy` 门禁。

## 1.0.0（2026-12-06）

### 传输与无线
- **2.4 GHz / 5 GHz 全频段 STA 共存**：支持 2.4 GHz 真双频 DBS、5 GHz 同频 SCC 与非 DFS 固件 MCC，Wi-Fi 频段切换不断网、不掉发现。
- **硬件原生自适应速率（Smart RC）**：驱动新增 `passthru_awdl_auto_rate`（`WMI_FIXED_RATE_NONE=0xff`），解锁 WCN7851 固件按帧毫秒级速率自适应；空闲保持 20 MHz 保障秒发现，传输自动切 80 MHz 2SS，彻底消除晚高峰同频干扰卡死。
- **高吞吐收发**：2.4 GHz DBS 下接收峰值 **50+ MB/s**（稳态 39–44 MB/s），发送稳态 **15–21.5 MB/s**（8 子帧 A-MSDU 硬件 DP TX + 跨信道 slot 8 护栏 + 禁用 `tcp_mtu_probing` 防 MSS 跌落）。
- **多设备并发锚点对齐**：房间内多台 Apple 设备同时在线时，`awdld` 自动将时隙锚点切换至当前活跃传输对端，避免跨设备调度丢包。

### 实况照片（Live Photo）
- **双向实况收发**：支持与 iPhone 双向互传实况照片，保留原图 EXIF / GPS 与 HDR GainMap。
- **接收端兼容**：支持 iPhone 后置无损重封装、前置自动拍平镜像与无 `ftyp`（`wide` 开头）MOV 自动补头，输出 ColorOS 17 相册与微信双兼容宽 `ftyp` Motion Photo。
- **发送端重构**：单 `mdat` 标准 QuickTime（`ftyp=qt  `）重建 + 对齐时基的 `still-image-time` 轨 + 标准 QuickTime `mp4a` v1 音频头，消除多数 iPhone 播放透明问题。

### 交互与系统集成
- **发送面板**：系统分享面板「发送到 iPhone」入口与首页直发；毛玻璃面板上方左右圆角自适应对齐屏幕物理圆角；支持传输中对端稳定保活与 ~1.2 秒快速离场。
- **控制中心与省电**：快捷磁贴「AirDrop」默认 10 分钟自动关闭（附 `mm:ss` 实时倒计时，活跃传输自动顺延）；息屏/空闲自动轻量休眠释放内核唤醒锁，亮屏或开发送页 1–2 秒无感恢复。
- **流体云与权限引导**：支持 ColorOS 流体云实时进度/结果卡、接收弹窗震动音效，以及首次启动流体云与横幅通知一站式引导。
- **落盘与保活**：照片/视频归档 `DCIM/AirDrop`，其余归档 `Download/AirDrop`；LSPosed 模块豁免 ColorOS 17 HANS 后台冻结与强拆 socket。

