//go:build !android

package main

func setAndroidSocketHooks(func(int) error, func(int) error) {}
func clearAndroidSocketHooks()                             {}
func updateAndroidRouteHints(string, string)               {}
