package `is`.xyz.mpv

import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.util.Log
import android.preference.PreferenceManager
import java.io.File

/**
 * Manages an optional custom Vulkan driver (typically Turnip) that is loaded
 * through libadrenotools. The driver is copied into app-private storage and
 * handed to libmpv before the Vulkan context is created.
 *
 * Only 64-bit ARM builds include libadrenotools; on other ABIs [isSupported]
 * returns false and the stock Vulkan loader is used.
 */
object TurnipDriverManager {
    private const val TAG = "TurnipDriver"
    private const val PREFS = "turnip_driver"
    private const val KEY_NAME = "driver_name"
    private const val DRIVER_DIR = "vulkan_drivers"

    /** Whether this process has successfully installed a custom driver. */
    private var applied = false

    fun isSupported(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && AdrenoToolsBridge.isSupported()

    fun driverDir(context: Context): File =
        File(context.filesDir, DRIVER_DIR).apply { mkdirs() }

    fun installedDriver(context: Context): File? {
        val name = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_NAME, null) ?: return null
        val file = File(driverDir(context), name)
        return file.takeIf { it.isFile }
    }

    fun driverSummary(context: Context): String? = installedDriver(context)?.name

    /** Import a user-selected .so file, replacing any previously installed driver. */
    fun importDriver(context: Context, uri: Uri): Boolean {
        val displayName = queryDisplayName(context, uri) ?: "custom_vulkan_driver.so"
        val safeName = sanitizeName(displayName)
        val dir = driverDir(context)
        val target = File(dir, safeName)
        return try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            } ?: return false
            if (!isArm64Elf(target)) {
                Log.e(TAG, "Selected file is not an arm64 ELF shared library")
                target.delete()
                return false
            }
            // Drop any other driver that may have been installed before.
            dir.listFiles()?.forEach { if (it != target) it.delete() }
            target.setReadable(true, false)
            target.setExecutable(true, false)
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_NAME, target.name).apply()
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to import driver", e)
            target.delete()
            false
        }
    }

    fun clearDriver(context: Context) {
        val dir = driverDir(context)
        dir.listFiles()?.forEach { it.delete() }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove(KEY_NAME).apply()
        if (applied)
            forceClearActiveDriver()
    }

    /**
     * Activate the configured driver for the next libmpv instance. Must be
     * called before libmpv creates its Vulkan context (i.e. before
     * [MPVLib.init]).
     */
    fun applyToMpv(context: Context) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val driver = installedDriver(context)
        if (driver == null || !prefs.getBoolean("gpu_next", false)) {
            clearActiveDriver()
            return
        }
        if (!isSupported()) {
            clearActiveDriver()
            return
        }

        val tmpDir = File(context.cacheDir, "vulkan_tmp").apply { mkdirs() }
        // libadrenotools concatenates the directory and the file name directly.
        val driverDirPath = driver.parentFile!!.absolutePath.trimEnd('/') + "/"
        val ok = runCatching {
            AdrenoToolsBridge.setupCustomDriver(
                tmpDir.absolutePath,
                context.applicationInfo.nativeLibraryDir,
                driverDirPath,
                driver.name
            )
        }.getOrDefault(false)
        applied = ok
        if (ok) {
            Log.i(TAG, "Using custom Vulkan driver ${driver.name}")
        } else {
            Log.w(TAG, "Could not load ${driver.name}; using system Vulkan")
            forceClearActiveDriver()
        }
    }

    private fun clearActiveDriver() {
        if (applied)
            forceClearActiveDriver()
    }

    private fun forceClearActiveDriver() {
        applied = false
        if (AdrenoToolsBridge.isLoaded())
            runCatching { AdrenoToolsBridge.clearCustomDriver() }
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (index >= 0) cursor.getString(index) else null
                    } else null
                }
        }.getOrNull()
    }

    private fun sanitizeName(name: String): String {
        var base = name.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
        if (base.isEmpty() || base == "." || base == "..")
            base = "custom_vulkan_driver.so"
        if (!base.endsWith(".so", ignoreCase = true))
            base += ".so"
        return base
    }

    /** Basic sanity check: an ELF file for AArch64 (e_machine == 183). */
    private fun isArm64Elf(file: File): Boolean = runCatching {
        file.inputStream().use { input ->
            val header = ByteArray(20)
            if (input.read(header) < header.size) {
                false
            } else if (header[0] != 0x7f.toByte() || header[1] != 'E'.code.toByte() ||
                header[2] != 'L'.code.toByte() || header[3] != 'F'.code.toByte()) {
                false
            } else {
                val littleEndian = header[5] == 1.toByte()
                val machine = if (littleEndian)
                    (header[18].toInt() and 0xff) or ((header[19].toInt() and 0xff) shl 8)
                else
                    (header[19].toInt() and 0xff) or ((header[18].toInt() and 0xff) shl 8)
                machine == 183 // EM_AARCH64
            }
        }
    }.getOrDefault(false)
}
