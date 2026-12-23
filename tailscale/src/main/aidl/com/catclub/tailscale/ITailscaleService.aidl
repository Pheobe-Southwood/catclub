package com.catclub.tailscale;

import android.os.IBinder;
import com.catclub.tailscale.IVpnProtector;
import com.catclub.tailscale.ITailscaleCallback;

interface ITailscaleService {
    String startEngine(String startParamsJson, boolean managed, IBinder ownerToken);
    void stopEngine(String reason, boolean managed);
    String applyConfig(String updateParamsJson, boolean managed);
    String startLoginInteractive();
    String loginWithAuthKey(String authKey, String controlUrl);
    String logout();
    String getStatusJson(boolean includePeers);
    void setVpnProtector(IVpnProtector protector);
    void clearVpnProtector(IVpnProtector protector);
    void registerCallback(ITailscaleCallback callback);
    void unregisterCallback(ITailscaleCallback callback);
    void rebind();
    String getVersion();
    String getDiagnosticsJson();
    oneway void debugKillProcess();
}
