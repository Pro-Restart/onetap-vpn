package com.onetapvpn.engine

import android.net.VpnService

internal object SingboxRuntimeBinding {
    val runtime: SingboxRuntime? = null
    fun attach(service: VpnService) = Unit
    fun detach(service: VpnService) = Unit
    fun tunnelDns(): String? = null
}
