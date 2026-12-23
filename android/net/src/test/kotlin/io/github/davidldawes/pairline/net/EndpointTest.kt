// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EndpointTest {
    @Test
    fun parsesIpLiterals() {
        assertEquals(Endpoint("10.0.2.2", 5000), Endpoint.parse(" 10.0.2.2:5000 "))
        assertEquals(Endpoint("fd00::1", 443), Endpoint.parse("[fd00::1]:443"))
        assertEquals("[fd00::1]:443", Endpoint("fd00::1", 443).toString())
    }

    @Test
    fun rejectsEverythingElse() {
        val bad = listOf(
            "", "10.0.2.2", "10.0.2.2:", "10.0.2.2:0", "10.0.2.2:65536", "10.0.2.2:-1", "10.0.2:80",
            "10.0.2.256:80", "example.com:80", "cafe:80", "fd00::1", "[cafe]:80", "[10.0.2.2]:80", ":80",
            // Android would look these up as host names.
            "[a:b.cafe]:80", "[1:2]:80", "[fd00::1::2]:80", "010.0.0.1:80",
        )
        for (text in bad) assertNull(text, Endpoint.parse(text))
    }
}
