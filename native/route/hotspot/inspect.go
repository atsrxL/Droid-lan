package hotspot

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"regexp"
	"strings"
	"time"
)

// Keep setting values separate from observations. Only fixed labels cross the
// root pipe: never publish the dump, rule destinations or client identifiers.
const (
	unknown  = "未知"
	enabled  = "开启"
	disabled = "关闭"
	noRules  = "四张转发表均为空（仅当前快照）"
	hasRules = "检测到共享转发规则，未判断具体终端流量"
)

type diagnosis struct {
	Status, Reason                                       string
	Config, Coordinator, Override, Polling, Rules, Bytes string
	Hardware, HAL, Radio, Hooks, Uplink                  string
}

var configFlag = regexp.MustCompile(`(?m)^[ \t]*enableBpfOffload:[ \t]*([^\s]+)[ \t]*$`)
var coordinatorFlag = regexp.MustCompile(`(?m)^[ \t]*mIsBpfEnabled:[ \t]*([^\s]+)[ \t]*$`)
var polling = regexp.MustCompile(`(?m)^[ \t]*Polling (not started|started)[ \t]*$`)
var halBlock = regexp.MustCompile(`(?m)^[ \t]*Hardware offload:[ \t]*\n[ \t]*([^\n]+)$`)
var logStart = regexp.MustCompile(`(?m)^[ \t]*Log:[ \t]*$`)
var halStatus = regexp.MustCompile(`(?m)^[ \t]*Offload (?:disabled|HALs (?:not )?started)[ \t]*$`)
var localLine = regexp.MustCompile(`(?m)^[ \t]*[a-zA-Z0-9_.-]+ - LocalHotspotState - lastError = [0-9]+[ \t]*$`)
var ruleHeader = regexp.MustCompile(`^IPv([46]) (Upstream|Downstream):`)
var ruleRow = regexp.MustCompile(`[0-9]+\([^)]*\).* -> `)

func single(re *regexp.Regexp, dump string) string {
	rows := re.FindAllStringSubmatch(dump, -1)
	if len(rows) != 1 {
		return ""
	}
	return strings.TrimSpace(rows[0][1])
}
func flag(s string) string {
	switch s {
	case "true":
		return enabled
	case "false":
		return disabled
	}
	return unknown
}

// The presence of a rule is evidence of installed state, not proof that a
// flow hit it. A missing, truncated or unfamiliar format never proves absence.
func forwarding(dump string) string {
	_, rules, ok := strings.Cut(dump, "Forwarding rules:")
	if !ok {
		return unknown
	}
	rules, _, ok = strings.Cut(rules, "Device map:")
	if !ok || strings.Contains(rules, "Forwarding rules:") {
		return unknown
	}
	seen := map[string]bool{}
	section := ""
	for _, row := range strings.Split(rules, "\n") {
		row = strings.TrimSpace(row)
		if row == "" {
			continue
		}
		if h := ruleHeader.FindStringSubmatch(row); h != nil {
			section = h[1] + strings.ToLower(h[2])
			if _, dup := seen[section]; dup {
				return unknown
			}
			seen[section] = false
			continue
		}
		if ruleRow.MatchString(row) {
			return hasRules
		}
		if section == "" {
			continue
		}
		if seen[section] || !(strings.HasPrefix(section, "4") && row == "No rules" || strings.HasPrefix(section, "6") && row == "No IPv6 "+section[1:]+" rules") {
			return unknown
		}
		seen[section] = true
	}
	if len(seen) != 4 {
		return unknown
	}
	for _, empty := range seen {
		if !empty {
			return unknown
		}
	}
	return noRules
}

func currentDump(dump string) string {
	if pos := logStart.FindStringIndex(dump); pos != nil {
		return dump[:pos[0]]
	}
	return dump
}

func evidence(dump, setting, override string) diagnosis {
	dump = currentDump(dump)
	d := diagnosis{Config: flag(single(configFlag, dump)), Coordinator: flag(single(coordinatorFlag, dump)),
		Override: flag(strings.TrimSpace(override)), Polling: unknown, Rules: forwarding(dump), Hardware: unknown, HAL: unknown, Radio: unknown, Hooks: "无可核验接口", Uplink: unknown}
	if strings.TrimSpace(override) == "null" {
		d.Override = "未设置"
	}
	switch single(polling, dump) {
	case "started":
		d.Polling = "正在轮询（不代表有转发）"
	case "not started":
		d.Polling = "未轮询"
	}
	switch strings.TrimSpace(setting) {
	case "1":
		d.Hardware = "已禁用"
	case "0":
		d.Hardware = "允许"
	case "null":
		d.Hardware = "系统默认"
	}
	if len(halStatus.FindAllStringIndex(dump, -1)) == 1 {
		switch single(halBlock, dump) {
		case "Offload disabled":
			d.HAL = "配置禁用，运行态未报告"
		case "Offload HALs started":
			d.HAL = "已启动（流量未知）"
		case "Offload HALs not started":
			d.HAL = "当前未启动"
		}
	}
	if dump != "" {
		if localLine.MatchString(dump) {
			d.Radio = "仅本地热点"
		} else if tetherLine.MatchString(dump) {
			d.Radio = "共享热点"
		}
		m := current.FindAllStringSubmatch(dump, -1)
		if len(m) == 1 {
			d.Uplink = "蜂窝接口"
			for _, v := range strings.Split(m[0][1], ",") {
				if !cell.MatchString(strings.TrimSpace(v)) {
					d.Uplink = "含非蜂窝或未知接口"
				}
			}
		} else if strings.Contains(dump, "Current upstream interface(s): null") {
			d.Uplink = "当前无共享上行"
		}
	}
	return d
}

func (d diagnosis) blocker() string {
	switch {
	case d.Radio == "仅本地热点":
		return "仅本地热点仍由系统管理地址，未验证独立隔离，禁止接桥"
	case d.Bytes == growing:
		return "观测到系统共享 BPF 字节数增长，不能确认热点已隔离"
	case d.Coordinator == enabled || d.Config == enabled:
		return "系统共享的 BPF 配置开启。关闭硬件加速不会关闭这项软件配置"
	case d.Coordinator != disabled || d.Config != disabled:
		return "无法同时确认 BPF 服务配置和协调器已关闭"
	case d.Override == enabled:
		return "BPF 覆盖项仍开启，系统配置可能发生变化"
	case d.Rules == hasRules:
		return "仍检测到共享转发规则，请在隔离网络核实卸载状态"
	case d.Rules != noRules:
		return "无法完整核实 BPF 的 IPv4 和 IPv6 转发表"
	case d.Hardware != "已禁用" || d.HAL != "配置禁用，运行态未报告":
		return "未同时确认硬件卸载设置和服务禁用。HAL 未启动不能证明隔离"
	}
	return ""
}

func tetherSnapshot(preflight bool) (string, diagnosis) {
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	read := func(name string, args ...string) string {
		cmd := exec.CommandContext(ctx, "/system/bin/"+name, args...)
		cmd.WaitDelay = 250 * time.Millisecond
		b, err := cmd.Output()
		if err != nil {
			return ""
		}
		return strings.TrimSpace(strings.ReplaceAll(string(b), "\r\n", "\n"))
	}
	dump := currentDump(read("dumpsys", "-t", "1", "tethering", "--short"))
	setting := read("settings", "get", "global", "tether_offload_disabled")
	var override string
	if preflight {
		override = read("device_config", "get", "connectivity", "override_tether_enable_bpf_offload")
	}
	return dump, evidence(dump, setting, override)
}

// The startup decision is intentionally weaker than permission to forward.
// No interface, qdisc, DHCP lease or system setting is created by this command.
func inspect(dump string, d diagnosis, r radio, radioErr, hookErr error) diagnosis {
	d.Status = "blocked"
	d.Reason = d.blocker()
	if r.index > 0 && radioErr == nil {
		if hookErr != nil {
			d.Hooks = "已占用或无法确认 · " + hookErr.Error()
		} else {
			d.Hooks = "未见 TC、TCX 或 XDP 挂载"
		}
		if d.Radio == "共享热点" && len(tetherLine.FindAllStringSubmatch(dump, -1)) == 1 && tetherLine.FindStringSubmatch(dump)[1] == r.name {
			d.Radio = "已匹配共享热点"
		}
	}
	if errors.Is(radioErr, noAP) && d.Radio == unknown {
		d.Radio = "当前没有 SoftAP"
	}
	if d.Reason != "" {
		return d
	}
	switch {
	case errors.Is(radioErr, noAP) && d.Radio == "当前没有 SoftAP":
		d.Status = "waiting"
		d.Reason = "热点未开启。当前只核对了卸载配置，开启后仍需检查接口、上行及实际隔离"
	case radioErr != nil:
		d.Reason = radioErr.Error()
	case d.Radio != "已匹配共享热点":
		d.Reason = "无线角色与共享接口未匹配"
	case d.Uplink != "蜂窝接口":
		d.Reason = "未确认独立的蜂窝共享上行"
	case hookErr != nil:
		d.Reason = "接口已有过滤或无法核验，未修改现有规则"
	default:
		d.Status = "candidate"
		d.Reason = "只读检查未发现阻塞。连接时还要验证隧道出口与双向隔离"
	}
	return d
}

func Diagnose() error {
	if os.Geteuid() != 0 {
		return errors.New("需要 Root 读取热点状态")
	}
	var current int
	// The UI passes only a numeric session tag on stdin, never client data.
	if in, err := os.Stdin.Stat(); err == nil && in.Mode()&os.ModeCharDevice == 0 {
		if _, err = fmt.Fscan(os.Stdin, &current); err != nil {
			current = 0
		}
	}
	first, initial := tetherSnapshot(false)
	time.Sleep(550 * time.Millisecond)
	dump, d := tetherSnapshot(true)
	d.Bytes = changes(first, dump)
	r, err := wirelessRole()
	var hooks error
	if err == nil {
		_, hooks = checkPort(r, current)
		if err = stations(&r); err != nil {
			d.Radio = "无法确认终端授权"
		}
	}
	result := inspect(dump, d, r, err, hooks)
	if current > 0 && err == nil && hooks == nil {
		result.Hooks = "已核对本会话的隔离规则"
	}
	if result.Status != "blocked" && (initial.blocker() != "" || initial.Radio != d.Radio || initial.Uplink != d.Uplink) {
		result.Status = "blocked"
		result.Reason = "两次采样之间共享状态变化或不可用，请稳定后复查"
	}
	return json.NewEncoder(os.Stdout).Encode(result)
}
