package com.example.qwenaudiolive.core.transport

import com.example.qwenaudiolive.support.JsonValue
import com.example.qwenaudiolive.support.Redactor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AoqMappingTest {
    private val updated = JsonValue.of(
        "type" to "session.updated", "event_id" to "evt_u",
        "session" to JsonValue.of(
            "id" to "sess_business_1",
            "transport" to JsonValue.of(
                "type" to "aoq",
                "aoq" to JsonValue.of(
                    "sid" to "aoq_sid_secret_123",
                    "aoqTokenForClient" to "aoq_token_secret_456",
                    "clientRelayCertFingerprint" to "sha256-fingerprint-abcdef",
                    "clientRelayEndpoints" to listOf(
                        JsonValue.of("endpoint" to "192.0.2.10", "port" to 8443, "route_index" to 2),
                        JsonValue.of("endpoint" to "192.0.2.11", "port" to 8444),
                    ),
                    "extraInfo" to JsonValue.of("workspaceIdHash" to "ws_hash_abcdef123456"),
                ),
            ),
        ),
    )

    @Test fun parsesAllCredentialFieldsAndRelayEndpoints() {
        val c = AoqMapping.parse(updated)
        assertNotNull(c)
        assertEquals("aoq_sid_secret_123", c!!.sid)
        assertEquals("aoq_token_secret_456", c.token)
        assertEquals("sha256-fingerprint-abcdef", c.certFingerprint)
        assertEquals("ws_hash_abcdef123456", c.workspaceIdHash)
        assertEquals(2, c.relayEndpoints.size)
        assertEquals(AoqRelay(2, "192.0.2.10", 8443), c.relayEndpoints[0])
        assertEquals("missing route_index falls back to list index", AoqRelay(1, "192.0.2.11", 8444), c.relayEndpoints[1])
        // Also accepts the bare session object.
        assertEquals(c, AoqMapping.parse(updated["session"]!!))
    }

    @Test fun missingOrEmptyRequiredFieldsReturnNull() {
        assertNull(AoqMapping.parse(JsonValue.of("type" to "session.updated", "session" to JsonValue.of("id" to "s"))))
        val noToken = JsonValue.of("session" to JsonValue.of("transport" to JsonValue.of("aoq" to JsonValue.of("sid" to "s", "clientRelayEndpoints" to listOf(JsonValue.of("endpoint" to "h", "port" to 1))))))
        assertNull(AoqMapping.parse(noToken))
        val noEndpoint = JsonValue.of("session" to JsonValue.of("transport" to JsonValue.of("aoq" to JsonValue.of("sid" to "s", "aoqTokenForClient" to "t", "clientRelayEndpoints" to emptyList<Any>()))))
        assertNull(AoqMapping.parse(noEndpoint))
    }

    @Test fun registerSecretsScrubsCredentialsFromAnyLogOrBundle() {
        Redactor.clearSecrets()
        val c = AoqMapping.parse(updated)!!
        AoqMapping.registerSecrets(c)
        val leaked = JsonValue.of(
            "type" to "session.updated",
            "note" to "sid=${c.sid} token=${c.token} fp=${c.certFingerprint}",
            "session" to updated["session"],
        )
        val safe = Redactor.redactEvent(leaked, recordText = true).text
        assertFalse(safe.contains("aoq_sid_secret_123"))
        assertFalse(safe.contains("aoq_token_secret_456"))
        assertFalse(safe.contains("sha256-fingerprint-abcdef"))
        assertFalse(safe.contains("ws_hash_abcdef123456"))
        assertFalse(safe.contains("192.0.2.10"))
        assertTrue(safe.contains("AOQ 临时凭证已脱敏"))
        // The diagnostic summary intentionally carries booleans/counts only.
        val sum = AoqMapping.publicSummary(c)
        assertEquals(2, sum["relay_count"]?.int)
        assertEquals(true, sum["has_token"]?.bool)
        assertFalse(sum.text.contains(c.token))
        Redactor.clearSecrets()
    }
}
