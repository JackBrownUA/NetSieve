package io.github.jackbrownua.netsieve.core

import android.util.Log

object NativeBridge {

    private const val TAG = "NetSieveBridge"

    @Volatile
    private var loaded = false

    fun ensureLoaded(): Boolean {
        if (loaded) return true
        return try {
            System.loadLibrary("netsieve")
            loaded = true
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to load libnetsieve.so", t)
            false
        }
    }

    fun abi(): String = if (ensureLoaded()) nativeAbi() else "native library not loaded"

    fun runByeDpi(args: Array<String>): Int =
        if (ensureLoaded()) nativeRunByeDpi(args) else -1

    fun stopByeDpi() {
        if (ensureLoaded()) {
            nativeStopByeDpi()
        }
    }

    @JvmStatic
    private external fun nativeAbi(): String

    @JvmStatic
    private external fun nativeRunByeDpi(args: Array<String>): Int

    @JvmStatic
    private external fun nativeStopByeDpi()
}
