package ms.magnus.sdk.core

import org.junit.Assert.assertEquals
import org.junit.Test

class DeviceLocaleTests {
    private fun s(tag: String?): Pair<String, String> {
        val r = DeviceLocale.split(tag, "ZZ")
        return r.language to r.country
    }

    @Test
    fun localeSplit() {
        assertEquals("en" to "US", s("en-US"))
        assertEquals("zh" to "CN", s("zh-Hans-CN"))
        assertEquals("pt" to "BR", s("pt_BR"))
        assertEquals("es" to "419", s("es-419"))
        assertEquals("he" to "IL", s("he-IL"))
        assertEquals("de" to "ZZ", s("de"))
        assertEquals("zh" to "ZZ", s("zh-Hans"))
        assertEquals("" to "ZZ", s(null))
        assertEquals("" to "ZZ", s(""))
    }
}
