package main

import (
	"context"
	"errors"
	"net"
	"net/netip"
	"slices"
	"sync"
	"sync/atomic"
	"time"

	"tailscale.com/net/dns"
	"tailscale.com/net/netmon"
	"tailscale.com/net/netns"
	"tailscale.com/net/tsaddr"
	"tailscale.com/types/logger"
	"tailscale.com/wgengine/router"
)

type androidRouter struct {
	mu       sync.RWMutex
	lastCfg  *router.Config
	onChange func()
}

var _ router.Router = (*androidRouter)(nil)

func newAndroidRouter(onChange func()) *androidRouter {
	return &androidRouter{onChange: onChange}
}

func (r *androidRouter) Up() error {
	return nil
}

func (r *androidRouter) Set(cfg *router.Config) error {
	r.mu.Lock()
	if r.lastCfg.Equal(cfg) {
		r.mu.Unlock()
		return nil
	}
	if cfg != nil {
		cp := *cfg
		cp.LocalAddrs = slices.Clone(cfg.LocalAddrs)
		cp.Routes = slices.Clone(cfg.Routes)
		cp.LocalRoutes = slices.Clone(cfg.LocalRoutes)
		cp.SubnetRoutes = slices.Clone(cfg.SubnetRoutes)
		r.lastCfg = &cp
	} else {
		r.lastCfg = nil
	}
	r.mu.Unlock()

	if r.onChange != nil {
		r.onChange()
	}
	return nil
}

func (r *androidRouter) Close() error {
	r.mu.Lock()
	r.lastCfg = nil
	r.mu.Unlock()
	return nil
}

// AcceptedSubnetRoutes returns accepted non-exit, non-Tailscale-IP subnet routes.
func (r *androidRouter) AcceptedSubnetRoutes() []string {
	r.mu.RLock()
	cfg := r.lastCfg
	r.mu.RUnlock()
	if cfg == nil {
		return nil
	}

	out := make([]string, 0, len(cfg.Routes))
	for _, p := range cfg.Routes {
		if tsaddr.IsExitRoute(p) {
			continue
		}
		addr := p.Addr()
		if addr.Is4() && tsaddr.CGNATRange().Contains(addr) {
			continue
		}
		if addr.Is6() && tsaddr.TailscaleULARange().Contains(addr) {
			continue
		}
		out = append(out, p.Masked().String())
	}
	slices.Sort(out)
	return slices.Compact(out)
}

var fallbackBaseDNS = []netip.Addr{
	netip.MustParseAddr("223.5.5.5"),
	netip.MustParseAddr("1.1.1.1"),
	netip.MustParseAddr("8.8.8.8"),
}

type androidDNSConfigurator struct {
	mu          sync.RWMutex
	baseServers []netip.Addr
	lastCfg     *dns.OSConfig
	onChange    func()
}

var _ dns.OSConfigurator = (*androidDNSConfigurator)(nil)

func newAndroidDNSConfigurator(onChange func()) *androidDNSConfigurator {
	return &androidDNSConfigurator{onChange: onChange}
}

func (d *androidDNSConfigurator) SetBaseServers(servers []string) bool {
	parsed := make([]netip.Addr, 0, len(servers))
	for _, raw := range servers {
		ip, err := netip.ParseAddr(raw)
		if err != nil {
			continue
		}
		ip = ip.Unmap()
		if !slices.Contains(parsed, ip) {
			parsed = append(parsed, ip)
		}
	}

	d.mu.Lock()
	changed := !slices.Equal(d.baseServers, parsed)
	d.baseServers = parsed
	d.mu.Unlock()
	return changed
}

func (d *androidDNSConfigurator) BaseServersOrFallback() []netip.Addr {
	d.mu.RLock()
	servers := slices.Clone(d.baseServers)
	d.mu.RUnlock()
	if len(servers) == 0 {
		return slices.Clone(fallbackBaseDNS)
	}
	return servers
}

func (d *androidDNSConfigurator) SetDNS(cfg dns.OSConfig) error {
	d.mu.Lock()
	if d.lastCfg != nil && d.lastCfg.Equal(cfg) {
		d.mu.Unlock()
		return nil
	}
	cp := cfg
	cp.Nameservers = slices.Clone(cfg.Nameservers)
	cp.SearchDomains = slices.Clone(cfg.SearchDomains)
	cp.MatchDomains = slices.Clone(cfg.MatchDomains)
	d.lastCfg = &cp
	d.mu.Unlock()

	if d.onChange != nil {
		d.onChange()
	}
	return nil
}

func (d *androidDNSConfigurator) SupportsSplitDNS() bool {
	return false
}

func (d *androidDNSConfigurator) GetBaseConfig() (dns.OSConfig, error) {
	return dns.OSConfig{
		Nameservers: d.BaseServersOrFallback(),
	}, nil
}

func (d *androidDNSConfigurator) Close() error {
	d.mu.Lock()
	d.lastCfg = nil
	d.mu.Unlock()
	return nil
}

// installProtectedDefaultResolver replaces net.DefaultResolver with a Go resolver
// whose UDP/TCP queries dial the underlying non-VPN Android DNS servers through
// netns (protected when bypassVpn is enabled), preventing Clash Fake-IP from
// poisoning Tailscale's control plane and DERP lookups.
func installProtectedDefaultResolver(logf logger.Logf, netMon *netmon.Monitor, dnsCfg *androidDNSConfigurator, idx *atomic.Uint32) {
	net.DefaultResolver = &net.Resolver{
		PreferGo: true,
		Dial: func(ctx context.Context, network, _ string) (net.Conn, error) {
			servers := dnsCfg.BaseServersOrFallback()
			if len(servers) == 0 {
				return nil, errors.New("no base DNS servers available")
			}

			dialer := netns.NewDialer(logf, netMon)
			start := int(idx.Add(1)-1) % len(servers)
			var lastErr error
			for i := 0; i < len(servers); i++ {
				srv := servers[(start+i)%len(servers)]
				dialCtx, cancel := context.WithTimeout(ctx, 4*time.Second)
				conn, err := dialer.DialContext(dialCtx, network, netip.AddrPortFrom(srv, 53).String())
				cancel()
				if err == nil {
					return conn, nil
				}
				lastErr = err
			}
			return nil, lastErr
		},
	}
}
