package ms.magnus.sdk

import java.io.File
import ms.magnus.sdk.core.MagnusVersion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class VersionTests {
    @Test
    fun constants() {
        assertEquals("magnus-android", MagnusVersion.SDK_NAME)
        assertEquals("android", MagnusVersion.PLATFORM)
    }

    /** The platforms share one version: the Swift constant and the Kotlin one must match. */
    @Test
    fun matchesSwift() {
        val root = System.getProperty("magnus.repoRoot")
        assertNotNull("system property magnus.repoRoot is not set", root)
        val swift = File(root, "Sources/MagnusSDK/Version.swift").readText(Charsets.UTF_8)
        val m = Regex("""static let current = "([^"]+)"""").find(swift)
        assertNotNull("no `static let current` in Version.swift", m)
        assertEquals(m?.groupValues?.get(1), MagnusVersion.CURRENT)
    }
}
