package main

import (
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
	"time"

	"golang.org/x/sys/unix"
)

// Only the session supervisor changes into this random root-only directory.
// A PID alone is not proof of ownership after a crash or reboot.
func claimSession(parent string) error {
	dir, err := os.Getwd()
	if err != nil {
		return err
	}
	n, err := strconv.Atoi(parent)
	if err != nil || n < 2 || n != os.Getppid() {
		return errors.New("无法确认连接进程")
	}
	boot, err := os.ReadFile("/proc/sys/kernel/random/boot_id")
	if err != nil {
		return err
	}
	if base := filepath.Base(dir); len(base) < 10 || base[len(base)-9] != '.' {
		return errors.New("会话目录无效")
	}
	prefix := dir[:len(dir)-8]
	// Serialize discovery and publication, without a lock inherited by helpers.
	lock, err := os.OpenFile(prefix+"lock", os.O_CREATE|os.O_WRONLY|unix.O_NOFOLLOW, 0600)
	if err != nil {
		return err
	}
	defer lock.Close()
	if err = unix.Flock(int(lock.Fd()), unix.LOCK_EX|unix.LOCK_NB); err != nil {
		return errors.New("另一个连接正在启动")
	}
	paths, err := filepath.Glob(prefix + "????????")
	if err != nil {
		return err
	}
	var stale []string
	for _, path := range paths {
		if path == dir {
			continue
		}
		info, e := os.Lstat(path)
		if e != nil || !info.IsDir() || info.Mode().Perm() != 0700 || info.Sys().(*syscall.Stat_t).Uid != 0 {
			continue
		}
		raw, e := os.ReadFile(filepath.Join(path, "supervisor"))
		if e != nil {
			continue
		}
		f := strings.Fields(string(raw))
		if len(f) != 2 {
			continue
		}
		pid, e := strconv.Atoi(f[0])
		if e != nil || pid < 2 {
			continue
		}
		if f[1] != strings.TrimSpace(string(boot)) {
			// Kernel resources never survive a reboot. Do not replay delete operations.
			if err = os.RemoveAll(path); err != nil {
				return err
			}
			continue
		}
		cwd, e := os.Readlink("/proc/" + f[0] + "/cwd")
		if cwd == path || e != nil && !os.IsNotExist(e) {
			return errors.New("旧连接仍在运行，请先断开后重试")
		}
		stale = append(stale, path)
	}
	if err = os.WriteFile("supervisor", append([]byte(parent+" "), boot...), 0600); err != nil {
		return err
	}
	for _, path := range stale {
		fmt.Println(path)
	}
	return nil
}

// A killed supervisor can leave a TAP open in one of its helpers. Pin each
// process before checking both its working directory and executable, so a
// recycled PID cannot receive the signal. Never kill by name or pidfile alone.
func drainHelpers() error {
	dir, err := os.Getwd()
	if err != nil {
		return err
	}
	procs, err := os.ReadDir("/proc")
	if err != nil {
		return err
	}
	var poll []unix.PollFd
	for _, p := range procs {
		pid, e := strconv.Atoi(p.Name())
		if e != nil || pid < 2 || pid == os.Getpid() {
			continue
		}
		path := "/proc/" + p.Name()
		cwd, _ := os.Readlink(path + "/cwd")
		if cwd != dir && cwd != dir+"/41981" && cwd != dir+"/41982" {
			continue
		}
		exe, _ := os.Readlink(path + "/exe")
		switch filepath.Base(strings.TrimSuffix(exe, " (deleted)")) {
		case "libdroute.so", "libvxlan.so", "busybox":
		default:
			continue
		}
		fd, e := unix.PidfdOpen(pid, 0)
		if e == unix.ESRCH {
			continue
		}
		if e != nil {
			return e
		}
		defer unix.Close(fd)
		if check, _ := os.Readlink(path + "/cwd"); check != cwd {
			continue
		}
		if check, _ := os.Readlink(path + "/exe"); check != exe {
			continue
		}
		if e = unix.PidfdSendSignal(fd, unix.SIGTERM, nil, 0); e != nil && e != unix.ESRCH {
			return e
		}
		poll = append(poll, unix.PollFd{Fd: int32(fd), Events: unix.POLLIN})
	}
	until := time.Now().Add(2 * time.Second)
	for len(poll) > 0 {
		n, e := unix.Poll(poll, 100)
		if e != nil && e != unix.EINTR {
			return e
		}
		if n == len(poll) {
			return nil
		}
		if time.Now().After(until) {
			return errors.New("旧连接组件尚未退出")
		}
		for i := len(poll) - 1; i >= 0; i-- {
			if poll[i].Revents != 0 {
				poll = append(poll[:i], poll[i+1:]...)
			}
		}
	}
	return nil
}
