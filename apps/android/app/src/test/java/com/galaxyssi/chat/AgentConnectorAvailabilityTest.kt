package com.galaxyssi.chat

import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentConnectorAvailabilityTest {
    @Test
    fun desktopAgentsRequireAnOperationalStatus() {
        val now = AgentConnectorAvailability.DESKTOP_STATUS_TTL_MILLIS + 1_000_000L
        fun contact(status: String, updatedAt: Long = now): JSONObject = JSONObject()
            .put("setup_status", status)
            .put("setup_updated_at", updatedAt)

        assertTrue(AgentConnectorAvailability.desktopAgentReady(contact("ready"), now))
        assertTrue(AgentConnectorAvailability.desktopAgentReady(contact("busy"), now))
        assertFalse(AgentConnectorAvailability.desktopAgentReady(contact("degraded"), now))
        assertFalse(AgentConnectorAvailability.desktopAgentReady(contact("needs_setup"), now))
        assertFalse(AgentConnectorAvailability.desktopAgentReady(contact("unavailable"), now))
        assertTrue(
            AgentConnectorAvailability.desktopAgentReady(
                contact("ready", now - AgentConnectorAvailability.DESKTOP_STATUS_TTL_MILLIS),
                now
            )
        )
        assertFalse(
            AgentConnectorAvailability.desktopAgentReady(
                contact("ready", now - AgentConnectorAvailability.DESKTOP_STATUS_TTL_MILLIS - 1L),
                now
            )
        )
        assertFalse(AgentConnectorAvailability.desktopAgentReady(JSONObject().put("setup_status", "ready"), now))
    }

    @Test
    fun degradedProbeRequiresFreshVerifiedMatchingDesktopCodexAndIsNotReadyForNewTeams() {
        val now = 1_000_000L
        val contact = JSONObject().put("id", "fixture:codex").put("desktop_id", "fixture").put("agent_id", "codex")
            .put("trust_state", "verified").put("desktop_fingerprint", "synthetic")
            .put(PinnedDesktopTeam.CAPABILITY, true).put("setup_updated_at", now).put("setup_status", "degraded")
        fun retry(c: JSONObject) = AgentConnectorAvailability.retryablePinnedCodex(c, now)
        assertTrue(retry(contact))
        assertFalse(AgentConnectorAvailability.desktopAgentReady(contact, now))
        for ((key, value) in listOf("id" to "other:codex", "agent_id" to "other", "desktop_id" to "",
            "trust_state" to "pending", "desktop_fingerprint" to "", "deleted" to true,
            PinnedDesktopTeam.CAPABILITY to false, "setup_status" to "unavailable", "setup_status" to "needs_setup",
            "setup_updated_at" to now - AgentRemoteCapacitySnapshotPolicy.MAX_AGE_MILLIS - 1L,
            "setup_updated_at" to now + AgentConnectorAvailability.MAX_CLOCK_SKEW_MILLIS + 1L)) {
            assertFalse(key, retry(JSONObject(contact.toString()).put(key, value)))
        }
    }

    @Test
    fun cloudModelsRequireTheCompleteEnabledConfiguration() {
        val complete = JSONObject()
            .put("setup_status", "ready")
            .put("cloud_provider", "deepseek")
            .put("cloud_model", "deepseek-v4")
            .put("cloud_endpoint", "https://api.example.test/v1/chat/completions")
            .put("cloud_api_key", "secret")
        assertTrue(AgentConnectorAvailability.cloudModelReady(complete))
        assertFalse(AgentConnectorAvailability.cloudModelReady(JSONObject(complete.toString()).put("cloud_api_key", "")))
        assertFalse(AgentConnectorAvailability.cloudModelReady(JSONObject(complete.toString()).put("cloud_api_key", "****-key")))
        assertFalse(AgentConnectorAvailability.cloudModelReady(JSONObject(complete.toString()).put("cloud_api_key", "sk-galaxyssi-smoke-key")))
        assertFalse(AgentConnectorAvailability.cloudModelReady(JSONObject(complete.toString()).put("cloud_model", "")))
        assertFalse(AgentConnectorAvailability.cloudModelReady(JSONObject(complete.toString()).put("cloud_endpoint", "")))
        assertFalse(AgentConnectorAvailability.cloudModelReady(JSONObject(complete.toString()).put("cloud_endpoint", "https://api.example.com/v1/chat/completions")))
        assertFalse(AgentConnectorAvailability.cloudModelReady(JSONObject(complete.toString()).put("setup_status", "needs_setup")))
    }

    @Test
    fun newerExplicitCloudConfigurationRecoversAnOlderProviderCircuit() {
        val now = 10_000L
        val target = AgentResourceHealth(
            consecutiveFailures = 0,
            circuitOpenUntil = 0L,
            lastUpdatedAt = 9_000L
        )
        val provider = AgentResourceHealth(
            consecutiveFailures = 1,
            circuitOpenUntil = 20_000L,
            lastUpdatedAt = 8_000L
        )

        assertTrue(CloudProviderHealthRecoveryPolicy.shouldRecoverProviderCircuit(target, provider, now))
    }

    @Test
    fun staleOrFailedTargetDoesNotBypassProviderCircuit() {
        val now = 10_000L
        val provider = AgentResourceHealth(
            consecutiveFailures = 1,
            circuitOpenUntil = 20_000L,
            lastUpdatedAt = 8_000L
        )

        assertFalse(
            CloudProviderHealthRecoveryPolicy.shouldRecoverProviderCircuit(
                AgentResourceHealth(consecutiveFailures = 0, lastUpdatedAt = 7_000L),
                provider,
                now
            )
        )
        assertFalse(
            CloudProviderHealthRecoveryPolicy.shouldRecoverProviderCircuit(
                AgentResourceHealth(consecutiveFailures = 1, lastUpdatedAt = 9_000L),
                provider,
                now
            )
        )
    }
}
