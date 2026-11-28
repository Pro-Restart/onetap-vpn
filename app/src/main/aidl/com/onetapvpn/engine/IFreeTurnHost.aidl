package com.onetapvpn.engine;

import android.os.ParcelFileDescriptor;

interface IFreeTurnHost {
    boolean protect(in ParcelFileDescriptor socket);
    oneway void status(boolean transportReady, boolean handshake);
    oneway void failed(int code);
    oneway void captcha(String url, boolean manual);
}
