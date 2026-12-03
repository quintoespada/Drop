package app.drop.local

import org.junit.Assert.*
import org.junit.Test

class TransferHelpersTest {
    @Test fun addressesAreLiteralIpv4Only() {
        assertEquals("192.168.1.176", ipv4("192.168.1.176")?.hostAddress)
        listOf("127.1", "192.168.1.256", "192.168.1.2:38472", "host.local", "::1", "192.168.1.").forEach {
            assertNull(it, ipv4(it))
        }
    }

    @Test fun rejectsFilePathAndReservedNameCharacters() {
        assertEquals(".._.._file.txt", safeName("../../file.txt"))
        assertEquals("Drop-CON.txt", safeName("CON.txt"))
        assertEquals("x_y", safeName("x\u202ey"))
        assertEquals("музыка.mp3", safeName("музыка.mp3"))
    }

    @Test fun pairingDigestMatchesWireSpec() {
        val a = "0".repeat(64)
        val b = "f".repeat(64)
        assertEquals(pairingDigest(a, b), pairingDigest(b, a))
        assertEquals("e2bd2dcef148b54e935fe552c7c83978103f85b2d970d55f482717bb3904b7ac",
            pairingDigest(a, b))
    }
}
