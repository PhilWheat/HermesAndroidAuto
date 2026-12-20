package com.wheat.hermesauto.settings

import com.wheat.hermesauto.hermes.GatewayStatus
import com.wheat.hermesauto.hermes.HermesAuthException
import com.wheat.hermesauto.hermes.HermesClient
import com.wheat.hermesauto.hermes.HermesConfig
import com.wheat.hermesauto.hermes.HermesHttpException

/**
 * Runs a login + status round-trip against the gateway and turns the outcome
 * into a one-line verdict for the settings screen.
 */
object ConnectionTester {

    /** Blocking: performs login + status. Returns a human verdict either way. */
    fun test(config: HermesConfig): String =
        try {
            val client = HermesClient(config)
            client.login()
            describeSuccess(client.status(), config.profileName)
        } catch (e: Exception) {
            describeFailure(e)
        }

    fun describeFailure(error: Exception): String = when (error) {
        is HermesAuthException -> "Gateway rejected the credentials. Check the username and password."
        is HermesHttpException -> "Gateway answered HTTP ${error.code}. Check the address and port."
        else -> {
            val message = error.message ?: error.javaClass.simpleName
            if (message.contains("connect", ignoreCase = true) ||
                message.contains("unreachable", ignoreCase = true) ||
                message.contains("timeout", ignoreCase = true) ||
                error is java.io.IOException
            ) {
                "Cannot reach the gateway. Is Tailscale connected and the address right? ($message)"
            } else {
                "Connection test failed: $message"
            }
        }
    }

    fun describeSuccess(status: GatewayStatus, profile: String): String {
        val running = if (status.gatewayRunning) "running" else "not running"
        val profileNote = if (profile in status.profiles) {
            "profile '$profile' available"
        } else {
            "profile '$profile' NOT found (serves: ${status.profiles.joinToString()})"
        }
        return "Gateway $running — $profileNote (overall: ${status.overall ?: "unknown"})."
    }
}
