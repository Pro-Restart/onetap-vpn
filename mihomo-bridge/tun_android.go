//go:build android && cmfa && with_gvisor

package mihomo

import (
	"github.com/metacubex/mihomo/listener/config"
	"github.com/metacubex/mihomo/listener/sing_tun"
	"github.com/metacubex/mihomo/tunnel"
	"golang.org/x/sys/unix"
)

func startTUN(cfg config.Tun, fd int) (func() error, error) {
	// Descriptor zero is Mihomo's sentinel for creating its own interface.
	// Duplicate above the standard streams and keep Android's FD untouched.
	if fd < 0 {
		return nil, errTunnelStart
	}
	ownedFD, err := unix.FcntlInt(uintptr(fd), unix.F_DUPFD_CLOEXEC, 3)
	if err != nil {
		return nil, errTunnelStart
	}
	cfg.FileDescriptor = ownedFD
	// With the cmfa build, validated DNS hijack addresses and Android routing
	// disabled, Mihomo reaches sing-tun's FD adoption before starting gVisor.
	// The pinned sing-tun closes the adopted FD on failure and on listener close.
	listener, err := sing_tun.New(cfg, tunnel.Tunnel)
	if err != nil {
		return nil, errTunnelStart
	}
	return listener.Close, nil
}
