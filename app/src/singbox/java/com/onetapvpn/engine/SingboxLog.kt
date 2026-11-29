package com.onetapvpn.engine

import android.util.Log
import java.io.IOException
import kotlinx.coroutines.CancellationException

internal class SingboxPlatformFailure(message: String) : IOException(message)

internal object SingboxLog {
    private const val TAG = "XraySingbox"

    fun event(message: String) {
        Log.d(TAG, message)
    }

    fun failed(stage: String, failure: Throwable) {
        // Native exceptions can embed profiles, URLs or addresses. Only log local messages.
        val detail = (failure as? SingboxPlatformFailure)?.message ?: failure.javaClass.simpleName
        Log.w(TAG, "$stage failed ($detail)")
    }

    inline fun <T> stage(name: String, action: () -> T): T {
        try {
            return action()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            failed(name, failure)
            throw failure
        } catch (failure: LinkageError) {
            failed(name, failure)
            throw failure
        }
    }
}
