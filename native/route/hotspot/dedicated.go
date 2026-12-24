package hotspot

import (
	"encoding/json"
	"errors"
	"os"
	"regexp"
	"strings"
	"time"
)

var upstreamLine = regexp.MustCompile(`(?m)^[ \t]*Current upstream interface\(s\):[ \t]*(.*)$`)
var upstreamWantedLine = regexp.MustCompile(`(?m)^[ \t]*Upstream wanted:[ \t]*(.*)$`)

// AOSP prints null before an upstream InterfaceSet is constructed and [] when
// mCurrentUpstreamIfaceSet is an empty InterfaceSet.
func noSharedUpstream(dump string) bool {
	u := single(upstreamLine, dump)
	if u != "null" && u != "[]" {
		return false
	}
	return !strings.Contains(dump, "Upstream wanted:") || single(upstreamWantedLine, dump) == "false"
}

// This gate is exclusively for an already bound RootAp. Global software
// offload capability can be enabled while this AP has no forwarding path.
// Neither the shared-hotspot gate nor an unowned LOHS can use this path.
func localStateOK(dump, ap string, d diagnosis) error {
	dump = currentDump(dump)
	switch {
	case ap == "" || single(localAP, dump) != ap || strings.Count(dump, " - LocalHotspotState") != 1 ||
		strings.Contains(dump, " - TetheredState") || d.Radio != "仅本地热点":
		return errors.New("未确认唯一且正常的专用热点")
	case !noSharedUpstream(dump) || d.Uplink != "当前无共享上行":
		return errors.New("未确认专用热点无共享上行")
	case (d.Hardware != "系统默认" && d.Hardware != "允许" && d.Hardware != "已禁用") || d.HAL != "当前未启动":
		return errors.New("未确认硬件卸载设置及 HAL 未启动")
	case (d.Config != enabled && d.Config != disabled) || d.Config != d.Coordinator:
		return errors.New("无法确认共享 BPF 配置和协调器状态一致")
	case d.Rules != noRules || strings.Count(dump, "Forwarding rules:") != 1:
		return errors.New("未确认共享 BPF 四张转发表均为空")
	case strings.Count(dump, "BPF stats:") != 1 || byteCounts(dump) == nil ||
		(d.Bytes != emptyStats && d.Bytes != stableStats):
		return errors.New("共享 BPF 计数变化或无法核实")
	}
	return nil
}

func localTetherOK(dump, ap, route string, d diagnosis) error {
	if err := localStateOK(dump, ap, d); err != nil {
		return err
	}
	if !cell.MatchString(route) || route == ap {
		return errors.New("未确认 WireGuard 使用独立蜂窝出口")
	}
	return nil
}

type localSurvey struct {
	binding *localBinding
	last    string
	prior   diagnosis
	at      time.Time
}

// Keep consecutive samples across live checks so a counter increase between
// two checks cannot disappear into the next baseline. Only the scanner owns
// this state. A failed check needs a fresh pair before forwarding can resume.
func (s *localSurvey) scan(preflight bool, current int, endpoint string) (radio, diagnosis, error) {
	first, initial := s.last, s.prior
	s.last = ""
	if time.Since(s.at) > 3*time.Second {
		first = ""
	}
	for {
		dump, d := tetherSnapshot(preflight)
		r, err := wirelessRole()
		if err != nil {
			if !errors.Is(err, noAP) {
				// A conflicting STA or a failed scan alone does not establish
				// that the protected AP is gone. Keep its quarantine in place.
				return radio{index: s.binding.index, name: s.binding.name}, d, err
			}
			return r, d, errRadio
		}
		if err = s.binding.check(r); err != nil {
			return r, d, err
		}
		if preflight {
			if _, err = checkPort(r, current); err != nil {
				d.Hooks = "已占用或无法确认"
				return r, d, err
			}
			d.Hooks = "未见 TC、TCX 或 XDP 挂载"
			if current > 0 {
				d.Hooks = "已核对本会话的隔离规则"
			}
		}
		if err = stations(&r); err != nil {
			return r, d, err
		}
		if first == "" {
			if dump == "" {
				return r, d, errors.New("无法读取专用热点状态")
			}
			first, initial = dump, d
			time.Sleep(550 * time.Millisecond)
			continue
		}
		d.Bytes = localChanges(first, dump)
		initial.Bytes = d.Bytes
		if err = localStateOK(first, r.name, initial); err != nil {
			return r, d, err
		}
		if initial.Config != d.Config || initial.Hardware != d.Hardware || initial.Polling != d.Polling {
			return r, d, errors.New("两次采样期间共享卸载状态发生变化")
		}
		if preflight {
			err = localStateOK(dump, r.name, d)
		} else {
			var via string
			via, err = endpointRoute(endpoint)
			if err == nil {
				err = localTetherOK(dump, r.name, via, d)
			}
		}
		if err != nil {
			return r, d, err
		}
		s.last, s.prior, s.at = dump, d, time.Now()
		return r, d, nil
	}
}

func DiagnoseLocal() error {
	if os.Geteuid() != 0 {
		return errors.New("需要 Root 读取热点状态")
	}
	owner, token, err := readOwner(os.Stdin, true)
	var d diagnosis
	if err == nil {
		var survey localSurvey
		survey.binding, err = owner.bind()
		if err == nil {
			_, d, err = survey.scan(true, token, "")
		}
	}
	if err != nil {
		d.Status, d.Reason = "blocked", err.Error()
	} else {
		d.Status, d.Radio = "candidate", "已匹配本次 Root 专用热点"
		d.Reason = "只读检查通过。连接时仍须核实蜂窝出口与双向隔离"
	}
	return json.NewEncoder(os.Stdout).Encode(d)
}
