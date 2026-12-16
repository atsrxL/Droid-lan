# Droid LAN 0.9.10 专用热点发布审查

2026-12-16。以已发布的 `a9ac4ed` 为起点，审查 `175b830` 和 `fc394d4` 两次提交共 21 个文件及相关调用链。重点是本机记忆、Root 专用热点自动桥接和手机隧道的生命周期。保留了独立的系统共享桥接检查。行号以 `fc394d4` 为准。

## 讨论与表决

Astra 和 Neon 分别完成一轮独立审查、一轮交叉质疑和提案。主线程在 VM301 复现关键路径，先记录自己的票，再向四席发相同候选。五方各一票，至少三票胜出。13 组中采纳 12 组，1 组重投后维持原状。没有确认 P0。实际问题归并为 6 组 P1、5 组 P2、1 组 P3，另有 1 组未证实的 P2 候选。

下表的票序为主线程、Codex gpt-6.3-astra（ultra，priority Fast）、BPA gemini-4-neon（xhigh）、BPA claude-opus-5-5（high）、OMP google-ai-ultra/gemini-4-carbon（high）。A 和 B 分别为 Astra 和 Neon 的方案。「同」表示两席共同提案，「合」表示融合方案，「留」表示维持原状。双方判断列按 Astra、Neon 排列。投票参考权重为正确性及根因 35%、简洁性 25%、可维护性 15%、回归风险 15%、性能和资源 10%。

| 问题 | 原位置及证据 | 双方判断 | 五票 | 决定与理由 |
|---|---|---|---|---|
| 01 A1 P1 | LocalApPanel.java 111–138。异步加载表单时窗口留有禁止输入法的标志 | 同意 / 同意 | A A A A A | 只清实测的 ALT_FOCUSABLE_IM，保留防截屏及其他焦点行为。 |
| 02 A2 P1 | LocalApService.java 185–190、TunnelService.java 95–114。手动断开后收到排队重连 | 同意 / 同意 | A A B A A | 自动命令使用一次性编号。断开作废旧编号，主动切换仍可覆盖回家暂停。布尔锁挡不住下一次启动后的旧命令。 |
| 03 A3 P1 | LocalApService.java 193–215、TunnelService.java 280、540。重连时停热点或划掉任务 | 同意 / 同意 | A A A A A | 保护接管中的预约。只有同配置、旧手机隧道清理成功且未手动断开时，才恢复原生效参数。 |
| 04 M2/B3 P1 | LocalApService.java 175–191。首次投递前已写盘，取消后手机仍被要求开热点 | 同意 / 同意 | 同 同 同 同 同 | 暂时使用本次授权。同配置同预约首次报告 ready 或 active 后再持久化。保留原有成功授权。 |
| 05 B1 P1 | TunnelService.java 92–112、LocalApService.java 104、237。排队取消和身份失效两种冷启动均未发前台通知 | 需核平台 / 认为有崩溃风险 | 合 合 合 合 合 | 两个服务都先履行前台启动义务再结束。确认了生命周期缺口，未在 X70 复现实机崩溃。 |
| 06 A4/A5/M1/B2 P1 | HotspotPanel.java 48–51、111–143，LocalApPanel.java 51–76。错误覆盖新配置、手动成功或待关闭操作 | 同意 / 同意 | 合 合 合 合 合 | 按配置和预约识别错误，拒绝覆盖系统共享，成功或关闭时清错，让待关闭操作优先。 |
| 07 A6 P2 | Profile.java 68–71、LocalApSettings.java 36–38、LocalApPanel.java 157。模拟写入失败时内存已更新 | 同意 / 同意 | 同 同 同 同 同 | 恢复原开关和密文对。忘记操作也在串行线程确认提交结果。 |
| 08 A7 P2 | LocalApService.java 111–116、193–198。结束预约后长检查进程仍存活 | 同意 / 同意 | 同 同 同 同 同 | 取消时中断探针，利用既有 finally 退出进程并丢弃旧回调。 |
| 09 M3/B4 P2 | 四画板约 1204 行、HotspotPanel.java 151。旧预约误禁仅本地二维码并误报系统共享 | 同意 / 同意 | 同 同 同 同 同 | 只考虑仍有效的绑定，以及已生效或已选择的共享模式。 |
| 10 B5 待证 | HotspotCheck.java 32、TunnelService.java 21。后台读取 activeOwner | 未证实 / 建议 volatile | B A B 留 留 → 留 留 B 留 留 | 线程启动保障初始可见性。单个 volatile 不能保证跨字段一致，快照也会过时。只读预检后另有身份复核和原生准入，无业务故障证据，重投 4 比 1 维持现状。 |
| 11 B6 P2 | CanvasUiTest.java 116–118。推进虚拟时间无法确保异步表单已填充 | 同意 / 同意 | 同 同 同 同 同 | 等待「仅保存」实际出现再截图。 |
| 12 M4 P2 | tests/hotspot.sh 210、366 等。抓到生产端退出码 141，grep 返回 0 | 同意 / 同意 | 同 同 同 同 同 | 完整读取 TC、FDB 输出，保留 pipefail。另一次接口重建检查未定位，不按推测修改。 |
| 13 A8/B7 P3 | LocalApService.java 143、250，HotspotPanel.java 127，四画板约 825 行 | 同意 / 同意 | 同 同 同 同 同 | 合并 READY 刷新，移除被覆盖或已失效的文案，统一默认自动桥接。 |

平台依据来自 AOSP 的 [对话框输入法判断](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/core/java/com/android/internal/app/AlertController.java#709)、[前台服务提前销毁处理](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/services/core/java/com/android/server/am/ActiveServices.java#6350)及 [SharedPreferences 提交顺序](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/core/java/android/app/SharedPreferencesImpl.java#607)。厂商实现和实际触屏表现需要在目标机复核。

## 验证记录

运行环境为 MS-A2 的 VM301。Android APK 使用 API 37 构建，Robolectric 使用 API 35，Root 预约由测试替身提供。主线程执行构建和测试，评审席位只读。

- 基线有 13 个定向用例复现窗口标志、失效重连、手机恢复、重试覆盖、配置持久化、取消进程和前台通知问题。另在修复过程中人为延迟 DHCP，发现临时授权被误判为待应用，已补上等待期禁用二维码和无误报检查。
- `bash build.sh`、`bash tests/host.sh`、`bash tests/android.sh`，核对版本、签名证书和 16 KiB 对齐。
- `bash tests/hotspot.sh --local`、`bash tests/hotspot.sh`、`bash tests/tunnel.sh --hotspot`。两类热点、独立租约、多 MAC、双向 TCP、双 DHCP 隔离、IPv6 抑制、上游故障、异常清理和四种分流均通过。模拟端到端大 UDP 下行仍有限制，带 DF 的 IPv4 包长 1360、1370 各 3/3，1408、1500 各 0/3。建议客户端 MTU 不超过 1360。
- `bash tests/traffic.sh --android` 和 `bash tests/tunnel.sh --android` 分别用实际网络流量及隔离的 WireGuard、VXLAN 和 DHCP 验证观察器和 Android 界面联动。
- 在未变动的原生基线上执行 `go test -count=1 ./...` 和 `bash tests/routes.sh`。另用 Node 提取四份自包含画板的脚本，检查语法和保存、自动、本地、重试、二维码场景。三份画板存在与此次热点改动无关的重复标识，保留原有批注锚点。
- 未安装到手机，未操作真实热点或生产网络。仍需隔离实机核对输入法、系统通知时序、无线驱动、固件和卸载路径。参见[实机验收条件](hotspot-x70.md)。

## 修复后复审

第一轮两席均返回 FAIL。主线程在 VM301 复现了以下三个问题，并把回归用例加入 `LiveSettingsTest.java` 和 `fake-su`。

| 提出方 | 复现条件 | 修复与回归 |
|---|---|---|
| Astra，04 | 首次就绪前接口失效，点击重连会退出桥接 | 把本次临时授权纳入重连判断。验证重试仍绑定同一预约，并在就绪后记忆。 |
| Astra，06 | 主线程积压时连续收到活动和丢失报告，旧终端重新出现 | 由管道读取线程按接收顺序更新状态，主线程只负责确认授权，写入前再核对就绪状态。 |
| Neon，06 | 旧专用隧道还在，重建本地热点后预检失败，重试误触关闭 | 展示和点击共用相同条件，用第二个预约身份验证重试路径。 |

第二轮 Astra 与 Neon 均返回 **PASS**。两席检查的 18 个文件相对 `fc394d4` 的二进制差异 SHA-256 为 `460b9694a0c862db32be080841c2c48a3222c79635b3474cd81ca80326322519`，不含本报告。本机与构建机这 18 个文件的内容摘要一致。最终 Android 模拟测试 88/88 通过，两个网络联动测试分别通过，系统共享热点脚本连续三次通过。更早一次接口重建检查失败未复现，未更改该检查。

签名包为 `DroidLAN-0.9.10-experimental.apk`，版本号 24，大小 4,778,127 字节。APK SHA-256 为 `afe496380e54288c3b73bf1c0d5adf952fa5d11b5fa2b03a008c1a4608e9d4b1`。签名证书 SHA-256 为 `70b05156ecead1b6147e02d294bf1c52009a95a3d24bf770b539775c2275fa3a`。
