package main

import (
	"context"
	"errors"
	"fmt"
	"os/exec"
	"strings"
	"sync"
	"time"
)

type device struct {
	Serial    string `json:"serial"`
	State     string `json:"state"`
	Transport string `json:"transport_id,omitempty"`
}
type inventory struct {
	Devices []device `json:"devices"`
	Pinned  string   `json:"pinned_serial"`
}
type bridge struct {
	mu          sync.Mutex
	serial      string
	explicit    bool
	adb         string
	nativeShell string
	su          string
	approve     func(context.Context, string, string) error
	busy        chan struct{}
}

func newBridge(serial string) *bridge {
	return &bridge{serial: serial, explicit: serial != "", adb: "adb", nativeShell: "/system/bin/sh", su: "su", busy: make(chan struct{}, 1)}
}

func (b *bridge) list(ctx context.Context) (inventory, error) {
	ctx, cancel := context.WithTimeout(ctx, 8*time.Second)
	defer cancel()
	if _, err := exec.LookPath(b.adb); err != nil {
		return inventory{}, errors.New("adb missing: install Android platform-tools, or run pkg install android-tools in Termux")
	}
	r, err := run(ctx, false, b.adb, "devices", "-l")
	if err != nil {
		return inventory{}, err
	}
	if r.failed() || r.Truncated {
		return inventory{}, fmt.Errorf("adb devices failed or output incomplete: %s", strings.TrimSpace(r.Stderr))
	}
	lines := strings.Split(strings.TrimSpace(r.Stdout), "\n")
	if !strings.HasPrefix(lines[0], "List of devices attached") {
		return inventory{}, errors.New("unexpected adb devices output")
	}
	list := make([]device, 0)
	for _, line := range lines[1:] {
		if strings.TrimSpace(line) == "" {
			continue
		}
		f := strings.Fields(line)
		if len(f) < 2 {
			return inventory{}, errors.New("malformed adb devices entry")
		}
		entry := device{Serial: f[0], State: f[1]}
		for _, field := range f[2:] {
			if id, ok := strings.CutPrefix(field, "transport_id:"); ok {
				entry.Transport = id
			}
		}
		list = append(list, entry)
	}
	b.mu.Lock()
	defer b.mu.Unlock()
	return inventory{Devices: list, Pinned: b.serial}, nil
}

// Bind the first unambiguous device for the entire process lifetime.
// Reconnecting a different phone must never retarget a live MCP client.
func (b *bridge) selectDevice(ctx context.Context) (device, error) {
	inv, err := b.list(ctx)
	if err != nil {
		return device{}, err
	}
	b.mu.Lock()
	defer b.mu.Unlock()
	if !b.explicit {
		switch len(inv.Devices) {
		case 0:
			return device{}, errors.New("no adb device: pair and connect in Wireless debugging, or authorize USB debugging")
		case 1:
		default:
			return device{}, errors.New("multiple adb devices: restart with --serial SERIAL from adb devices -l")
		}
	}
	for _, d := range inv.Devices {
		if b.serial != "" && d.Serial != b.serial {
			continue
		}
		if d.State != "device" {
			return device{}, fmt.Errorf("adb state %q: unlock and authorize this phone or reconnect", d.State)
		}
		b.serial = d.Serial
		return d, nil
	}
	return device{}, errors.New("pinned adb device absent; check adb devices -l and restart with the correct --serial if the port changed")
}

func (b *bridge) execute(ctx context.Context, kind string, in commandInput) (result, error) {
	duration, err := in.validate()
	if err != nil {
		return result{}, err
	}
	select {
	case b.busy <- struct{}{}:
		defer func() { <-b.busy }()
	default:
		return result{}, errors.New("another command is in progress; wait for its result")
	}
	var file string
	var args []string
	label := kind
	var chosen device
	switch kind {
	case "adb_shell":
		chosen, err = b.selectDevice(ctx)
		if err != nil {
			return result{}, err
		}
		label += " " + chosen.Serial
		file = b.adb
		args = []string{"-s", chosen.Serial, "shell", "-n", "-T", in.Command}
	case "android_shell":
		file = b.nativeShell
		args = []string{"-c", in.Command}
	case "root_shell":
		file = b.su
		if file == "su" {
			file = locateSU()
			if file == "" {
				return result{}, errors.New("cannot locate su; verify Magisk and this terminal’s permissions")
			}
		}
		args = []string{"-c", in.Command}
	default:
		return result{}, errors.New("unknown execution mode")
	}
	if b.approve != nil {
		if err = b.approve(ctx, label, in.Command); err != nil {
			return result{}, err
		}
		if kind == "adb_shell" {
			latest, err := b.selectDevice(ctx)
			if err != nil {
				return result{}, err
			}
			if latest != chosen {
				return result{}, errors.New("adb connection changed during approval; verify the device and request again")
			}
		}
	}
	if err := ctx.Err(); err != nil {
		return result{}, err
	}
	ctx, cancel := context.WithTimeout(ctx, duration)
	defer cancel()
	return run(ctx, kind != "adb_shell", file, args...)
}

// Search the same system locations as Termux's su wrapper, then its PATH.
// Discovery never executes su or triggers a permission request.
func locateSU() string {
	for _, path := range []string{"/debug_ramdisk/su", "/sbin/su", "/system/sbin/su", "/system/bin/su", "/system/xbin/su", "/su/bin/su", "/magisk/.core/bin/su", "su"} {
		if p, err := exec.LookPath(path); err == nil {
			return p
		}
	}
	return ""
}
