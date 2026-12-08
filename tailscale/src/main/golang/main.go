package main

/*
#include <stdlib.h>
#include "bridge.h"
*/
import "C"

import (
	"encoding/json"
	"unsafe"

	_ "tailscale.com/feature/condregister"
)

func init() {
	fetchAndroidInterfacesJSON = func() string {
		cStr := C.catts_get_interfaces()
		if cStr == nil {
			return "[]"
		}
		defer C.free(unsafe.Pointer(cStr))
		return C.GoString(cStr)
	}
}

func marshalResult(snap StatusSnapshot, err error) *C.char {
	if err != nil {
		snap.ErrorMessage = err.Error()
	}
	raw, mErr := json.Marshal(snap)
	if mErr != nil {
		fallback, _ := json.Marshal(StatusSnapshot{ErrorMessage: mErr.Error()})
		return C.CString(string(fallback))
	}
	return C.CString(string(raw))
}

//export tsRegisterCallbacks
func tsRegisterCallbacks(protectFn, bindFn, eventFn, ifacesFn C.uintptr_t) {
	C.catts_set_callbacks(protectFn, bindFn, eventFn, ifacesFn)
}

//export tsStart
func tsStart(paramsJson *C.char) *C.char {
	var params StartParams
	if paramsJson != nil {
		if err := json.Unmarshal([]byte(C.GoString(paramsJson)), &params); err != nil {
			return marshalResult(StatusSnapshot{}, err)
		}
	}
	snap, err := globalEngine.Start(params)
	return marshalResult(snap, err)
}

//export tsStop
func tsStop() {
	globalEngine.Stop()
}

//export tsApplyConfig
func tsApplyConfig(paramsJson *C.char) *C.char {
	var params UpdateConfigParams
	if paramsJson != nil {
		if err := json.Unmarshal([]byte(C.GoString(paramsJson)), &params); err != nil {
			return marshalResult(StatusSnapshot{}, err)
		}
	}
	snap, err := globalEngine.ApplyConfig(params)
	return marshalResult(snap, err)
}

//export tsStartLoginInteractive
func tsStartLoginInteractive() *C.char {
	snap, err := globalEngine.StartLoginInteractive()
	return marshalResult(snap, err)
}

//export tsLoginWithAuthKey
func tsLoginWithAuthKey(authKey, controlUrl *C.char) *C.char {
	var k, u string
	if authKey != nil {
		k = C.GoString(authKey)
	}
	if controlUrl != nil {
		u = C.GoString(controlUrl)
	}
	snap, err := globalEngine.LoginWithAuthKey(k, u)
	return marshalResult(snap, err)
}

//export tsLogout
func tsLogout() *C.char {
	snap, err := globalEngine.Logout()
	return marshalResult(snap, err)
}

//export tsGetStatus
func tsGetStatus(includePeers C.int) *C.char {
	snap := globalEngine.GetStatus(includePeers != 0)
	return marshalResult(snap, nil)
}

//export tsUpdateNetwork
func tsUpdateNetwork(ifname, gateway, dnsCsv *C.char, networkChanged C.int) {
	var ifn, gw, dns string
	if ifname != nil {
		ifn = C.GoString(ifname)
	}
	if gateway != nil {
		gw = C.GoString(gateway)
	}
	if dnsCsv != nil {
		dns = C.GoString(dnsCsv)
	}
	globalEngine.UpdateNetwork(ifn, gw, dns, networkChanged != 0)
}

//export tsRebind
func tsRebind() {
	globalEngine.Rebind()
}

//export tsFreeMemory
func tsFreeMemory() {
	globalEngine.FreeMemory()
}

//export tsVersion
func tsVersion() *C.char {
	return C.CString(tsVersionString())
}

//export tsFreeString
func tsFreeString(ptr unsafe.Pointer) {
	C.free(ptr)
}

func main() {}
