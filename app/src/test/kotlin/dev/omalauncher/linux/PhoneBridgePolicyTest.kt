package dev.omalauncher.linux

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneBridgePolicyTest {
    @Test fun privilegedCommandsRequireAuthorization() {
        for (cmd in listOf("install", "uninstall", "forcestop", "freeze", "unfreeze", "toggle")) {
            assertTrue(PhoneBridge.isPrivilegedCommand(listOf(cmd, "pkg")))
        }
        assertTrue(PhoneBridge.isPrivilegedCommand(listOf("root", "diag")))
        assertFalse(PhoneBridge.isPrivilegedCommand(listOf("root")))
        assertFalse(PhoneBridge.isPrivilegedCommand(listOf("notify", "hi")))
        assertFalse(PhoneBridge.isPrivilegedCommand(listOf("open", "https://example.com")))
    }

    @Test fun hostBridgePolicyHandlesKsuVsProotCorrectly() {
        assertEquals(PhoneBridge.HostBridgeDecision.Allow, PhoneBridge.decideHostBridge("confirm", ksuActive = true, peerUid = 0))
        assertEquals(PhoneBridge.HostBridgeDecision.Confirm, PhoneBridge.decideHostBridge("confirm", ksuActive = true, peerUid = 961))
        assertEquals(PhoneBridge.HostBridgeDecision.Confirm, PhoneBridge.decideHostBridge("confirm", ksuActive = false, peerUid = 10611))
        assertEquals(PhoneBridge.HostBridgeDecision.Confirm, PhoneBridge.decideHostBridge("confirm", ksuActive = false, peerUid = 0))
        assertEquals(PhoneBridge.HostBridgeDecision.Confirm, PhoneBridge.decideHostBridge("confirm", ksuActive = true, peerUid = null))

        assertEquals(PhoneBridge.HostBridgeDecision.Allow, PhoneBridge.decideHostBridge("root-only", ksuActive = true, peerUid = 0))
        assertTrue(PhoneBridge.decideHostBridge("root-only", ksuActive = true, peerUid = 961) is PhoneBridge.HostBridgeDecision.Deny)
        val prootDeny = PhoneBridge.decideHostBridge("root-only", ksuActive = false, peerUid = 10611) as PhoneBridge.HostBridgeDecision.Deny
        assertTrue(prootDeny.reason.contains("PRoot"))

        assertEquals(PhoneBridge.HostBridgeDecision.Allow, PhoneBridge.decideHostBridge("open", ksuActive = false, peerUid = 961))
        assertEquals(PhoneBridge.HostBridgeDecision.Allow, PhoneBridge.decideHostBridge("open", ksuActive = true, peerUid = null))
    }
}
