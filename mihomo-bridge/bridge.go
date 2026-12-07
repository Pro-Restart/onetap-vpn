// Package mihomo exposes the Android VPN lifecycle through gomobile.
package mihomo

import (
	"errors"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"

	"github.com/metacubex/mihomo/component/dialer"
	"github.com/metacubex/mihomo/component/resolver"
	"github.com/metacubex/mihomo/config"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/hub/executor"
	"github.com/metacubex/mihomo/log"
	"github.com/metacubex/mihomo/tunnel"
	"github.com/metacubex/mihomo/tunnel/statistic"
)

// PlatformBridge is implemented by Android. ProtectSocket must synchronously
// protect the borrowed socket FD. Callbacks must not reenter the lifecycle API.
type PlatformBridge interface {
	ProtectSocket(fd int) bool
	LogMessage(level string, message string)
}

type socketProtection struct {
	bridge PlatformBridge
}

var (
	lifecycleMu sync.Mutex
	active      *session
	protection  atomic.Pointer[socketProtection]

	errInvalidConfig  = errors.New("invalid mihomo configuration")
	errSocketRejected = errors.New("socket protection failed")
	errTunnelStart    = errors.New("mihomo TUN start failed")
	errTunnelStop     = errors.New("mihomo tunnel cleanup failed")
)

type session struct {
	stopTUN func() error
	config  *config.Config
	idle    *config.Config
	bridge  PlatformBridge
}

func init() {
	log.SetLevel(log.SILENT)
	// Install once. Late dials while stopped fail closed, and dialer never races
	// with a concurrent write to its global function variable.
	dialer.DefaultSocketHook = protectSocket
}

func protectSocket(_, _ string, conn syscall.RawConn) error {
	current := protection.Load()
	if current == nil {
		return errSocketRejected
	}
	protected := false
	err := conn.Control(func(fd uintptr) {
		protected = current.bridge.ProtectSocket(int(fd))
	})
	if err != nil || !protected || protection.Load() != current {
		return errSocketRejected
	}
	return nil
}

// ValidateConfig checks app-generated YAML with the pinned Mihomo parser.
func ValidateConfig(yamlConfig string) error {
	lifecycleMu.Lock()
	defer lifecycleMu.Unlock()

	cfg, err := parseConfig(yamlConfig)
	if err != nil {
		return err
	}
	for _, provider := range cfg.RuleProviders {
		if err := provider.Initial(); err != nil {
			closeProxies(cfg)
			return errInvalidConfig
		}
	}
	if !closeProxies(cfg) {
		return errTunnelStop
	}
	return nil
}

// StartTunnel starts Mihomo with a borrowed Android TUN FD. The caller retains
// ownership of tunFd and must keep it open until StartTunnel returns.
func StartTunnel(yamlConfig string, tunFd int, bridge PlatformBridge) error {
	lifecycleMu.Lock()
	defer lifecycleMu.Unlock()

	if active != nil {
		return errors.New("mihomo tunnel is already active")
	}
	if bridge == nil {
		return errors.New("mihomo platform bridge is required")
	}

	cfg, err := parseConfig(yamlConfig)
	if err != nil {
		return err
	}
	idle, err := parseConfig("{}")
	if err != nil {
		closeProxies(cfg)
		return err
	}
	protection.Store(&socketProtection{bridge: bridge})
	bridge.LogMessage("info", "starting")

	// Apply the core config separately because ReCreateTun logs startup errors
	// and does not return them. Open the listener directly to confirm readiness.
	tunConfig := cfg.General.Tun
	cfg.General.Tun.Enable = false
	executor.ApplyConfig(cfg, true)
	stopTUN, err := startTUN(tunConfig, tunFd)
	if err != nil {
		cleanupCore(cfg, idle)
		bridge.LogMessage("error", "start_failed")
		return err
	}

	active = &session{stopTUN: stopTUN, config: cfg, idle: idle, bridge: bridge}
	bridge.LogMessage("info", "started")
	return nil
}

// StopTunnel stops the listener and releases session resources. It is safe to
// call repeatedly.
func StopTunnel() error {
	lifecycleMu.Lock()
	defer lifecycleMu.Unlock()

	if active == nil {
		return nil
	}
	current := active
	tunnel.OnSuspend()
	tunErr := current.stopTUN()
	coreClosed := cleanupCore(current.config, current.idle)
	active = nil
	if tunErr != nil || !coreClosed {
		current.bridge.LogMessage("error", "stop_failed")
		return errTunnelStop
	}
	current.bridge.LogMessage("info", "stopped")
	return nil
}

func cleanupCore(cfg, idle *config.Config) bool {
	// Stop accepting new sockets even if a background job outlives the session.
	protection.Store(nil)
	tunnel.OnSuspend()
	statistic.DefaultManager.Range(func(conn statistic.Tracker) bool {
		_ = conn.Close()
		return true
	})
	closed := closeProxies(cfg)
	if resolver.DefaultResolver != nil {
		resolver.DefaultResolver.ResetConnection()
	}
	executor.ApplyConfig(idle, true)
	tunnel.OnSuspend()
	return closed
}

func closeProxies(cfg *config.Config) bool {
	ok := true
	for _, proxy := range cfg.Proxies {
		if proxy.Adapter().Close() != nil {
			ok = false
		}
	}
	for _, provider := range cfg.RuleProviders {
		if closer, okCloser := provider.(interface{ Close() error }); okCloser && closer.Close() != nil {
			ok = false
		}
	}
	return ok
}

func parseConfig(yamlConfig string) (*config.Config, error) {
	if strings.TrimSpace(yamlConfig) == "" {
		return nil, errInvalidConfig
	}
	raw, err := config.UnmarshalRawConfig([]byte(yamlConfig))
	if err != nil {
		return nil, errInvalidConfig
	}

	// Copy the options owned by the app into a fresh client-only config. Inbound
	// listeners, providers, OS routing rules and admin services stay disabled.
	client := config.DefaultRawConfig()
	client.LogLevel = log.SILENT
	client.Profile.StoreSelected = false
	client.Proxy = raw.Proxy
	client.ProxyGroup = raw.ProxyGroup
	client.Rule = raw.Rule
	home, err := configureRuleProviders(client, raw)
	if err != nil {
		return nil, err
	}
	if home != "" {
		originalHome := C.Path.HomeDir()
		C.SetHomeDir(home)
		defer C.SetHomeDir(originalHome)
	}
	client.Mode = raw.Mode
	client.IPv6 = raw.IPv6
	client.DNS = raw.DNS
	client.DNS.Listen = ""
	client.DNS.FallbackFilter.GeoIP = false
	if len(client.DNS.FallbackFilter.GeoSite) != 0 {
		return nil, errInvalidConfig
	}
	client.Tun.Enable = true
	client.Tun.AutoRoute = false
	client.Tun.AutoDetectInterface = false
	client.Tun.Stack = C.TunGvisor
	client.Tun.DNSHijack = raw.Tun.DNSHijack
	client.Tun.MTU = raw.Tun.MTU
	client.Tun.Inet6Address = raw.Tun.Inet6Address

	// These are the app-managed adapters and rules. Avoid paths that load files
	// or fetch resources as a side effect of validating an imported profile.
	for _, proxy := range client.Proxy {
		protocol, _ := proxy["type"].(string)
		if !slices.Contains([]string{"vless", "hysteria2", "mieru"}, protocol) {
			return nil, errInvalidConfig
		}
	}
	for _, group := range client.ProxyGroup {
		if group["type"] != "select" || group["use"] != nil {
			return nil, errInvalidConfig
		}
	}
	for _, rule := range client.Rule {
		kind, _, _ := strings.Cut(rule, ",")
		if !slices.Contains([]string{"MATCH", "DOMAIN", "DOMAIN-SUFFIX", "DOMAIN-KEYWORD", "IP-CIDR", "IP-CIDR6", "RULE-SET"}, strings.TrimSpace(kind)) {
			return nil, errInvalidConfig
		}
	}
	for _, address := range client.Tun.DNSHijack {
		if !validDNSHijack(address) {
			return nil, errInvalidConfig
		}
	}

	cfg, err := config.ParseRawConfig(client)
	if err != nil {
		return nil, errInvalidConfig
	}
	return cfg, nil
}

// Providers are generated by OneTap. Never accept remote vehicles or arbitrary filenames.
func configureRuleProviders(client, raw *config.RawConfig) (string, error) {
	if len(raw.RuleProvider) == 0 {
		return "", nil
	}
	categories := []string{"category-ads", "win-spy", "torrent", "private", "whitelist", "category-ru",
		"apple", "microsoft", "steam", "epic-games", "riot", "escapefromtarkov", "faceit", "pinterest",
		"twitch", "direct-ips", "google-play", "youtube", "telegram", "github", "twitch-ads"}
	client.RuleProvider = make(map[string]map[string]any, len(raw.RuleProvider))
	var home string
	for name, fields := range raw.RuleProvider {
		path, _ := fields["path"].(string)
		dir := filepath.Dir(path)
		if !slices.Contains(categories, name) || fields["type"] != "file" || fields["format"] != "mrs" ||
			!filepath.IsAbs(path) || filepath.Clean(path) != path || filepath.Base(path) != name+".mrs" ||
			filepath.Base(dir) != "roscomvpn-rules" || filepath.Base(filepath.Dir(dir)) != "no_backup" ||
			(home != "" && home != dir) {
			return "", errInvalidConfig
		}
		info, err := os.Lstat(path)
		if err != nil || !info.Mode().IsRegular() || info.Size() < 5 || info.Size() > 4*1024*1024 {
			return "", errInvalidConfig
		}
		home = dir
		behavior := "domain"
		if name == "direct-ips" {
			behavior = "ipcidr"
		}
		client.RuleProvider[name] = map[string]any{
			"type": "file", "format": "mrs", "path": path, "behavior": behavior,
		}
	}
	return home, nil
}
