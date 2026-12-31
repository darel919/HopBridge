package com.github.darel919.hopbridge.enhanced;

import android.os.ParcelFileDescriptor;

interface IShizukuTetherService {
    int probe();
    String serviceInfo();
    void destroy();
    int contractVersion();
    String createTestTun();
    ParcelFileDescriptor duplicateTunFileDescriptor();
    long awaitTestNetworkHandle(int timeoutMillis);
    void setPreferTestNetworks(boolean prefer, long routeEpoch, long networkHandle);
    String releaseTestNetwork();
}
