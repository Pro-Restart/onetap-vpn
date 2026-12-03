package mihomo

import (
	"net/netip"
	"strings"
)

func validDNSHijack(address string) bool {
	if _, endpoint, ok := strings.Cut(address, "://"); ok {
		address = endpoint
	}
	_, err := netip.ParseAddrPort(strings.Replace(address, "any", "0.0.0.0", 1))
	return err == nil
}
