package com.catclub.tailscale;

import android.os.ParcelFileDescriptor;

interface IVpnProtector {
    boolean protect(in ParcelFileDescriptor fd);
}
