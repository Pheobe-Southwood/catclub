package com.catclub.tailscale;

oneway interface ITailscaleCallback {
    void onStatusChanged(String statusJson);
}
