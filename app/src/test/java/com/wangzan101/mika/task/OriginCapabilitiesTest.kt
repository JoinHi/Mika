package com.wangzan101.mika.task

import com.wangzan101.mika.core.run.RunOrigin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OriginCapabilitiesTest {

    @Test fun onlyPhoneUiGetsPersonalCapabilities() {
        val personal = listOf<(OriginCapabilities) -> Boolean>(
            { it.selfPort }, { it.deviceImports }, { it.smsLogin }, { it.notices }, { it.channelOwner },
        )
        for (origin in RunOrigin.entries) {
            val caps = OriginCapabilities.of(origin)
            personal.forEach { assertEquals("$origin", origin == RunOrigin.Ui, it(caps)) }
        }
    }

    @Test fun channelsScheduleAndMcpAlwaysAsksBeforePaying() {
        assertTrue(OriginCapabilities.of(RunOrigin.Channel).schedule)
        assertTrue(OriginCapabilities.of(RunOrigin.Channel).scheduleAdmin)
        assertFalse(OriginCapabilities.of(RunOrigin.Trigger).schedule)
        assertFalse(OriginCapabilities.of(RunOrigin.Child).schedule)
        assertTrue(OriginCapabilities.of(RunOrigin.Mcp).alwaysAskPayments)
        assertTrue(OriginCapabilities.of(RunOrigin.Mcp).childAgents)
        assertFalse(OriginCapabilities.of(RunOrigin.Ui).alwaysAskPayments)
    }
}
