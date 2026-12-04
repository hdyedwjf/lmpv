package `is`.xyz.mpv

import android.os.Build
import android.util.Log

/**
 * Lazy wrapper around libadrenotools. The bridge library is only built for
 * arm64 and is loaded the first time it is actually needed, so devices that
 * never use a custom Vulkan driver are unaffected.
 */
internal object AdrenoToolsBridge {
    private const val TAG = "AdrenoTools"
    private val loaded: Boolean =
        if (Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a") {
            runCatching {
                System.loadLibrary("adrenotools_bridge")
                true
            }.getOrElse {
                Log.e(TAG, "libadrenotools bridge unavailable", it)
                false
            }
        } else {
            false
        }

    fun isLoaded(): Boolean = loaded
    fun isSupported(): Boolean = loaded

    external fun setupCustomDriver(
        tmpDir: String, hookLibDir: String, driverDir: String, driverName: String
    ): Boolean
    external fun clearCustomDriver()
}
