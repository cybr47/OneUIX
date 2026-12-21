package io.github.soclear.oneuix.common

import kotlinx.serialization.Serializable
import java.io.InputStream

@Serializable
data class FodConfig(
    /** Hides the lock screen fingerprint glyph. */
    val hideIcon: Boolean = false,
    /**
     * Hides fingerprint help, failure and error text ("Keep your finger on the sensor a little
     * longer", ...). Null in settings saved before this was its own switch: those followed
     * [hideIcon], and keep doing so until the switch is changed.
     */
    val hideHints: Boolean? = null,
) {
    /** Whether fingerprint hints are hidden, with older settings following [hideIcon]. */
    val hintsHidden: Boolean get() = hideHints ?: hideIcon

    /** Whether any FOD visual is hidden. */
    val active: Boolean get() = hideIcon || hintsHidden

    companion object {
        // A package-targeted notification only: receivers read the trusted remote file.
        val changeAction = BuildConfig.MODULE_APPLICATION_ID + ".FOD_CHANGED"
        val changePermission = BuildConfig.MODULE_APPLICATION_ID + ".permission.FOD_REFRESH"

        fun readBounded(input: InputStream, limit: Int): ByteArray {
            require(limit > 0)
            val output = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count == -1) break
                if (count == 0) {
                    // Some provider streams make no progress on a bulk read.
                    val next = input.read()
                    if (next == -1) break
                    require(output.size() < limit) { "File is too large" }
                    output.write(next)
                } else {
                    require(output.size().toLong() + count <= limit) { "File is too large" }
                    output.write(buffer, 0, count)
                }
            }
            return output.toByteArray()
        }
    }
}
