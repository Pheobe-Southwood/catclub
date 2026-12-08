package com.catclub.tailscale;

import com.catclub.tailscale.IVpnProtector;
import com.catclub.tailscale.ITailscaleCallback;

interface ITailscaleService {
    String startEngine(String startParamsJson);
    void stopEngine();
    String applyConfig(String updateParamsJson);
    String startLoginInteractive();
    String loginWithAuthKey(String authKey, String controlUrl);
    String logout();
    String getStatusJson(boolean includePeers);
    void setVpnProtector(IVpnProtector protector);
    void registerCallback(ITailscaleCallback callback);
    void unregisterCallback(ITailscaleCallback callback);
    void rebind();
    String getVersion();
}
