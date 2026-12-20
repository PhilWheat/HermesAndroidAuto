package com.wheat.hermesauto.hermes

/**
 * Connection settings for a self-hosted Hermes gateway Webapp.
 *
 * [baseUrl] is the Webapp origin (e.g. `http://100.x.y.z:9119` on the
 * LAN or the Tailscale-reachable URL on the phone), with no trailing slash.
 */
data class HermesConfig(
    val baseUrl: String,
    val username: String,
    val password: String,
    val profileName: String = "default",
)
