package me.rerere.rikkahub.data.repository

import java.net.URI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Contract for the default passed by both install UI and official-workspace import.
 * This local test does not download or install a Rootfs.
 */
class RootfsDefaultSourceTest {
    @Test
    fun `default rootfs source follows official 3 3 1 Ubuntu image`() {
        val source = URI(DEFAULT_ROOTFS_URL)

        assertEquals("https", source.scheme)
        assertEquals("cdimage.ubuntu.com", source.host)
        assertEquals("/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.3-base-arm64.tar.gz", source.path)
        assertNull(source.rawQuery)
        assertNull(source.rawFragment)
    }
}
