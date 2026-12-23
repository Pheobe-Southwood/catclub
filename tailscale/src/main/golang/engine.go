package main

/*
#include "bridge.h"
*/
import "C"

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"net/netip"
	"os"
	"path/filepath"
	"runtime"
	"runtime/debug"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"tailscale.com/hostinfo"
	"tailscale.com/ipn"
	"tailscale.com/ipn/ipnauth"
	"tailscale.com/ipn/ipnlocal"
	"tailscale.com/ipn/store"
	"tailscale.com/net/dns"
	"tailscale.com/net/dnsfallback"
	"tailscale.com/net/netmon"
	"tailscale.com/net/netns"
	"tailscale.com/net/socks5"
	"tailscale.com/net/tsdial"
	"tailscale.com/paths"
	"tailscale.com/tailcfg"
	"tailscale.com/tsd"
	"tailscale.com/types/logger"
	"tailscale.com/types/logid"
	"tailscale.com/version"
	"tailscale.com/wgengine"
	"tailscale.com/wgengine/netstack"
)

// TailscaleVersion is injected at build time from go.mod via -ldflags.
var TailscaleVersion = "v1.106.4"

type StartParams struct {
	StateDir         string `json:"stateDir"`
	Hostname         string `json:"hostname"`
	DeviceModel      string `json:"deviceModel"`
	OsVersion        string `json:"osVersion"`
	ControlURL       string `json:"controlURL"`
	AcceptRoutes     bool   `json:"acceptRoutes"`
	AcceptDns        bool   `json:"acceptDns"`
	ShieldsUp        bool   `json:"shieldsUp"`
	ExitNodeID       string `json:"exitNodeID"`
	ExitNodeAllowLan bool   `json:"exitNodeAllowLan"`
	BypassVpn        bool   `json:"bypassVpn"`
	AuthKey          string `json:"authKey"`
}

type UpdateConfigParams struct {
	Hostname         string `json:"hostname"`
	ControlURL       string `json:"controlURL"`
	AcceptRoutes     bool   `json:"acceptRoutes"`
	AcceptDns        bool   `json:"acceptDns"`
	ShieldsUp        bool   `json:"shieldsUp"`
	ExitNodeID       string `json:"exitNodeID"`
	ExitNodeAllowLan bool   `json:"exitNodeAllowLan"`
	BypassVpn        bool   `json:"bypassVpn"`
	WantRunning      bool   `json:"wantRunning"`
}

type PeerInfo struct {
	ID             string   `json:"id"`
	HostName       string   `json:"hostName"`
	DNSName        string   `json:"dnsName"`
	OS             string   `json:"os"`
	TailscaleIPs   []string `json:"tailscaleIPs"`
	Online         bool     `json:"online"`
	Active         bool     `json:"active"`
	CurAddr        string   `json:"curAddr"`
	Relay          string   `json:"relay"`
	Protocol       string   `json:"protocol"`
	ExitNode       bool     `json:"exitNode"`
	ExitNodeOption bool     `json:"exitNodeOption"`
	PrimaryRoutes  []string `json:"primaryRoutes"`
	RxBytes        int64    `json:"rxBytes"`
	TxBytes        int64    `json:"txBytes"`
}

type StatusSnapshot struct {
	Running         bool              `json:"running"`
	BackendState    string            `json:"backendState"`
	BrowseToURL     string            `json:"browseToURL"`
	SelfIPs         []string          `json:"selfIPs"`
	SelfHostName    string            `json:"selfHostName"`
	SelfDNSName     string            `json:"selfDNSName"`
	TailnetName     string            `json:"tailnetName"`
	MagicDNSSuffix  string            `json:"magicDNSSuffix"`
	LoginName       string            `json:"loginName"`
	Version         string            `json:"version"`
	SocksPort       int               `json:"socksPort"`
	SocksUsername   string            `json:"socksUsername"`
	SocksPassword   string            `json:"socksPassword"`
	DnsPort         int               `json:"dnsPort"`
	SplitDnsDomains []string          `json:"splitDnsDomains"`
	SubnetRoutes    []string          `json:"subnetRoutes"`
	PeerHosts       map[string]string `json:"peerHosts"`
	PeerCount       int               `json:"peerCount"`
	OnlinePeerCount int               `json:"onlinePeerCount"`
	ExitNodeID      string            `json:"exitNodeID"`
	ExitNodeOnline  bool              `json:"exitNodeOnline"`
	Health          []string          `json:"health"`
	Peers           []PeerInfo        `json:"peers"`
	ErrorMessage    string            `json:"errorMessage"`
}

type tsEngine struct {
	mu             sync.Mutex
	running        bool
	ctx            context.Context
	cancel         context.CancelFunc
	sys            *tsd.System
	lb             *ipnlocal.LocalBackend
	netMon         *netmon.Monitor
	osRouter       *androidRouter
	osDNS          *androidDNSConfigurator
	socksListener  net.Listener
	dnsConn        net.PacketConn
	socksPort      int
	socksUsername  string
	socksPassword  string
	dnsPort        int
	protectSockets atomic.Bool
	dnsRoundRobin  atomic.Uint32
	dnsDrops       atomic.Uint64
	notifyTrigger  chan struct{}

	stateMu     sync.RWMutex
	lastState   ipn.State
	browseToURL string
	lastErrMsg  string
}

var (
	globalEngine       = &tsEngine{}
	origDefaultRes     = net.DefaultResolver
	notifyTriggerMu    sync.Mutex
	activeAndroidLogfn = logger.RateLimitedFn(func(format string, args ...any) {
		cattsInfof(format, args...)
	}, 2*time.Second, 8, 64)
)

func cattsInfof(format string, args ...any) {
	C.catts_log_info(C.CString(fmt.Sprintf(format, args...)))
}

func cattsWarnf(format string, args ...any) {
	C.catts_log_warn(C.CString(fmt.Sprintf(format, args...)))
}

func logMemoryStats(tag string) {
	var stats runtime.MemStats
	runtime.ReadMemStats(&stats)
	cattsInfof(
		"mem[%s] alloc=%d heapInuse=%d sys=%d numGC=%d",
		tag,
		stats.Alloc,
		stats.HeapInuse,
		stats.Sys,
		stats.NumGC,
	)
}

func tsVersionString() string {
	v := strings.TrimSpace(TailscaleVersion)
	if v != "" {
		return v
	}
	return version.Short()
}

func randomHexSecret(byteLen int) string {
	b := make([]byte, byteLen)
	if _, err := rand.Read(b); err != nil {
		return fmt.Sprintf("%d", time.Now().UnixNano())
	}
	return hex.EncodeToString(b)
}

func normalizeControlURL(raw string) string {
	u := strings.TrimSpace(raw)
	if u == "" {
		return ipn.DefaultControlURL
	}
	return strings.TrimRight(u, "/")
}

func (e *tsEngine) signalNotify() {
	notifyTriggerMu.Lock()
	ch := e.notifyTrigger
	notifyTriggerMu.Unlock()
	if ch != nil {
		select {
		case ch <- struct{}{}:
		default:
		}
	}
}

func (e *tsEngine) Start(params StartParams) (StatusSnapshot, error) {
	e.mu.Lock()
	defer e.mu.Unlock()

	if e.running {
		cattsInfof("engine Start ignored: already running")
		return e.buildSnapshotLocked(false), nil
	}

	cattsInfof("engine Start requested: hostname=%q acceptRoutes=%v acceptDns=%v bypassVpn=%v", params.Hostname, params.AcceptRoutes, params.AcceptDns, params.BypassVpn)

	if params.StateDir == "" {
		return StatusSnapshot{}, errors.New("stateDir is required")
	}
	if err := os.MkdirAll(params.StateDir, 0700); err != nil {
		return StatusSnapshot{}, fmt.Errorf("mkdir stateDir: %w", err)
	}

	// Keep memory & telemetry overhead low on mobile devices.
	debug.SetMemoryLimit(48 << 20)
	_ = os.Setenv("TS_NO_LOGS_NO_SUPPORT", "true")
	_ = os.Setenv("HOME", params.StateDir)
	_ = os.Setenv("XDG_CACHE_HOME", filepath.Join(params.StateDir, "cache"))
	_ = os.Setenv("XDG_CONFIG_HOME", filepath.Join(params.StateDir, "config"))
	paths.AppSharedDir.Store(params.StateDir)

	hostinfo.SetApp("catclub")
	if params.OsVersion != "" {
		hostinfo.SetOSVersion(params.OsVersion)
	}
	if params.DeviceModel != "" {
		hostinfo.SetDeviceModel(params.DeviceModel)
	}
	host := strings.TrimSpace(params.Hostname)
	modelFallback := strings.TrimSpace(params.DeviceModel)
	hostinfo.SetHostnameFn(func() (string, error) {
		if host != "" {
			return host, nil
		}
		if modelFallback != "" {
			return modelFallback, nil
		}
		return "android", nil
	})

	e.protectSockets.Store(params.BypassVpn)
	netns.SetEnabled(true)
	setAndroidSocketHooks(
		func(fd int) error {
			if !e.protectSockets.Load() {
				return nil
			}
			if C.catts_protect_socket(C.int(fd)) == 0 {
				return fmt.Errorf("VpnService.protect(%d) failed", fd)
			}
			return nil
		},
		func(fd int) error {
			if !e.protectSockets.Load() {
				return nil
			}
			if C.catts_bind_socket(C.int(fd)) == 0 {
				cattsWarnf("bindSocket(%d) returned false", fd)
			}
			return nil
		},
	)

	ctx, cancel := context.WithCancel(context.Background())
	e.ctx = ctx
	e.cancel = cancel

	notifyCh := make(chan struct{}, 1)
	notifyTriggerMu.Lock()
	e.notifyTrigger = notifyCh
	notifyTriggerMu.Unlock()

	e.stateMu.Lock()
	e.lastState = ipn.NoState
	e.browseToURL = ""
	e.lastErrMsg = ""
	e.stateMu.Unlock()

	sys := tsd.NewSystem()
	e.sys = sys

	logf := activeAndroidLogfn

	netmon.RegisterInterfaceGetter(androidGetInterfaces)

	netMon, err := netmon.New(sys.Bus.Get(), logf)
	if err != nil {
		e.cleanupLocked()
		return StatusSnapshot{}, fmt.Errorf("netmon.New: %w", err)
	}
	e.netMon = netMon
	sys.Set(netMon)

	osRouter := newAndroidRouter(e.signalNotify)
	osDNS := newAndroidDNSConfigurator(e.signalNotify)
	e.osRouter = osRouter
	e.osDNS = osDNS
	sys.Set(osRouter)

	installProtectedDefaultResolver(logf, netMon, osDNS, &e.dnsRoundRobin)

	dialer := &tsdial.Dialer{Logf: logf}
	dialer.SetBus(sys.Bus.Get())
	dialer.SetNetMon(netMon)
	dialer.SetSystemDialer(func(dialCtx context.Context, network, addr string) (net.Conn, error) {
		return netns.NewDialer(logf, netMon).DialContext(dialCtx, network, addr)
	})
	sys.Set(dialer)

	eng, err := wgengine.NewUserspaceEngine(logf, wgengine.Config{
		NetMon:        netMon,
		HealthTracker: sys.HealthTracker.Get(),
		Metrics:       sys.UserMetricsRegistry(),
		Dialer:        dialer,
		Router:        osRouter,
		DNS:           osDNS,
		SetSubsystem:  sys.Set,
		ControlKnobs:  sys.ControlKnobs(),
		EventBus:      sys.Bus.Get(),
	})
	if err != nil {
		e.cleanupLocked()
		return StatusSnapshot{}, fmt.Errorf("wgengine.NewUserspaceEngine: %w", err)
	}
	sys.Set(eng)
	sys.NetstackRouter.Set(true)

	ns, err := netstack.Create(logf, sys.Tun.Get(), eng, sys.MagicSock.Get(), dialer, sys.DNSManager.Get(), sys.ProxyMapper())
	if err != nil {
		e.cleanupLocked()
		return StatusSnapshot{}, fmt.Errorf("netstack.Create: %w", err)
	}
	sys.Set(ns)
	ns.ProcessLocalIPs = true
	ns.ProcessSubnets = true

	dialer.NetstackDialTCP = func(dialCtx context.Context, dst netip.AddrPort) (net.Conn, error) {
		conn, err := ns.DialContextTCP(dialCtx, dst)
		if err != nil || conn == nil {
			return nil, err
		}
		return conn, nil
	}
	dialer.NetstackDialUDP = func(dialCtx context.Context, dst netip.AddrPort) (net.Conn, error) {
		conn, err := ns.DialContextUDP(dialCtx, dst)
		if err != nil || conn == nil {
			return nil, err
		}
		return conn, nil
	}

	st, err := store.NewFileStore(logf, filepath.Join(params.StateDir, "tailscaled.state"))
	if err != nil {
		e.cleanupLocked()
		return StatusSnapshot{}, fmt.Errorf("store.NewFileStore: %w", err)
	}
	sys.Set(st)

	if w, ok := sys.Tun.GetOK(); ok {
		w.Start()
	}

	lb, err := ipnlocal.NewLocalBackend(logf, logid.PublicID{}, sys, 0)
	if err != nil {
		e.cleanupLocked()
		return StatusSnapshot{}, fmt.Errorf("ipnlocal.NewLocalBackend: %w", err)
	}
	e.lb = lb

	dialer.UseNetstackForIP = func(ip netip.Addr) bool {
		_, ok := lb.PeerForIP(ip)
		return ok
	}

	lb.SetVarRoot(params.StateDir)
	dnsfallback.SetCachePath(filepath.Join(params.StateDir, "derpmap.cached.json"), logf)

	if err := ns.Start(lb); err != nil {
		e.cleanupLocked()
		return StatusSnapshot{}, fmt.Errorf("netstack.Start: %w", err)
	}

	// Start authenticated local SOCKS5 server (TCP + UDP ASSOCIATE).
	e.socksUsername = "catts"
	e.socksPassword = randomHexSecret(16)
	socksLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		e.cleanupLocked()
		return StatusSnapshot{}, fmt.Errorf("listen socks5: %w", err)
	}
	e.socksListener = socksLn
	e.socksPort = socksLn.Addr().(*net.TCPAddr).Port

	socksSrv := &socks5.Server{
		Logf:     logger.WithPrefix(logf, "socks5: "),
		Dialer:   dialer.UserDial,
		Username: e.socksUsername,
		Password: e.socksPassword,
	}
	go func() {
		if err := socksSrv.Serve(socksLn); err != nil && !errors.Is(err, net.ErrClosed) {
			cattsWarnf("socks5 serve exited: %v", err)
		}
	}()

	// Start local MagicDNS / Split-DNS UDP server backed by Tailscale dns.Manager.
	dnsPC, err := net.ListenPacket("udp", "127.0.0.1:0")
	if err != nil {
		e.cleanupLocked()
		return StatusSnapshot{}, fmt.Errorf("listen dns: %w", err)
	}
	e.dnsConn = dnsPC
	e.dnsPort = dnsPC.LocalAddr().(*net.UDPAddr).Port
	go e.serveDNS(ctx, dnsPC, sys.DNSManager.Get())

	// Build initial preferences while preserving persisted identity/keys.
	prefs := ipn.NewPrefs()
	if cur := lb.Prefs(); cur.Valid() {
		prefs = cur.AsStruct()
	}
	prefs.WantRunning = true
	prefs.ControlURL = normalizeControlURL(params.ControlURL)
	prefs.Hostname = strings.TrimSpace(params.Hostname)
	prefs.RouteAll = params.AcceptRoutes
	prefs.CorpDNS = params.AcceptDns
	prefs.ShieldsUp = params.ShieldsUp
	prefs.ExitNodeID = tailcfg.StableNodeID(strings.TrimSpace(params.ExitNodeID))
	if prefs.ExitNodeID == "" {
		prefs.ExitNodeIP = netip.Addr{}
	}
	prefs.ExitNodeAllowLANAccess = params.ExitNodeAllowLan

	if err := lb.Start(ipn.Options{
		UpdatePrefs: prefs,
		AuthKey:     strings.TrimSpace(params.AuthKey),
	}); err != nil {
		e.cleanupLocked()
		return StatusSnapshot{}, fmt.Errorf("LocalBackend.Start: %w", err)
	}

	e.running = true

	// Watch notifications + debounce status pushes to Kotlin.
	go e.watchLoop(ctx, lb, notifyCh)

	cattsInfof("engine Start complete: socksPort=%d dnsPort=%d", e.socksPort, e.dnsPort)
	logMemoryStats("start")
	return e.buildSnapshotLocked(false), nil
}

func (e *tsEngine) serveDNS(ctx context.Context, pc net.PacketConn, mgr *dns.Manager) {
	if mgr == nil {
		return
	}
	const maxConcurrentDNS = 64
	sem := make(chan struct{}, maxConcurrentDNS)
	buf := make([]byte, 4096)
	for {
		n, addr, err := pc.ReadFrom(buf)
		if err != nil {
			if ctx.Err() != nil || errors.Is(err, net.ErrClosed) {
				return
			}
			continue
		}

		pkt := slices.Clone(buf[:n])
		udpAddr, _ := addr.(*net.UDPAddr)
		select {
		case sem <- struct{}{}:
		default:
			dropped := e.dnsDrops.Add(1)
			if dropped == 1 || dropped%100 == 0 {
				cattsWarnf("dns query dropped: %d total", dropped)
			}
			continue
		}

		go func(pkt []byte, remote net.Addr, udpAddr *net.UDPAddr) {
			defer func() { <-sem }()
			var src netip.AddrPort
			if udpAddr != nil {
				if ip, ok := netip.AddrFromSlice(udpAddr.IP); ok {
					src = netip.AddrPortFrom(ip.Unmap(), uint16(udpAddr.Port))
				}
			}
			qCtx, qCancel := context.WithTimeout(ctx, 8*time.Second)
			resp, err := mgr.Query(qCtx, pkt, "udp", src)
			qCancel()
			if err != nil || len(resp) == 0 {
				if err != nil && ctx.Err() == nil {
					dropped := e.dnsDrops.Add(1)
					if dropped == 1 || dropped%100 == 0 {
						cattsWarnf("dns query failed: %v (dropped %d total)", err, dropped)
					}
				}
				return
			}
			_, _ = pc.WriteTo(resp, remote)
		}(pkt, addr, udpAddr)
	}
}

func (e *tsEngine) watchLoop(ctx context.Context, lb *ipnlocal.LocalBackend, notifyCh chan struct{}) {
	go lb.WatchNotifications(ctx, ipn.NotifyInitialState|ipn.NotifyInitialPrefs, func() {}, func(n *ipn.Notify) bool {
		if n == nil {
			return ctx.Err() == nil
		}
		changed := false
		e.stateMu.Lock()
		if n.State != nil {
			if e.lastState != *n.State {
				e.lastState = *n.State
				changed = true
			}
			if *n.State == ipn.Running {
				e.browseToURL = ""
				e.lastErrMsg = ""
			}
		}
		if n.BrowseToURL != nil && e.browseToURL != *n.BrowseToURL {
			e.browseToURL = *n.BrowseToURL
			changed = true
		}
		if n.LoginFinished != nil {
			e.browseToURL = ""
			e.lastErrMsg = ""
			changed = true
		}
		if n.ErrMessage != nil && e.lastErrMsg != *n.ErrMessage {
			e.lastErrMsg = *n.ErrMessage
			changed = true
		}
		e.stateMu.Unlock()

		if n.SelfChange != nil || changed {
			select {
			case notifyCh <- struct{}{}:
			default:
			}
		}
		return ctx.Err() == nil
	})

	var timer *time.Timer
	for {
		select {
		case <-ctx.Done():
			if timer != nil {
				timer.Stop()
			}
			return
		case <-notifyCh:
			if timer == nil {
				timer = time.NewTimer(180 * time.Millisecond)
			} else {
				timer.Reset(180 * time.Millisecond)
			}
		case <-func() <-chan time.Time {
			if timer == nil {
				return nil
			}
			return timer.C
		}():
			timer = nil
			e.emitCurrentStatus()
		}
	}
}

func (e *tsEngine) emitCurrentStatus() {
	e.mu.Lock()
	if !e.running {
		e.mu.Unlock()
		return
	}
	snap := e.buildSnapshotLocked(false)
	e.mu.Unlock()

	raw, err := json.Marshal(snap)
	if err != nil {
		return
	}
	C.catts_emit_event(C.CString(string(raw)))
}

func (e *tsEngine) ApplyConfig(params UpdateConfigParams) (StatusSnapshot, error) {
	e.mu.Lock()
	defer e.mu.Unlock()

	if !e.running || e.lb == nil {
		return StatusSnapshot{}, errors.New("tailscale engine is not running")
	}

	oldBypass := e.protectSockets.Swap(params.BypassVpn)
	if oldBypass != params.BypassVpn {
		cattsInfof("engine protectSockets changed: %v -> %v", oldBypass, params.BypassVpn)
	}
	desiredControl := normalizeControlURL(params.ControlURL)
	curPrefs := e.lb.Prefs()
	curControl := ipn.DefaultControlURL
	if curPrefs.Valid() && curPrefs.ControlURL() != "" {
		curControl = normalizeControlURL(curPrefs.ControlURL())
	}

	if desiredControl != curControl {
		next := ipn.NewPrefs()
		if curPrefs.Valid() {
			next = curPrefs.AsStruct()
		}
		next.ControlURL = desiredControl
		next.Hostname = strings.TrimSpace(params.Hostname)
		next.RouteAll = params.AcceptRoutes
		next.CorpDNS = params.AcceptDns
		next.ShieldsUp = params.ShieldsUp
		next.ExitNodeID = tailcfg.StableNodeID(strings.TrimSpace(params.ExitNodeID))
		if next.ExitNodeID == "" {
			next.ExitNodeIP = netip.Addr{}
		}
		next.ExitNodeAllowLANAccess = params.ExitNodeAllowLan
		next.WantRunning = params.WantRunning
		if err := e.lb.Start(ipn.Options{UpdatePrefs: next}); err != nil {
			return StatusSnapshot{}, err
		}
	} else {
		mp := &ipn.MaskedPrefs{
			HostnameSet:               true,
			RouteAllSet:               true,
			CorpDNSSet:                true,
			ShieldsUpSet:              true,
			ExitNodeIDSet:             true,
			ExitNodeIPSet:             true,
			ExitNodeAllowLANAccessSet: true,
			WantRunningSet:            true,
		}
		mp.Hostname = strings.TrimSpace(params.Hostname)
		mp.RouteAll = params.AcceptRoutes
		mp.CorpDNS = params.AcceptDns
		mp.ShieldsUp = params.ShieldsUp
		mp.ExitNodeID = tailcfg.StableNodeID(strings.TrimSpace(params.ExitNodeID))
		mp.ExitNodeAllowLANAccess = params.ExitNodeAllowLan
		mp.WantRunning = params.WantRunning
		if _, err := e.lb.EditPrefs(mp); err != nil {
			return StatusSnapshot{}, err
		}
	}

	if oldBypass != params.BypassVpn {
		_ = e.lb.DebugRebind()
	}

	e.signalNotify()
	return e.buildSnapshotLocked(false), nil
}

func (e *tsEngine) StartLoginInteractive() (StatusSnapshot, error) {
	e.mu.Lock()
	defer e.mu.Unlock()

	if !e.running || e.lb == nil {
		return StatusSnapshot{}, errors.New("tailscale engine is not running")
	}

	e.stateMu.Lock()
	e.lastErrMsg = ""
	e.stateMu.Unlock()

	ctx, cancel := context.WithTimeout(e.ctx, 15*time.Second)
	defer cancel()
	if err := e.lb.StartLoginInteractive(ctx); err != nil {
		return StatusSnapshot{}, err
	}
	return e.buildSnapshotLocked(false), nil
}

func (e *tsEngine) LoginWithAuthKey(authKey, controlURL string) (StatusSnapshot, error) {
	e.mu.Lock()
	defer e.mu.Unlock()

	if !e.running || e.lb == nil {
		return StatusSnapshot{}, errors.New("tailscale engine is not running")
	}

	key := strings.TrimSpace(authKey)
	if key == "" {
		return StatusSnapshot{}, errors.New("auth key cannot be empty")
	}

	prefs := ipn.NewPrefs()
	if cur := e.lb.Prefs(); cur.Valid() {
		prefs = cur.AsStruct()
	}
	prefs.WantRunning = true
	if strings.TrimSpace(controlURL) != "" {
		prefs.ControlURL = normalizeControlURL(controlURL)
	}

	e.stateMu.Lock()
	e.browseToURL = ""
	e.lastErrMsg = ""
	e.stateMu.Unlock()

	if err := e.lb.Start(ipn.Options{
		UpdatePrefs: prefs,
		AuthKey:     key,
	}); err != nil {
		return StatusSnapshot{}, err
	}
	e.signalNotify()
	return e.buildSnapshotLocked(false), nil
}

func (e *tsEngine) Logout() (StatusSnapshot, error) {
	e.mu.Lock()
	defer e.mu.Unlock()

	if !e.running || e.lb == nil {
		return StatusSnapshot{}, errors.New("tailscale engine is not running")
	}

	e.stateMu.Lock()
	e.browseToURL = ""
	e.lastErrMsg = ""
	e.stateMu.Unlock()

	ctx, cancel := context.WithTimeout(e.ctx, 15*time.Second)
	defer cancel()
	if err := e.lb.Logout(ctx, ipnauth.Self); err != nil {
		return StatusSnapshot{}, err
	}
	e.signalNotify()
	return e.buildSnapshotLocked(false), nil
}

func (e *tsEngine) GetStatus(includePeers bool) StatusSnapshot {
	e.mu.Lock()
	defer e.mu.Unlock()
	return e.buildSnapshotLocked(includePeers)
}

func (e *tsEngine) UpdateNetwork(ifname, gateway, dnsCsv string, networkChanged bool) {
	e.mu.Lock()
	dnsCfg := e.osDNS
	netMon := e.netMon
	lb := e.lb
	sys := e.sys
	running := e.running
	e.mu.Unlock()

	if !running {
		return
	}

	var servers []string
	for _, s := range strings.Split(dnsCsv, ",") {
		s = strings.TrimSpace(s)
		if s != "" {
			servers = append(servers, s)
		}
	}

	dnsChanged := false
	if dnsCfg != nil {
		dnsChanged = dnsCfg.SetBaseServers(servers)
	}
	updateAndroidRouteHints(strings.TrimSpace(gateway), strings.TrimSpace(ifname))

	if dnsChanged && sys != nil {
		if dm, ok := sys.DNSManager.GetOK(); ok && dm != nil {
			_ = dm.RecompileDNSConfig()
		}
	}
	if netMon != nil && (networkChanged || dnsChanged) {
		netMon.InjectEvent()
	}
	if lb != nil && networkChanged {
		_ = lb.DebugRebind()
	}
}

func (e *tsEngine) Rebind() {
	e.mu.Lock()
	lb := e.lb
	running := e.running
	e.mu.Unlock()
	if running && lb != nil {
		_ = lb.DebugRebind()
	}
}

func (e *tsEngine) FreeMemory() {
	runtime.GC()
	debug.FreeOSMemory()
}

func (e *tsEngine) Stop() {
	e.mu.Lock()
	defer e.mu.Unlock()
	cattsInfof("engine Stop requested")
	e.cleanupLocked()
}

func (e *tsEngine) cleanupLocked() {
	cattsInfof("engine cleanup: running=%v", e.running)
	e.running = false
	notifyTriggerMu.Lock()
	e.notifyTrigger = nil
	notifyTriggerMu.Unlock()

	if e.cancel != nil {
		e.cancel()
		e.cancel = nil
	}
	if e.socksListener != nil {
		_ = e.socksListener.Close()
		e.socksListener = nil
	}
	if e.dnsConn != nil {
		_ = e.dnsConn.Close()
		e.dnsConn = nil
	}
	if e.lb != nil {
		e.lb.Shutdown()
		e.lb = nil
	}
	e.sys = nil
	e.netMon = nil
	e.osRouter = nil
	e.osDNS = nil
	e.socksPort = 0
	e.dnsPort = 0

	clearAndroidSocketHooks()
	net.DefaultResolver = origDefaultRes

	runtime.GC()
	debug.FreeOSMemory()
	logMemoryStats("cleanup")
}

func (e *tsEngine) buildSnapshotLocked(includePeers bool) StatusSnapshot {
	snap := StatusSnapshot{
		Running:         e.running,
		Version:         tsVersionString(),
		SocksPort:       e.socksPort,
		SocksUsername:   e.socksUsername,
		SocksPassword:   e.socksPassword,
		DnsPort:         e.dnsPort,
		SelfIPs:         []string{},
		SplitDnsDomains: []string{},
		SubnetRoutes:    []string{},
		PeerHosts:       map[string]string{},
		Peers:           []PeerInfo{},
		Health:          []string{},
	}

	e.stateMu.RLock()
	if e.lastState != ipn.NoState {
		snap.BackendState = e.lastState.String()
	} else {
		snap.BackendState = "Stopped"
	}
	snap.BrowseToURL = e.browseToURL
	snap.ErrorMessage = e.lastErrMsg
	e.stateMu.RUnlock()

	if !e.running || e.lb == nil {
		snap.BackendState = "Stopped"
		return snap
	}

	st := e.lb.Status()
	if st != nil {
		if st.BackendState != "" {
			snap.BackendState = st.BackendState
		}
		if st.AuthURL != "" {
			snap.BrowseToURL = st.AuthURL
		}
		for _, ip := range st.TailscaleIPs {
			snap.SelfIPs = append(snap.SelfIPs, ip.String())
		}
		if st.Self != nil {
			snap.SelfHostName = st.Self.HostName
			snap.SelfDNSName = strings.TrimSuffix(st.Self.DNSName, ".")
			if profile, ok := st.User[st.Self.UserID]; ok {
				snap.LoginName = profile.LoginName
			}
		}
		if st.CurrentTailnet != nil {
			snap.TailnetName = st.CurrentTailnet.Name
			snap.MagicDNSSuffix = strings.TrimSuffix(st.CurrentTailnet.MagicDNSSuffix, ".")
		} else if st.MagicDNSSuffix != "" {
			snap.MagicDNSSuffix = strings.TrimSuffix(st.MagicDNSSuffix, ".")
		}
		if st.ExitNodeStatus != nil {
			snap.ExitNodeID = string(st.ExitNodeStatus.ID)
			snap.ExitNodeOnline = st.ExitNodeStatus.Online
		}
		if len(st.Health) > 0 {
			snap.Health = slices.Clone(st.Health)
		}

		snap.PeerCount = len(st.Peer)
		for _, ps := range st.Peer {
			if ps == nil {
				continue
			}
			if ps.Online {
				snap.OnlinePeerCount++
			}
			shortHost := strings.ToLower(strings.TrimSpace(ps.HostName))
			if shortHost == "" && ps.DNSName != "" {
				shortHost = strings.ToLower(strings.Split(strings.TrimSuffix(ps.DNSName, "."), ".")[0])
			}
			if shortHost != "" {
				var v4, v6 string
				for _, ip := range ps.TailscaleIPs {
					if ip.Is4() && v4 == "" {
						v4 = ip.String()
					} else if ip.Is6() && v6 == "" {
						v6 = ip.String()
					}
				}
				if v4 != "" {
					snap.PeerHosts[shortHost] = v4
				} else if v6 != "" {
					snap.PeerHosts[shortHost] = v6
				}
			}

			if includePeers {
				pi := PeerInfo{
					ID:             string(ps.ID),
					HostName:       ps.HostName,
					DNSName:        strings.TrimSuffix(ps.DNSName, "."),
					OS:             ps.OS,
					TailscaleIPs:   []string{},
					Online:         ps.Online,
					Active:         ps.Active,
					CurAddr:        ps.CurAddr,
					Relay:          ps.Relay,
					Protocol:       ps.Protocol,
					ExitNode:       ps.ExitNode,
					ExitNodeOption: ps.ExitNodeOption,
					PrimaryRoutes:  []string{},
					RxBytes:        ps.RxBytes,
					TxBytes:        ps.TxBytes,
				}
				for _, ip := range ps.TailscaleIPs {
					pi.TailscaleIPs = append(pi.TailscaleIPs, ip.String())
				}
				if ps.PrimaryRoutes != nil {
					for _, r := range ps.PrimaryRoutes.All() {
						pi.PrimaryRoutes = append(pi.PrimaryRoutes, r.String())
					}
				}
				snap.Peers = append(snap.Peers, pi)
			}
		}

		if includePeers && len(snap.Peers) > 1 {
			slices.SortFunc(snap.Peers, func(a, b PeerInfo) int {
				if a.Online != b.Online {
					if a.Online {
						return -1
					}
					return 1
				}
				return strings.Compare(strings.ToLower(a.HostName), strings.ToLower(b.HostName))
			})
		}
	}

	if nm := e.lb.NetMapNoPeers(); nm != nil {
		if snap.MagicDNSSuffix == "" && nm.DNS.Proxied && len(nm.DNS.Domains) > 0 {
			snap.MagicDNSSuffix = strings.TrimSuffix(nm.DNS.Domains[0], ".")
		}
		for suffix := range nm.DNS.Routes {
			cleaned := strings.TrimPrefix(strings.TrimSuffix(suffix, "."), ".")
			if cleaned != "" {
				snap.SplitDnsDomains = append(snap.SplitDnsDomains, cleaned)
			}
		}
		slices.Sort(snap.SplitDnsDomains)
		snap.SplitDnsDomains = slices.Compact(snap.SplitDnsDomains)
	}

	if e.osRouter != nil {
		if routes := e.osRouter.AcceptedSubnetRoutes(); len(routes) > 0 {
			snap.SubnetRoutes = routes
		}
	}

	return snap
}
