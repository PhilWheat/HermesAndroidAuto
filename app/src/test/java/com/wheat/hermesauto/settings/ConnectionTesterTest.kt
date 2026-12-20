package com.wheat.hermesauto.settings

import com.wheat.hermesauto.hermes.GatewayStatus
import com.wheat.hermesauto.hermes.HermesAuthException
import com.wheat.hermesauto.hermes.HermesHttpException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class ConnectionTesterTest {

    @Test
    fun `auth failure describes rejected credentials`() {
        val verdict = ConnectionTester.describeFailure(HermesAuthException("no"))

        assertTrue(verdict.contains("credentials"))
    }

    @Test
    fun `http failure describes the status code`() {
        val verdict = ConnectionTester.describeFailure(HermesHttpException(503))

        assertTrue(verdict.contains("503"))
    }

    @Test
    fun `unreachable host points at connectivity`() {
        val verdict = ConnectionTester.describeFailure(IOException("Failed to connect to /10.2.3.4:9119"))

        assertTrue(verdict.contains("reach"))
    }

    @Test
    fun `unknown failures stay generic but named`() {
        val verdict = ConnectionTester.describeFailure(IllegalStateException("boom"))

        assertTrue(verdict.contains("boom"))
    }

    @Test
    fun `success verdict names the gateway status`() {
        val verdict = ConnectionTester.describeSuccess(
            GatewayStatus(overall = "ok", gatewayRunning = true, profiles = listOf("default")),
            "default",
        )

        assertTrue(verdict.contains("running"))
        assertTrue(verdict.contains("default"))
    }
}
