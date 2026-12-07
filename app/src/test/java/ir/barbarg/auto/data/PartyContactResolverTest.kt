package ir.barbarg.auto.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PartyContactResolverTest {
    @Test
    fun senderIsRecoveredFromDedicatedRecordWhenRequestOmitsIt() {
        val sender = PartyContactResolver.resolve(
            isSender = true,
            request = mapOf("SenderName" to "", "SenderLastName" to "null"),
            savedParty = mapOf(
                "s_name" to "مینا",
                "s_family" to "احمدی",
                "s_phone" to "09123456789"
            ),
            legacyRoute = emptyMap()
        )

        assertEquals("مینا", sender.firstName)
        assertEquals("احمدی", sender.lastName)
        assertEquals("09123456789", sender.mobile)
        assertTrue(sender.isComplete)
    }

    @Test
    fun liveRequestWinsAndStoredRecordFillsOnlyMissingFields() {
        val sender = PartyContactResolver.resolve(
            isSender = true,
            request = mapOf("SenderName" to "رضا", "s_family" to "", "s_phone" to ""),
            savedParty = mapOf(
                "SenderName" to "نام قدیمی",
                "SenderLastName" to "محمدی",
                "SenderMobile" to "09111111111"
            ),
            legacyRoute = emptyMap()
        )

        assertEquals("رضا", sender.firstName)
        assertEquals("محمدی", sender.lastName)
        assertEquals("09111111111", sender.mobile)
    }

    @Test
    fun legacyRouteAliasesRemainSupported() {
        val sender = PartyContactResolver.resolve(
            isSender = true,
            request = emptyMap(),
            savedParty = emptyMap(),
            legacyRoute = mapOf(
                "s_name" to "علی",
                "s_family" to "کریمی",
                "s_phone" to "09122222222"
            )
        )

        assertEquals("علی", sender.firstName)
        assertEquals("کریمی", sender.lastName)
        assertEquals("09122222222", sender.mobile)
    }

    @Test
    fun receiverAliasesCannotLeakIntoSenderResolution() {
        val sender = PartyContactResolver.resolve(
            isSender = true,
            request = emptyMap(),
            savedParty = mapOf(
                "r_name" to "نام گیرنده",
                "r_family" to "نام خانوادگی گیرنده",
                "r_phone" to "09133333333"
            ),
            legacyRoute = emptyMap()
        )

        assertFalse(sender.isComplete)
        assertEquals("", sender.firstName)
    }
}
