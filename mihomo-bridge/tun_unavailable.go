//go:build !android || !cmfa || !with_gvisor

package mihomo

import "github.com/metacubex/mihomo/listener/config"

func startTUN(_ config.Tun, _ int) (func() error, error) {
	return nil, errTunnelStart
}
