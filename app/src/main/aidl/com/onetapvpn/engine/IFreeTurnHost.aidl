package com.onetapvpn.engine;

import android.os.ParcelFileDescriptor;

interface IFreeTurnHost {
    boolean protect(in ParcelFileDescriptor socket);
    oneway void status(String phase, boolean transportReady, long handshakeAgeSec, long observedAtMillis);
    oneway void failed(int code);
    oneway void captcha(String url, boolean manual);
}
