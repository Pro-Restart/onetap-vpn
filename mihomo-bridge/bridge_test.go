package mihomo

import (
	"errors"
	"strings"
	"testing"

	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/log"
)

func TestParseAndroidProfile(t *testing.T) {
	cfg, err := parseConfig(`
mixed-port: 9090
log-level: debug
tun:
  enable: false
  auto-route: true
  stack: system
  file-descriptor: 99
  dns-hijack: [any:53]
dns:
  enable: true
  listen: "127.0.0.1:5353"
  nameserver: [192.0.2.53]
proxies:
  - name: example-vless
    type: vless
    server: vless.example.invalid
    port: 443
    uuid: 00000000-0000-4000-8000-000000000001
    tls: true
    servername: vless.example.invalid
    client-fingerprint: chrome
    flow: xtls-rprx-vision
    reality-opts:
      public-key: "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
      short-id: "0123"
      support-x25519mlkem768: true
  - name: example-hy2
    type: hysteria2
    server: hy2.example.invalid
    port: 443
    password: dummy-password
    obfs: salamander
    obfs-password: dummy-obfs
  - name: example-mieru
    type: mieru
    server: mieru.example.invalid
    port: 443
    transport: TCP
    username: dummy-user
    password: dummy-password
proxy-groups:
  - name: chosen
    type: select
    proxies: [example-vless, example-hy2, example-mieru]
rules: ["MATCH,chosen"]
`)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { closeProxies(cfg) })
	for name, protocol := range map[string]C.AdapterType{
		"example-vless": C.Vless, "example-hy2": C.Hysteria2, "example-mieru": C.Mieru,
	} {
		if proxy := cfg.Proxies[name]; proxy == nil || proxy.Type() != protocol {
			t.Errorf("missing native adapter %s", name)
		}
	}
	tun := cfg.General.Tun
	if !tun.Enable || tun.AutoRoute || tun.AutoDetectInterface || tun.Stack != C.TunGvisor || tun.FileDescriptor != 0 {
		t.Errorf("invalid Android TUN defaults: %+v", tun)
	}
	if cfg.General.MixedPort != 0 || !cfg.DNS.Enable || cfg.DNS.Listen != "" || cfg.General.LogLevel != log.SILENT {
		t.Fatal("configuration enabled a listener, lost DNS, or changed the log level")
	}
}

func TestValidationReturnsFixedError(t *testing.T) {
	const input = "proxies: [{type: vless, name: dummy-secret, port: invalid}]"
	if err := ValidateConfig(input); err != errInvalidConfig || strings.Contains(err.Error(), "dummy-secret") {
		t.Fatalf("unexpected validation result: %v", err)
	}
}

type testProtection struct {
	fd    int
	allow bool
}

func (p *testProtection) ProtectSocket(fd int) bool {
	p.fd = fd
	return p.allow
}

func (*testProtection) LogMessage(_, _ string) {}

type testRawConn struct {
	err error
}

func (conn testRawConn) Control(fn func(uintptr)) error {
	if conn.err == nil {
		fn(123)
	}
	return conn.err
}

func (testRawConn) Read(func(uintptr) bool) error  { return nil }
func (testRawConn) Write(func(uintptr) bool) error { return nil }

func TestSocketProtectionFailsClosed(t *testing.T) {
	t.Cleanup(func() { protection.Store(nil) })
	conn := testRawConn{}
	if err := protectSocket("tcp", "", conn); err != errSocketRejected {
		t.Fatalf("unbound hook returned %v", err)
	}
	callback := &testProtection{}
	protection.Store(&socketProtection{bridge: callback})
	if err := protectSocket("udp", "", conn); err != errSocketRejected || callback.fd != 123 {
		t.Fatalf("rejected socket returned %v (FD %d)", err, callback.fd)
	}
	callback.allow = true
	if err := protectSocket("udp", "", conn); err != nil {
		t.Fatalf("protected socket returned %v", err)
	}
	if err := protectSocket("tcp", "", testRawConn{err: errors.New("internal")}); err != errSocketRejected {
		t.Fatalf("failed RawConn.Control returned %v", err)
	}
}
