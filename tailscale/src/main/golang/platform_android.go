//go:build android

package main

import (
	"tailscale.com/net/netmon"
	"tailscale.com/net/netns"
)

func setAndroidSocketHooks(protectFn func(int) error, bindFn func(int) error) {
	netns.SetAndroidProtectFunc(protectFn)
	netns.SetAndroidBindToNetworkFunc(bindFn)
}

func clearAndroidSocketHooks() {
	netns.SetAndroidProtectFunc(nil)
	netns.SetAndroidBindToNetworkFunc(nil)
}

func updateAndroidRouteHints(gateway, ifname string) {
	netmon.UpdateLastKnownDefaultGateway(gateway)
	netmon.UpdateLastKnownDefaultRouteInterface(ifname)
}
