package com.onetapvpn.engine;

import android.os.ParcelFileDescriptor;
import com.onetapvpn.engine.IFreeTurnHost;

oneway interface IFreeTurnWorker {
    void start(String config, boolean relay, in ParcelFileDescriptor tun, IFreeTurnHost host);
    void stop();
}
