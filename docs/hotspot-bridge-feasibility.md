# X70 热点从家庭 DHCP 获取地址的可行性

2026-12-16 · 研究记录 · 未部署

**结论**　可以复用一条 WireGuard 内的 VXLAN，让手机和多个热点客户端各自向家庭路由器申请租约。Linux 隔离实验已经验证这段链路。X70 真实热点能否稳定转发、能否隔离 Android 自带的 DHCP 和 IPv6 路由通告，还要在独立测试网里确认。

## 预期效果

把热点的 Wi-Fi 接口和 VXLAN 的 TAP 接口接入同一个以太网桥。每台设备用连接热点时的 MAC 独立申请地址。家庭 DHCP 决定每份租约的 IP、掩码、网关和 DNS。手机无需为每台客户端另建 WireGuard Peer 或 VXLAN。

```text
热点客户端 A、B
      │ Wi-Fi
      ▼
X70 的 SoftAP ── 手机网桥 dltap0 ── 内部 TAP ── VXLAN over WireGuard
                      │                                  │
                 手机本机租约                       家庭端 VXLAN
                                                         │
                                            家庭网桥 ── DHCP 服务器
                                                 └── 家庭网关、其他设备
```

上图是建议拓扑。当前版本的 `dltap0` 自身就是 TAP。试验里把该名称留给手机网桥，把传输用 TAP 改用另一个名称。桥固定使用原手机 TAP 的 MAC，手机 DHCP 客户端、IP 和分流绑定在桥上。这样热点端口可以单独加入和退出。产品实现应在会话建立时就选好拓扑，不能假定可对已连接的 TAP 原地改名而不影响现有套接字。

透明桥接后，客户端按家庭网关和自己的 DNS 设置通信。当前 [会话脚本](../app/src/main/assets/session.sh) 的分流规则匹配 `iif lo`，DNS 重定向在 `OUTPUT` 上。手机的分流模式、DNS 重定向、IPv6 限制和本机流量记录不会自动完整覆盖桥接客户端。只转发 DHCP 而不处理 ARP 和后续双向单播，会出现拿到地址却找不到网关的情况。

## 实机只读核对

| 对象 | 现场证据 | 判断 |
| --- | --- | --- |
| X70 | Android 17，内核 6.6，Droid LAN 0.8.1。已启用 `CONFIG_BRIDGE`、TAP、WireGuard、TC ingress/egress、U32、BPF、GACT | 有实现所需的基础组件。未验证厂商驱动接受桥端口及实际过滤行为 |
| 现有隧道 | 手机租约为家庭网段的 /24 地址，`dlwg0` MTU 1420，`dltap0` MTU 1360 | 手机现有路径和 DHCP 可用 |
| 家庭路由器 | RB5009 的 X70 VXLAN 已加入家庭网桥，开启 MAC 学习、广播和未知单播转发，FDB 已学习到手机 MAC。VXLAN MTU 1500，网桥三层 MTU 1408 | 已有单客户端路径。实机多 MAC 仍待验证。无需先改整个家庭网桥 MTU |
| Android 热点 | 检查时没有运行热点。历史记录显示 `wlan0` 由 IpServer 管理，系统配置启用了 BPF 卸载 | 每次启动都要确认接口的 AP 角色和当前转发路径，不硬编码 `wlan0` |

X70 未启用 `BRIDGE_NETFILTER`、`BRIDGE_NF_EBTABLES` 和 `NF_TABLES`。普通 IP 层防火墙规则不能直接覆盖纯桥转发，参见 [Linux 网桥文档](https://docs.kernel.org/networking/bridge.html)。系统报告的 [Bridged AP](https://source.android.com/docs/core/connect/wifi-ap-ap-concurrency) 指多个无线 AP 的并发能力，不能据此判定单个 AP 能否桥到 TAP。

## 隔离实验

在 VM 301 使用独立网络、挂载和 PID 命名空间，没有把实验接口接到物理网。使用项目原版 [VXLAN 程序](../native/vxlan.c)、内核 WireGuard、Linux VXLAN 对端和 BusyBox DHCP。用同一个模拟 AP 端口后的两个虚拟以太网客户端模拟无线接入。该实验没有运行 Android 的 Wi-Fi 驱动、IpServer、蜂窝硬件卸载或 RouterOS。

### 地址与连通性

| 对象 | 模拟上游分配的地址 |
| --- | --- |
| 手机网桥 | 192.168.125.64/24 |
| 客户端 A | 192.168.125.56/24 |
| 客户端 B | 192.168.125.57/24 |

三份租约都来自 `192.168.125.1`，网关为 `192.168.125.254`，DNS 为 `198.18.0.2`。此处只验证 DHCP 选项，未验证模拟 DNS 解析或公网访问。上游在同一 VTEP 后学到三个不同的终端 MAC。家庭侧可主动访问三台设备，客户端能反向访问家庭侧。拆下模拟 AP 端口后，手机保持通畅，客户端失去家庭连通性。重新挂接后恢复。客户端重新申请租约时拿回原地址。

### 两个 DHCP 服务器同时应答

Android 热点通常由系统提供 IPv4 DHCP 和 NAT，参见 [AOSP Tethering](https://source.android.com/docs/core/ota/modular-system/tethering) 和 [IpServer](https://android.googlesource.com/platform/packages/modules/Connectivity/+/b873e25ab4/Tethering/src/android/net/ip/IpServer.java)。实验增加第二个 DHCP 服务模拟手机发地址，并在客户端与家庭侧分别观察应答。

| 条件 | 热点客户端看到的应答 | 家庭侧看到的应答 |
| --- | --- | --- |
| 直接桥接 | 家庭、手机两方 | 家庭、手机两方 |
| 按入口限制 DHCP 应答，家庭方向阻止下游服务器应答 | 仅家庭 | 仅家庭 |
| 保持过滤，暂停上游 DHCP，手机服务继续运行 | 无，新客户端没有拿到错误租约 | 无 |

实验用 Linux TC 验证了按端口限制应答的思路。真实手机应优先让系统只管理无线接入，或者在验证过滤能力后再接桥。必须覆盖单播和广播应答、续租、IPv6 RA、DHCPv6、客户端伪装 DHCP 服务、端口重建和硬件卸载路径。无法确认隔离时拒绝挂桥。发现隧道断开时先隔离热点端口，避免切回蜂窝出口或把本地服务暴露到家庭网。

### 大包与 MTU

以下为内层 IPv4 包总长，含 IP 和 UDP 头。设置 DF，每个方向每档尝试 3 次。表内计数是成功收到的数据报数。路径 MTU 已知后，部分大包在发送端就返回 `EMSGSIZE`。

| TAP 端口 MTU | 方向 | 1360 | 1370 | 1408 | 1500 |
| --- | --- | --- | --- | --- | --- |
| 1360 | 热点 → 家庭 | 3 | 0 | 0 | 0 |
| 1360 | 家庭 → 热点 | 3 | 3 | 0 | 0 |
| 1500 | 热点 → 家庭 | 3 | 3 | 3 | 3 |
| 1500 | 家庭 → 热点 | 3 | 3 | 0 | 0 |

手机桥自身 MTU 始终为 1360。WG 的 1420 字节减去 IPv4 VXLAN 封装的 50 字节，未带 VLAN 标签时有 1370 字节空间。TAP 端口调到 1500 后，上行的大包依靠外层分片通过。独立下行测试仍观测到 1370 的路径 MTU。不能仅凭 ping 成功或上行成功判断下行 UDP 可用。RouterOS 端的具体分片行为需要独立验证，参见 [MikroTik VXLAN 文档](https://manual.mikrotik.com/docs/bridging-and-switching/vxlan/)。

将两台模拟客户端的 MTU 手动限制为 1360 后，两台各自从热点侧、家庭侧发起 TCP 连接，四条连接都通过每方向 512 KiB 的内容比对。建议在隔离的热点地址池评估 [DHCP Option 26](https://www.rfc-editor.org/rfc/rfc2132.html#section-5.1) 并核对客户端实际 MTU。未验证客户端是否接受该选项。对忽略选项的设备需另测大包，仅调整 TCP MSS 无法解决 UDP 问题。

## 上机前的决策

1. 第一版建议提供显式、默认关闭的「热点桥接」。先用蜂窝承载隧道和单频热点，避免把家庭 Wi-Fi 接口当成 AP 接回同一广播域。切换已开热点时，已连接终端可能需要重新关联或续租。
2. 在独立测试网桥或 VLAN 上验证，只允许可信终端。确认家庭侧看不到手机或下游发出的 DHCP 服务器应答及未经允许的 IPv6 通告。检查出错、休眠、切换频段、热点重启和退出后都能恢复原有网络。
3. 用两台真实客户端验证家庭 DHCP 租约、MAC 学习、网关与 DNS、双向访问、续租、实际网页、视频与 UDP 大包。验证随热点端口上下线，手机自身租约、隧道和分流始终正常。通过后再考虑接入家庭主网。

## 实验留档

本轮只增加研究记录。手机、路由器和项目运行配置均未改动。项目源码与远端实验使用的 `native/vxlan.c` SHA-256 一致，为 `5eb664b1b9bbbe4618eda70241671f4c3298548c6fdb2625e6e79df7cac8f3bb`。隔离环境用 `cc -O2 -Wall -Wextra -Werror -std=c11` 编译该文件。实验曾调整测试脚本的命名空间选择和路径 MTU 缓存控制，表中列的是重跑后的结果。

MS-A2 和 VM 301 实验前均已在线。实验结束后没有遗留进程、临时挂载或测试密钥。VM 301 的项目共享缓存 `/var/tmp/sshh-build/droid-lan-main` 合计 1.5 GiB，其中多租约、MTU 和双 DHCP 实验分别位于 `bridge-lab.XUV6nsZe`、`bridge-lab.5x6y1Wkg` 和 `bridge-lab.BF6PdMwE`。截至检查时缓存计划于北京时间 2026-12-17 09:16:15 到期，已有的 VM 自动关机安排随最后一份缓存到期而顺延。后续构建可改变时间。可在 VM 中使用 `sshh-build-cache status` 查询，使用 `sshh-build-cache disarm-shutdown` 取消关机。未安排宿主机关机。
