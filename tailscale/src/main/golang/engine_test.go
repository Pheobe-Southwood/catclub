package main

import (
	"encoding/json"
	"fmt"
	"io"
	"net"
	"strings"
	"testing"
	"time"
)

func TestParseAndroidInterfacesJSON(t *testing.T) {
	raw := `[
		{
			"name": "lo",
			"index": 1,
			"mtu": 65536,
			"up": true,
			"broadcast": false,
			"loopback": true,
			"pointToPoint": false,
			"multicast": false,
			"addrs": [
				{"ip": "127.0.0.1", "prefixLen": 8},
				{"ip": "::1", "prefixLen": 128}
			]
		},
		{
			"name": "wlan0",
			"index": 12,
			"mtu": 1500,
			"up": true,
			"broadcast": true,
			"loopback": false,
			"pointToPoint": false,
			"multicast": true,
			"addrs": [
				{"ip": "192.168.1.42", "prefixLen": 24},
				{"ip": "fe80::1%wlan0", "prefixLen": 64}
			]
		}
	]`

	ifaces, err := parseAndroidInterfacesJSON(raw)
	if err != nil {
		t.Fatalf("parseAndroidInterfacesJSON failed: %v", err)
	}
	if len(ifaces) != 2 {
		t.Fatalf("expected 2 interfaces, got %d", len(ifaces))
	}
	if ifaces[1].Name != "wlan0" || !ifaces[1].IsUp() || ifaces[1].IsLoopback() {
		t.Fatalf("unexpected wlan0 metadata: %+v", ifaces[1].Interface)
	}
	addrs, err := ifaces[1].Addrs()
	if err != nil {
		t.Fatalf("wlan0.Addrs failed: %v", err)
	}
	if len(addrs) != 2 {
		t.Fatalf("expected 2 addrs on wlan0, got %d", len(addrs))
	}
}

func TestEngineStartLifecycleE2E(t *testing.T) {
	if testing.Short() {
		t.Skip("skipping engine integration test in short mode")
	}

	origFetch := fetchAndroidInterfacesJSON
	fetchAndroidInterfacesJSON = func() string {
		return `[
			{
				"name": "lo",
				"index": 1,
				"mtu": 65536,
				"up": true,
				"broadcast": false,
				"loopback": true,
				"pointToPoint": false,
				"multicast": false,
				"addrs": [{"ip": "127.0.0.1", "prefixLen": 8}]
			},
			{
				"name": "wlan0",
				"index": 12,
				"mtu": 1500,
				"up": true,
				"broadcast": true,
				"loopback": false,
				"pointToPoint": false,
				"multicast": true,
				"addrs": [{"ip": "10.0.2.15", "prefixLen": 24}]
			}
		]`
	}
	defer func() {
		fetchAndroidInterfacesJSON = origFetch
	}()

	eng := &tsEngine{}
	snap, err := eng.Start(StartParams{
		StateDir:  t.TempDir(),
		Hostname:  "catclub-e2e",
		BypassVpn: false,
	})
	if err != nil {
		t.Fatalf("eng.Start failed: %v", err)
	}
	defer eng.Stop()

	if !snap.Running {
		t.Fatalf("expected Running=true, got false")
	}
	if snap.SocksPort <= 0 || snap.DnsPort <= 0 {
		t.Fatalf("expected valid ephemeral ports, got socks=%d dns=%d", snap.SocksPort, snap.DnsPort)
	}
	if snap.SocksUsername == "" || snap.SocksPassword == "" {
		t.Fatalf("expected non-empty SOCKS5 credentials")
	}

	rawJSON, err := json.Marshal(snap)
	if err != nil {
		t.Fatalf("json.Marshal(snap) failed: %v", err)
	}
	if strings.Contains(string(rawJSON), ":null") {
		t.Fatalf("StatusSnapshot JSON contains null field: %s", string(rawJSON))
	}

	// Verify RFC 1928/1929 SOCKS5 server accepts authenticated handshake.
	conn, err := net.DialTimeout("tcp", fmt.Sprintf("127.0.0.1:%d", snap.SocksPort), 3*time.Second)
	if err != nil {
		t.Fatalf("dial SOCKS5 failed: %v", err)
	}
	defer conn.Close()
	_ = conn.SetDeadline(time.Now().Add(3 * time.Second))

	if _, err := conn.Write([]byte{0x05, 0x01, 0x02}); err != nil {
		t.Fatalf("write SOCKS5 greeting: %v", err)
	}
	methodResp := make([]byte, 2)
	if _, err := io.ReadFull(conn, methodResp); err != nil {
		t.Fatalf("read SOCKS5 method resp: %v", err)
	}
	if methodResp[0] != 0x05 || methodResp[1] != 0x02 {
		t.Fatalf("unexpected SOCKS5 method response: %v", methodResp)
	}

	authReq := make([]byte, 0, 3+len(snap.SocksUsername)+len(snap.SocksPassword))
	authReq = append(authReq, 0x01, byte(len(snap.SocksUsername)))
	authReq = append(authReq, snap.SocksUsername...)
	authReq = append(authReq, byte(len(snap.SocksPassword)))
	authReq = append(authReq, snap.SocksPassword...)
	if _, err := conn.Write(authReq); err != nil {
		t.Fatalf("write SOCKS5 auth: %v", err)
	}
	authResp := make([]byte, 2)
	if _, err := io.ReadFull(conn, authResp); err != nil {
		t.Fatalf("read SOCKS5 auth resp: %v", err)
	}
	if authResp[0] != 0x01 || authResp[1] != 0x00 {
		t.Fatalf("SOCKS5 authentication failed: %v", authResp)
	}

	// Verify that the engine can be stopped and restarted in the same process
	// after all listeners and the LocalBackend have been cleaned up.
	eng.Stop()
	restarted, err := eng.Start(StartParams{
		StateDir:  t.TempDir(),
		Hostname:  "catclub-e2e-restarted",
		BypassVpn: false,
	})
	if err != nil {
		t.Fatalf("eng.Start after Stop failed: %v", err)
	}
	if !restarted.Running || restarted.SocksPort <= 0 || restarted.DnsPort <= 0 {
		t.Fatalf("unexpected restarted snapshot: %+v", restarted)
	}
	eng.Stop()
}
