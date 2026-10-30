package com.hongguotv.core.port

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 两个判据的分工：`isRiskControl` 回答"要不要给用户看风控文案"，
 * `needsNewDevice` 回答"要不要换设备"。混用会把空体变成换设备的理由——
 * 那正是旧实现"播两集换一个号"的根源。
 */
class UpstreamErrorTest {

    @Test
    fun onlyPlatformRejectionCodesNeedANewDevice() {
        assertTrue(UpstreamError.RiskControl(263175).needsNewDevice)
        assertTrue(UpstreamError.RiskControl(263176).needsNewDevice)
        assertFalse("空体不换设备", UpstreamError.EmptyBody().needsNewDevice)
        assertFalse("限流不换设备", UpstreamError.RiskControl(101143).needsNewDevice)
        assertFalse(UpstreamError.RiskControl(100).needsNewDevice)
        assertFalse(UpstreamError.Shape("data").needsNewDevice)
    }

    @Test
    fun emptyBodyStillCountsAsRiskControlForMessaging() {
        assertTrue(UpstreamError.EmptyBody().isRiskControl)
        assertTrue(UpstreamError.RiskControl(263175).isRiskControl)
        assertFalse(UpstreamError.Network(RuntimeException("x")).isRiskControl)
        assertFalse(UpstreamError.Shape("data").isRiskControl)
    }
}
