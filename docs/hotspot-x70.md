# X70 热点桥接预检 · 0.10.2-experimental

**X70 的普通共享热点仍拒绝接桥。新版本允许本应用持有的 Root 专用热点进入隔离网测试，尚未完成 X70 实机接桥验收。** 0.9.4 沿用原有的桥接拒绝机制。首次只读检查时热点未开，Android 17 报告 `enableBpfOffload: true`、`mIsBpfEnabled: true` 和 `Offload HALs not started`。这说明系统允许软件卸载，观察时硬件 HAL 未启动。缺少开启热点后的实际挂载、转发计数和厂商路径证据，不能认定流量已经经过 BPF，也不能确认不存在旁路。

再次只读检查时，X70 已开启普通系统共享热点。`wlan0` 为 TetheredState，蜂窝上行为 `rmnet_data2`，硬件 HAL 已启动。两端分别挂有 IPv4、IPv6 的上行和下行共享 TC 程序，观察到一条关联热点的 IPv6 上行规则。挂载和规则无法证明具体终端有多少流量经过卸载。

## 系统热点与手机隧道并用

2026-12-26，X70 使用 Android 17 系统共享热点，手机运行 0.11.2 完整隧道，未开启桥接。`wlan0` 处于 `TetheredState`，上行为蜂窝网络。系统日志反复出现 `Can't send packet DhcpOfferPacket: sendto failed: EPERM`。手机的 DHCP 客户端可以正常申请家庭地址，热点的 DHCP 服务端却被本机 IPv4 出口规则拦截。另观察到终端发往热点网关的 IPv4 DNS 查询从 `wlan0` 进入，回复从 `dltap0` 发出。

在当次会话中放行 NetworkStack 的 UDP 67 → 68 回复后，两台终端均完成 DHCP 请求，Android 发出 ACK 并登记了两个 IPv4 地址。将系统 dnsmasq 发往热点网段的回复改回本地路由后，观察到 DNS 查询和对应回复都通过 `wlan0`。本次实测使用临时规则，未在手机上重启隧道。

0.11.3 在未桥接的完整隧道中对 `wlan*` 放行 UID 1073 的 DHCP 服务端回复，以及 UID 1052、显式选择 Android 本地网络的 TCP/UDP 53 源端口回复。优先级 8843 让该本地网络上的 dnsmasq 套接字查询主路由表并忽略默认路由。热点可晚于隧道启动。其他 ROM 的接口名、系统 UID 或网络标记可能不同。此兼容处理不启用桥接，也不为终端申请家庭租约。

## 专用热点实测

0.9.3 只接受纯 WPA2，0.9.4 接受 WPA2/WPA3 混合模式，但仍要求名称和密码原样返回。X70 的 Android 17 会同时替换两项，导致旧版在系统已启动热点后立即释放。

2026-12-16 使用 0.9.5 在 X70 上分别从应用创建 2.4 GHz（2462 MHz）和 5 GHz（5785 MHz）专用热点。两次都进入 `LocalHotspotState`，系统报告 `lastError = 0`，无共享上行。两次系统分配的名称均与应用运行页一致，密码也均被系统重新分配。两次保持运行超过 30 秒，随后用应用按钮停止，手机原隧道保持在线。未使用第二台终端验证扫码入网。

另一次独立测试通过 Root 的 `cmd wifi start-lohs` 指定 5 GHz、WPA2、临时名称和随机密码。启动回调和无线日志均确认自定义名称，系统未回显密码。该命令未集成到应用。所有测试热点均已停止。

0.9.6 默认让独立 Root 进程持有 [Android 仅本地热点请求](https://developer.android.com/reference/android/net/wifi/WifiManager.LocalOnlyHotspotReservation#getSoftApConfiguration())。X70 上两次从应用启动，系统均记录请求 UID 为 0，实际为 2462 MHz 和 5785 MHz 的 WPA2 热点。两次回调都核对了名称和密码，5 GHz 测试另将手工编辑的名称与运行页、系统记录交叉比对，三者一致。两次点停止后，热点和对应进程退出，原隧道仍在线。尚未用第二台设备验证扫码和密码入网。

Root 进程不显式调用通用停止接口。[AOSP 的停止逻辑](https://android.googlesource.com/platform/packages/modules/Wifi/+/refs/heads/main/service/java/com/android/server/wifi/WifiServiceImpl.java#3053)对 Root 调用执行全量停止，[进程退出回调](https://android.googlesource.com/platform/packages/modules/Wifi/+/refs/heads/main/service/java/com/android/server/wifi/WifiServiceImpl.java#368)则只注销该请求。该实现需要系统框架提供可用的 Root 运行环境，其他 ROM 尚未验证。

## 如何先检查

热点入口取决于设备是否具备蜂窝数据通信能力。X70 即使未插 SIM 卡或当前使用 Wi-Fi，左侧栏也有「热点桥接」。无蜂窝能力的设备没有热点导航、创建或桥接入口。实际接桥时仍须确认 WireGuard 通过蜂窝网络连接。

在「左侧栏 → 热点桥接」点「热点桥接预检」。允许 Root 读取状态即可。已有隧道可以继续运行，预检不启动或关闭热点，不释放 DHCP 租约，不发送试探报文，也不写系统设置、网络接口、路由或过滤规则。应用读取两次系统共享状态，两次读取之间等待约 550 毫秒。原始系统转储和计数器的行标识仅在原生进程内解析。

- 热点没开时仍显示可读的系统配置、协调器、硬件状态和 BPF 证据。未能获取目标网卡的检查会明确标注。没有检测到配置阻塞只意味着可以等待热点，实际接入还要重新检查。
- 已开热点时还核对单频 AP 的角色、系统共享接口、上行、驱动的站点授权信息、TC、TCX 和 XDP。只读检查不能证明数据路径隔离。只有连接阶段才会核对 WireGuard 的实际出口、安装会话规则并检验双向丢包。在线预检使用当前会话的随机动作标识核对四条规则，创建新会话时继续要求空闲的过滤位置。
- 从热点页启用桥接或启动勾选了自动桥接的专用热点时，应用会自动检查。拒绝、超时、检查结果异常或关闭弹窗都不会因本次检查而发起重连。旧版保存的桥接授权可以直接关闭。
- 首页的本机连接不触发热点预检。仅连接 WG 时保留当前网络。点「连接家庭网络」或在 WG 就绪后点「连接 VXLAN」，都会经 DHCP 获取家庭租约。除隧道入口等必要例外，手机全部 IPv4 经家庭网卡，使用 DHCP 下发的 DNS，阻止公网 IPv6 绕行。桥接终端各自申请上游租约。
- 预检成功不会替代运行时检查。未完成接管时，普通系统热点可能仍会分配手机侧地址、共享移动数据。请勿让不可信终端连接。

## 哪些控制项能改变什么

| 预检字段 | 含义和限制 |
| --- | --- |
| 硬件设置 | AOSP 开发者选项中的网络共享硬件加速对应 `Settings.Global.tether_offload_disabled`。值 1 表示请求禁用，0 表示允许，未设置取系统默认。厂商可能隐藏或改名。[设置控制器](https://android.googlesource.com/platform/packages/apps/Settings/+/android12-release/src/com/android/settings/development/TetheringHardwareAccelPreferenceController.java) |
| 硬件 HAL | `Offload HALs started` 表示已启动，不代表特定终端已经使用。未启动只描述当时的状态。AOSP 遇到 `Offload disabled` 时会直接返回，不再报告 HAL 运行态，因此界面写明“配置禁用，运行态未报告”。单独一个字段不足以允许桥接。[OffloadController](https://android.googlesource.com/platform/packages/modules/Connectivity/+/5760d14c085cbf226c9af605b036074198ee53a6/Tethering/src/com/android/networkstack/tethering/OffloadController.java#766) |
| BPF 覆盖项、配置 | AOSP 共享模块先看 DeviceConfig 的 `connectivity/override_tether_enable_bpf_offload`，再看系统资源 `config_tether_enable_bpf_offload`，缺省为开启。应用只读覆盖值和 `enableBpfOffload`。覆盖项无法读取、未设置、明确关闭是三种不同情况。[TetheringConfiguration](https://android.googlesource.com/platform/packages/modules/Connectivity/+/refs/heads/main/Tethering/src/com/android/networkstack/tethering/TetheringConfiguration.java#641) |
| BPF 协调器、轮询 | `mIsBpfEnabled` 是协调器初始化时读取的配置。仅改一个配置值不能证明运行中的协调器已经采用它。轮询状态反映是否监控共享接口。[BpfCoordinator 初始化](https://android.googlesource.com/platform/packages/modules/Connectivity/+/refs/heads/main/Tethering/src/com/android/networkstack/tethering/BpfCoordinator.java#518) |
| BPF 规则、流量 | 分别查看 IPv4 和 IPv6 的上行、下行规则。两次可比采样中同一行的收发字节数增长，表示观察到全系统共享计数增长，不能据此归因到某台终端。计数器重置、行变动或格式不可识别时保留未知。没有增长或空表不证明永远没有转发。[共享模块输出](https://android.googlesource.com/platform/packages/modules/Connectivity/+/refs/heads/main/Tethering/src/com/android/networkstack/tethering/BpfCoordinator.java#1299) |
| 接口过滤 | 只读检查经典 TC 过滤器、XDP 及 Linux 6.6 的 TCX 双向挂载数量。TC 上挂载 BPF 不能直接说明其用途。内核不支持查询或权限不足时会拒绝。程序没有装载、替换、删除系统 BPF 的操作。[Linux TCX 查询](https://github.com/torvalds/linux/blob/v6.6/kernel/bpf/tcx.c#L114-L131) |

普通共享热点适配的前提是设备管理者能在隔离环境中，通过设备厂商支持的方式让共享模块配置及协调器均报告关闭，排除冲突的覆盖项，并核实硬件禁用、四张 BPF 转发表为空以及目标接口未被占用。硬件加速开关单独无法做到这些。AOSP 的资源名和覆盖项不能保证适用于 X70 的厂商模块。此版本不写入 DeviceConfig，不重启系统服务，不尝试移除系统 TC/BPF。

## 为何单独检查 Root 预约

Android 的 [LocalOnlyHotspot](https://developer.android.com/develop/connectivity/wifi/localonlyhotspot) 不向终端提供系统互联网共享，但一个热点可能由多个应用共同持有。AOSP 的 [LocalHotspotState](https://android.googlesource.com/platform/packages/modules/Connectivity/+/b873e25ab4/Tethering/src/android/net/ip/IpServer.java#1261) 忽略共享上行切换，仍进入 [BaseServingState](https://android.googlesource.com/platform/packages/modules/Connectivity/+/b873e25ab4/Tethering/src/android/net/ip/IpServer.java#1170)，启动连接跟踪、IPv4 地址服务和 IPv6 初始化。识别到这种角色不能证明系统 DHCP 已隔离、热点由本应用独占或厂商转发已经停止。0.9.3 可按用户指令申请[带自定义配置的专用热点](hotspot-bridge.md)，检查系统返回的名称、WPA2 参数与频段。该版本只提供本地通信。

0.9.6 的另一次只读观察中，应用持有的 Root 专用热点为唯一正常的 `LocalHotspotState`。共享上行为 null，HAL 未启动。两个 BPF 开关均开启，四张转发表为空，连续采样的计数均为空。热点端口已有空 clsact，未见冲突挂载。WireGuard 端点使用独立蜂窝出口。这组状态可以进入 0.9.7 专用预检，仍需启动新版本并重新取得本次预约。旧版本的进程不会被接管。

按[专用模式操作步骤](hotspot-bridge.md)用 Root 创建热点，默认勾选「启动后自动桥接」。若旧版配置仍选择普通共享模式，需要先关闭原桥接。专用模式在身份过期或接口更换时锁定本次转发并撤销自有过滤，防止 wlan0 切回 Wi-Fi 客户端后被继续阻断。X70 驱动是否报告可靠的授权标志、是否有固件代答及原始套接字旁路仍待验证。

## 下一步需要的隔离实机证据

1. 获得单独的实机操作授权后，在独立测试 VLAN 和专用测试 VNI 上核对 X70 的 ROM、共享模块版本以及热点关闭、普通共享、仅本地热点三种状态。保持生产家庭网和现有手机隧道不参与。
2. 分别记录配置项、协调器、HAL、上行、真实 AP 接口与索引、站点授权、TC / TCX / XDP 挂载。确认厂商是否能提供可撤销的软件卸载控制方式。对仅本地热点还需证明受控的生命周期及接入授权。
3. 在不连家庭主网的条件下，用两台测试终端触发 DHCP、ARP、TCP、UDP、IPv6 和移动数据回落场景，同步核对无线侧、测试上游、蜂窝侧及硬件与软件计数。验证双 DHCP、家庭 DHCP 中断、断隧道、热点重建、休眠和角色变化均不会绕行。
4. 保留原系统过滤器与网络设置的对照快照。任何未知出口、系统抢答或规则归属不清都应停止试验。通过这些验证前，不能把模拟网络结果当作 X70 实机支持。

## 已有模拟验证记录

VM 301 在隔离命名空间中使用模拟 AP 和两台 veth 客户端。AOSP 格式样例与 X70 已知字段用于解析测试，未将样例当成实机转储。验证预检前后链路、地址、队列、过滤器不变，已有过滤器拒绝、当前会话标记匹配、错误标记拒绝、仅本地角色切换隔离、BPF 开启拒绝和原有多租约数据路径。Android 侧使用 Robolectric 与模拟 Root 管道。命令及 MTU 限制见[热点桥接验证记录](hotspot-bridge.md)。
