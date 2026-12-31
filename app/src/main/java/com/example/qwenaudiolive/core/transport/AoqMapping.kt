// Pure mapping from session.updated.session.transport.aoq to the values the
// AOQ Client SDK needs. Kept separate from AoqMedia so the mapping is JVM-tested
// without loading the arm-only native library.
package com.example.qwenaudiolive.core.transport

import com.example.qwenaudiolive.support.JsonValue
import com.example.qwenaudiolive.support.Redactor

data class AoqRelay(val routeIndex: Int, val endpoint: String, val port: Int)

data class AoqCredentials(
    val sid: String,
    val token: String,
    val certFingerprint: String,
    val relayEndpoints: List<AoqRelay>,
    val workspaceIdHash: String,
) {
    /** Never log credentials; this summary is safe for diagnostics. */
    fun summary(): JsonValue = JsonValue.of(
        "relay_count" to relayEndpoints.size,
        "has_token" to token.isNotBlank(),
        "has_cert" to certFingerprint.isNotBlank(),
        "has_workspace_hash" to workspaceIdHash.isNotBlank(),
    )
}

object AoqMapping {
    /**
     * Accepts either a full `session.updated` event or its `session` object.
     * Returns null when required AOQ fields are absent.
     */
    fun parse(sessionOrEvent: JsonValue): AoqCredentials? {
        val session = sessionOrEvent["session"] ?: sessionOrEvent
        val aoq = session["transport"]?.get("aoq") ?: return null
        val sid = aoq["sid"]?.string.orEmpty().trim()
        val token = aoq["aoqTokenForClient"]?.string.orEmpty().trim()
        val cert = aoq["clientRelayCertFingerprint"]?.string.orEmpty().trim()
        val endpoints = aoq["clientRelayEndpoints"]?.array.orEmpty().mapIndexedNotNull { idx, e ->
            val endpoint = e["endpoint"]?.string?.trim().orEmpty()
            if (endpoint.isEmpty()) return@mapIndexedNotNull null
            AoqRelay(
                routeIndex = e["route_index"]?.int ?: idx,
                endpoint = endpoint,
                port = e["port"]?.int ?: 0,
            )
        }
        if (sid.isEmpty() || token.isEmpty() || endpoints.isEmpty()) return null
        return AoqCredentials(
            sid = sid,
            token = token,
            certFingerprint = cert,
            relayEndpoints = endpoints,
            workspaceIdHash = aoq["extraInfo"]?.get("workspaceIdHash")?.string.orEmpty().trim(),
        )
    }

    /** Register live credentials with Redactor so any accidental echo is scrubbed. */
    fun registerSecrets(c: AoqCredentials) {
        Redactor.addSecret(c.token)
        Redactor.addSecret(c.sid)
        if (c.certFingerprint.length >= 12) Redactor.addSecret(c.certFingerprint)
        if (c.workspaceIdHash.length >= 12) Redactor.addSecret(c.workspaceIdHash)
        // Relay hostnames/IPs can appear in SDK error text; scrub them as well.
        c.relayEndpoints.forEach { ep -> if (ep.endpoint.length >= 6) Redactor.addSecret(ep.endpoint) }
    }

    fun publicSummary(c: AoqCredentials): JsonValue = c.summary()
}
