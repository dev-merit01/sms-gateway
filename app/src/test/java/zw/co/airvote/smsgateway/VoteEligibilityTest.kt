package zw.co.airvote.smsgateway

import org.junit.Assert.*
import org.junit.Test

class VoteEligibilityTest {
    @Test fun requiresExplicitVotingPrefixAndPhoneSender() {
        val sender = "+263771234567"
        assertTrue(VoteEligibility.allowed(sender, "vote: misspeld artist - Song # Other Song", "VOTE"))
        assertFalse(VoteEligibility.allowed(sender, "Your verification code is 817264", "VOTE"))
        assertFalse(VoteEligibility.allowed("BANK", "VOTE: Transaction successful", "VOTE"))
        assertFalse(VoteEligibility.allowed(sender, "VOTED: Song", "VOTE"))
        assertFalse(VoteEligibility.allowed(sender, "VOTE:   ", "VOTE"))
    }

    @Test fun deliveryKeysAreStableAndRespectPduBoundaries() {
        val message = listOf(byteArrayOf(1, 2), byteArrayOf(3))
        val id = VoteEligibility.deliveryId("gateway", 3, message)
        assertEquals(id, VoteEligibility.deliveryId("gateway", 3, message))
        assertNotEquals(id, VoteEligibility.deliveryId("gateway", 2, message))
        assertNotEquals(id, VoteEligibility.deliveryId("gateway", 3, listOf(byteArrayOf(1), byteArrayOf(2, 3))))
    }
}
