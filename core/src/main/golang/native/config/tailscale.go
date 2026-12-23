package config

import (
	"encoding/json"
	"fmt"
	"net/netip"
	"slices"
	"strings"
	"sync"

	"github.com/metacubex/mihomo/common/orderedmap"
	"github.com/metacubex/mihomo/config"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/log"
)

type tailscaleBridgeConfig struct {
	Enabled          bool              `json:"enabled"`
	SocksPort        int               `json:"socksPort"`
	SocksUsername    string            `json:"socksUsername"`
	SocksPassword    string            `json:"socksPassword"`
	DnsPort          int               `json:"dnsPort"`
	AcceptDns        bool              `json:"acceptDns"`
	AcceptRoutes     bool              `json:"acceptRoutes"`
	MagicDnsSuffix   string            `json:"magicDnsSuffix"`
	SplitDnsDomains  []string          `json:"splitDnsDomains"`
	SubnetRoutes     []string          `json:"subnetRoutes"`
	PeerHosts        map[string]string `json:"peerHosts"`
	ExitNodeGlobal   bool              `json:"exitNodeGlobal"`
	ExitNodeAllowLan bool              `json:"exitNodeAllowLan"`
	ControlHost      string            `json:"controlHost"`
}

var (
	tsCfgMu sync.RWMutex
	tsCfg   tailscaleBridgeConfig
)

func SetTailscaleConfig(rawJson string) {
	tsCfgMu.Lock()
	defer tsCfgMu.Unlock()

	if strings.TrimSpace(rawJson) == "" {
		tsCfg = tailscaleBridgeConfig{}
		return
	}

	var next tailscaleBridgeConfig
	if err := json.Unmarshal([]byte(rawJson), &next); err != nil {
		log.Warnln("SetTailscaleConfig unmarshal failed: %s", err.Error())
		return
	}
	tsCfg = next
}

func getTailscaleConfig() tailscaleBridgeConfig {
	tsCfgMu.RLock()
	defer tsCfgMu.RUnlock()
	cp := tsCfg
	cp.SplitDnsDomains = slices.Clone(tsCfg.SplitDnsDomains)
	cp.SubnetRoutes = slices.Clone(tsCfg.SubnetRoutes)
	if tsCfg.PeerHosts != nil {
		cp.PeerHosts = make(map[string]string, len(tsCfg.PeerHosts))
		for k, v := range tsCfg.PeerHosts {
			cp.PeerHosts[k] = v
		}
	}
	return cp
}

func pickTailscaleProxyName(cfg *config.RawConfig) string {
	exists := func(candidate string) bool {
		for _, p := range cfg.Proxy {
			if name, _ := p["name"].(string); strings.EqualFold(name, candidate) {
				return true
			}
		}
		for _, g := range cfg.ProxyGroup {
			if name, _ := g["name"].(string); strings.EqualFold(name, candidate) {
				return true
			}
		}
		return false
	}

	if !exists("Tailscale") {
		return "Tailscale"
	}
	if !exists("CatClub-Tailscale") {
		return "CatClub-Tailscale"
	}
	for i := 2; ; i++ {
		candidate := fmt.Sprintf("CatClub-Tailscale-%d", i)
		if !exists(candidate) {
			return candidate
		}
	}
}

func normalizeTailscaleDomain(raw string) string {
	d := strings.TrimSpace(raw)
	d = strings.TrimPrefix(strings.TrimSuffix(d, "."), ".")
	if d == "" || strings.ContainsAny(d, " \t\r\n/\\,") {
		return ""
	}
	return d
}

func appendUniqueString(slice []string, value string) []string {
	if value == "" || slices.Contains(slice, value) {
		return slice
	}
	return append(slice, value)
}

func patchTailscale(cfg *config.RawConfig, _ string) error {
	ts := getTailscaleConfig()
	if !ts.Enabled || ts.SocksPort <= 0 {
		return nil
	}

	proxyName := pickTailscaleProxyName(cfg)

	proxyDef := map[string]any{
		"name":   proxyName,
		"type":   "socks5",
		"server": "127.0.0.1",
		"port":   ts.SocksPort,
		"udp":    true,
	}
	if ts.SocksUsername != "" {
		proxyDef["username"] = ts.SocksUsername
		proxyDef["password"] = ts.SocksPassword
	}
	cfg.Proxy = append(cfg.Proxy, proxyDef)

	// Protect Tailscale control/DERP and MagicDNS/Split-DNS domains from Fake-IP poisoning.
	if cfg.DNS.FakeIPFilterMode != C.FilterWhiteList {
		cfg.DNS.FakeIPFilter = appendUniqueString(cfg.DNS.FakeIPFilter, "controlplane.tailscale.com")
		cfg.DNS.FakeIPFilter = appendUniqueString(cfg.DNS.FakeIPFilter, "*.tailscale.com")
		cfg.DNS.FakeIPFilter = appendUniqueString(cfg.DNS.FakeIPFilter, "*.tailscale.io")
		cfg.DNS.FakeIPFilter = appendUniqueString(cfg.DNS.FakeIPFilter, "*.ts.net")
		if ts.ControlHost != "" && !strings.HasSuffix(strings.ToLower(ts.ControlHost), ".tailscale.com") {
			cfg.DNS.FakeIPFilter = appendUniqueString(cfg.DNS.FakeIPFilter, ts.ControlHost)
		}
		if ts.MagicDnsSuffix != "" {
			suffix := normalizeTailscaleDomain(ts.MagicDnsSuffix)
			if suffix != "" {
				cfg.DNS.FakeIPFilter = appendUniqueString(cfg.DNS.FakeIPFilter, "+"+"."+suffix)
			}
		}
		for _, domain := range ts.SplitDnsDomains {
			d := normalizeTailscaleDomain(domain)
			if d != "" {
				cfg.DNS.FakeIPFilter = appendUniqueString(cfg.DNS.FakeIPFilter, "+"+"."+d)
			}
		}
	}

	// Route MagicDNS and Split-DNS domains to Tailscale's local DNS resolver.
	if ts.AcceptDns && ts.DnsPort > 0 {
		dnsUpstream := fmt.Sprintf("udp://127.0.0.1:%d#DIRECT", ts.DnsPort)
		if cfg.DNS.NameServerPolicy == nil {
			cfg.DNS.NameServerPolicy = orderedmap.New[string, any]()
		}
		setPolicyIfAbsent := func(key string) {
			if _, ok := cfg.DNS.NameServerPolicy.Get(key); !ok {
				cfg.DNS.NameServerPolicy.Set(key, dnsUpstream)
			}
		}
		setPolicyIfAbsent("+.ts.net")
		if ts.MagicDnsSuffix != "" {
			suffix := normalizeTailscaleDomain(ts.MagicDnsSuffix)
			if suffix != "" && !strings.EqualFold(suffix, "ts.net") {
				setPolicyIfAbsent("+." + suffix)
			}
		}
		for _, domain := range ts.SplitDnsDomains {
			d := normalizeTailscaleDomain(domain)
			if d != "" {
				setPolicyIfAbsent("+." + d)
			}
		}

		// Populate short MagicDNS hostnames in Clash Hosts so unqualified device names resolve.
		if len(ts.PeerHosts) > 0 {
			cfg.DNS.UseHosts = true
			if cfg.Hosts == nil {
				cfg.Hosts = map[string]any{}
			}
			for host, ip := range ts.PeerHosts {
				h := strings.TrimSpace(host)
				v := strings.TrimSpace(ip)
				if h == "" || v == "" || strings.ContainsAny(h, " \t\r\n,/") {
					continue
				}
				parsed, err := netip.ParseAddr(v)
				if err != nil {
					log.Warnln(fmt.Sprintf("Ignoring invalid Tailscale peer host %q: %q", h, v))
					continue
				}
				if _, exists := cfg.Hosts[h]; !exists {
					cfg.Hosts[h] = parsed.Unmap().String()
				}
			}
		}
	}

	tsRules := make([]string, 0, 8+len(ts.SubnetRoutes))
	tsRules = append(tsRules,
		fmt.Sprintf("IP-CIDR,100.64.0.0/10,%s,no-resolve", proxyName),
		fmt.Sprintf("IP-CIDR6,fd7a:115c:a1e0::/48,%s,no-resolve", proxyName),
		fmt.Sprintf("DOMAIN-SUFFIX,ts.net,%s", proxyName),
	)

	if ts.MagicDnsSuffix != "" {
		suffix := normalizeTailscaleDomain(ts.MagicDnsSuffix)
		if suffix != "" && !strings.HasSuffix(strings.ToLower(suffix), ".ts.net") && !strings.EqualFold(suffix, "ts.net") {
			tsRules = append(tsRules, fmt.Sprintf("DOMAIN-SUFFIX,%s,%s", suffix, proxyName))
		}
	}

	if ts.AcceptRoutes {
		for _, rawPrefix := range ts.SubnetRoutes {
			p, err := netip.ParsePrefix(strings.TrimSpace(rawPrefix))
			if err != nil || p.Bits() == 0 {
				continue
			}
			if p.Addr().Is6() {
				tsRules = append(tsRules, fmt.Sprintf("IP-CIDR6,%s,%s,no-resolve", p.Masked().String(), proxyName))
			} else {
				tsRules = append(tsRules, fmt.Sprintf("IP-CIDR,%s,%s,no-resolve", p.Masked().String(), proxyName))
			}
		}
	}

	if ts.ExitNodeGlobal {
		if ts.ExitNodeAllowLan {
			tsRules = append(tsRules,
				"IP-CIDR,10.0.0.0/8,DIRECT,no-resolve",
				"IP-CIDR,172.16.0.0/12,DIRECT,no-resolve",
				"IP-CIDR,192.168.0.0/16,DIRECT,no-resolve",
				"IP-CIDR,127.0.0.0/8,DIRECT,no-resolve",
				"IP-CIDR,169.254.0.0/16,DIRECT,no-resolve",
				"IP-CIDR6,fe80::/10,DIRECT,no-resolve",
				"IP-CIDR6,fc00::/7,DIRECT,no-resolve",
			)
		}
		tsRules = append(tsRules, fmt.Sprintf("MATCH,%s", proxyName))
		cfg.Rule = tsRules
	} else {
		cfg.Rule = append(tsRules, cfg.Rule...)
	}

	return nil
}
