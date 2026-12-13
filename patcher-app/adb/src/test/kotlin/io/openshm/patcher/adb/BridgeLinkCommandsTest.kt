package io.openshm.patcher.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BridgeLinkCommandsTest {
    private val pkg = "io.example.shmbridge.watch"
    private val key = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAE" + "A".repeat(86)
    private val fpA = "a".repeat(64)
    private val fpB = "0123456789abcdef".repeat(4)

    @Test
    fun commandsAreBuiltFromValidatedValues() {
        assertEquals(122, key.length)
        assertEquals("content call --uri content://$pkg.link --method associate --arg $key", BridgeLinkCommands.associateCommand(pkg, key))
        assertEquals("content call --uri content://$pkg.link --method revoke", BridgeLinkCommands.revokeCommand(pkg))
    }

    @Test
    fun injectionAndBadKeysAreRejected() {
        for (bad in listOf("", "abc", "$key; reboot", "$key=", key.dropLast(1), key + "A", key.replaceRange(3, 4, "+"), key.replaceRange(3, 4, "/"), key.replaceRange(3, 4, " "))) {
            assertThrows(IllegalArgumentException::class.java) { BridgeLinkCommands.associateCommand(pkg, bad) }
        }
        for (bad in listOf("io.example.x; reboot", "noDots", "")) {
            assertThrows(IllegalArgumentException::class.java) { BridgeLinkCommands.associateCommand(bad, key) }
            assertThrows(IllegalArgumentException::class.java) { BridgeLinkCommands.revokeCommand(bad) }
        }
    }

    @Test
    fun protocol2RowIsParsed() {
        val out = "Row: 0 phone_mac=B8:34:46:0D:88:F4, companion=1, status=linked (Galaxy S23, secure), proto=2, " +
            "link_proto=2, auth=ok, update=, peer_app=13, id_spki=$key, id_fp=$fpA, peer_fp=$fpB, transport=secure\n"
        val info = BridgeLinkCommands.parseLinkInfo(out)!!
        assertEquals(2, info.proto)
        assertEquals(2, info.linkProto)
        assertEquals("ok", info.auth)
        assertEquals("", info.update)
        assertEquals(13, info.peerApp)
        assertEquals(key, info.idSpki)
        assertEquals(fpA, info.idFp)
        assertEquals(fpB, info.peerFp)
        assertEquals("secure", info.transport)
    }

    @Test
    fun oldBridgeReadsAsProtocol1() {
        val info = BridgeLinkCommands.parseLinkInfo("Row: 0 phone_mac=B8:34:46:0D:88:F4, companion=0, status=linked, session open\n")!!
        assertEquals(1, info.proto)
        assertEquals("", info.auth)
        assertEquals("", info.idSpki)
        assertNull(BridgeLinkCommands.parseLinkInfo("Error while accessing provider:io.example\n"))
        assertNull(BridgeLinkCommands.parseLinkInfo(""))
    }

    @Test
    fun malformedValuesAreDropped() {
        val out = "Row: 0 phone_mac=, companion=0, status=x, proto=two, link_proto=0, auth=unassociated, update=watch, " +
            "peer_app=-1, id_spki=not-a-key, id_fp=XYZ, peer_fp=, transport="
        val info = BridgeLinkCommands.parseLinkInfo(out)!!
        assertEquals(1, info.proto)
        assertEquals("unassociated", info.auth)
        assertEquals("watch", info.update)
        assertEquals("", info.idSpki)
        assertEquals("", info.idFp)
        assertEquals("", info.peerFp)
    }

    @Test
    fun callResultIsRecognised() {
        assertTrue(BridgeLinkCommands.callSucceeded("Result: Bundle[{ok=true, peer_fp=$fpA, changed=true}]"))
        assertFalse(BridgeLinkCommands.callSucceeded("Result: Bundle[{ok=false, error=not a base64url P-256 key}]"))
        assertFalse(BridgeLinkCommands.callSucceeded("Error while accessing provider"))
    }
}
