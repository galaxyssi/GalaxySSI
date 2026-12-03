package com.galaxyssi.chat

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TeamWriterFormatSessionTest {
    private val endpoint = "http://127.0.0.1:8080/v1/chat/completions"
    private val other = endpoint.replace(":8080", ":8081")
    @Test fun memberSchemaIsBoundToItsRouteAndDoesNotLetTheModelSupplyAVerifiedTotal() {
        val session = TeamWriterFormatSession()
        val system = independentTextMemberSystem
        assertNull(session.format(system, endpoint, "role"))
        session.observe(endpoint, endpoint, "llama.cpp")
        for (stage in listOf("role", "role_retry")) {
            val env = checkNotNull(session.format(system, endpoint, stage)).getJSONObject("json_schema")
            assertEquals("team_member_report", env.getString("name"))
            val schema = env.getJSONObject("schema")
            val props = schema.getJSONObject("properties")
            assertFalse(schema.getBoolean("additionalProperties"))
            assertEquals(setOf("finding", "dissent", "sum_terms"), props.keys().asSequence().toSet())
            assertEquals(props.keys().asSequence().toSet(), schema.getJSONArray("required").strings().toSet())
            assertEquals(TEAM_SUM_TERMS, props.getJSONObject("sum_terms").getInt("maxItems"))
            assertEquals("integer", props.getJSONObject("sum_terms").getJSONObject("items").getString("type"))
            assertNull(session.format(system, other, stage))
            assertNull(session.format(system + ".", endpoint, stage))
        }
        for (stage in listOf("audit", "rewrite", "synthesis", "planning")) assertNull(session.format(system, endpoint, stage))
    }
    private val claimFields = setOf("purpose", "input", "input_direction", "readout", "expected_direction", "alternative", "gap")

    @Test fun ordinaryWriterReturnsOneAnswerFieldOnlyOnItsBoundLocalStage() {
        for ((stage, system) in listOf("synthesis" to synthesisSystem, "rewrite" to rewriteSystem,
            "synthesis" to independentTextWriterSystem, "rewrite" to independentTextRewriteSystem)) {
            val session = TeamWriterFormatSession()
            assertNull(session.format(system, endpoint, stage))
            session.observe(endpoint, endpoint, "llama.cpp")
            val format = requireNotNull(session.format(system, endpoint, stage)).getJSONObject("json_schema")
            val schema = format.getJSONObject("schema")
            assertEquals("team_answer", format.getString("name"))
            assertTrue(format.getBoolean("strict"))
            assertRecord(schema, setOf("answer"))
            assertNull(session.format(system, other, stage))
            assertNull(session.format(system, endpoint, "audit"))
            assertNull(session.format(system, endpoint, if (stage == "rewrite") "synthesis" else "rewrite"))
            assertNull(session.format("User text", endpoint, stage))
        }
    }

    @Test fun onlyTheExactServerProductConfirmsAnOtherwiseUnknownSession() {
        for (server in listOf(null, "", "unknown", "not-llama.cpp", "llama.cpp-proxy", "llama.cpp/",
            "llama.cpp/1.2 proxy", "nginx, llama.cpp")) {
            val session = TeamWriterFormatSession()
            session.observe(endpoint, endpoint, server)
            assertNull(server, session.format(contrastWriterSystem, endpoint, "synthesis"))
        }
        for (server in listOf("llama.cpp", "llama.cpp/1.2.3")) {
            val session = TeamWriterFormatSession()
            assertNull(session.format(contrastWriterSystem, endpoint, "rewrite"))
            session.observe(endpoint, endpoint, server)
            assertNotNull(server, session.format(contrastWriterSystem, endpoint, "rewrite"))
        }
    }

    @Test fun independentReviewCanApproveReturnOrWithholdButCannotSupplyItsOwnReplacement() {
        for ((stage, system) in listOf("audit" to independentTextAuditSystem, "recheck" to independentTextRecheckSystem)) {
            val session = TeamWriterFormatSession()
            assertNull(session.format(system, endpoint, stage))
            session.observe(endpoint, endpoint, "unknown")
            assertNull(session.format(system, endpoint, stage))
            session.observe(endpoint, endpoint, "llama.cpp")
            assertNull(session.format(system, other, stage))
            assertNull(session.format(system, endpoint, if (stage == "audit") "recheck" else "audit"))
            assertNull(session.format(system + ".", endpoint, stage))
            val envelope = requireNotNull(session.format(system, endpoint, stage)).getJSONObject("json_schema")
            assertEquals("team_verdict", envelope.getString("name"))
            assertTrue(envelope.getBoolean("strict"))
            val shapes = envelope.getJSONObject("schema").getJSONArray("anyOf")
            assertEquals(if (stage == "audit") 3 else 2, shapes.length())
            val variants = (0 until shapes.length()).map(shapes::getJSONObject)
            for (shape in variants) {
                val props = shape.getJSONObject("properties")
                val verdicts = props.getJSONObject("verdict").getJSONArray("enum").strings().toSet()
                val fields = props.keys().asSequence().toSet()
                assertEquals(fields, shape.getJSONArray("required").strings().toSet())
                assertFalse(shape.getBoolean("additionalProperties"))
                if (props.has("source_quote")) {
                    assertEquals("audit", stage)
                    assertEquals(setOf("request_changes"), verdicts)
                    assertEquals(setOf("verdict", "objection", "source_quote", "draft_quote"), fields)
                    assertEquals(1, props.getJSONObject("source_quote").getInt("minLength"))
                    assertEquals(240, props.getJSONObject("draft_quote").getInt("maxLength"))
                } else if (props.has("objection")) {
                    assertEquals(setOf("verdict", "objection"), fields)
                    assertEquals(setOf("withhold"), verdicts)
                    assertEquals(1, props.getJSONObject("objection").getInt("minLength"))
                } else {
                    assertEquals(setOf("verdict"), fields)
                    assertEquals(setOf("accept"), verdicts)
                }
            }
            assertEquals(if (stage == "audit") 2 else 1, variants.count { it.getJSONObject("properties").has("objection") })
        }
    }

    @Test fun bothUrlsMustBeCanonicalAndMatchAndTheCapabilityIsRunLocal() {
        val invalid = listOf(endpoint.replace("127.0.0.1", "localhost"), endpoint.replace("127.0.0.1", "api.example.invalid"),
            endpoint.replace("//", "//user@"), endpoint.replace("/v1/chat/completions", "/v1/models"),
            "$endpoint/", "$endpoint?version=1", "$endpoint#fragment")
        for (url in invalid) {
            val session = TeamWriterFormatSession()
            session.observe(url, url, "llama.cpp")
            assertNull(url, session.format(contrastWriterSystem, url, "synthesis"))
        }
        val session = TeamWriterFormatSession()
        for (url in invalid + other) {
            session.observe(endpoint, url, "llama.cpp")
            assertNull(url, session.format(contrastWriterSystem, endpoint, "synthesis"))
            assertNull(url, session.format(contrastWriterSystem, url, "synthesis"))
        }
        session.observe(endpoint, endpoint, "llama.cpp")
        assertNotNull(session.format(contrastWriterSystem, endpoint, "synthesis"))
        for (url in invalid + other) assertNull(url, session.format(contrastWriterSystem, url, "synthesis"))
        assertNull(TeamWriterFormatSession().format(contrastWriterSystem, endpoint, "synthesis"))
    }

    @Test fun aKnownRouteStillRequiresTheExactWriterAndKnownStage() {
        val session = TeamWriterFormatSession().apply { observe(endpoint, endpoint, "llama.cpp") }
        for (stage in listOf("", "plan", "role", "audit", "recheck", "Synthesis", "unknown")) {
            assertNull(stage, session.format(contrastWriterSystem, endpoint, stage))
        }
        for (stage in listOf("synthesis", "rewrite")) for (system in listOf("ordinary writer", contrastWriterSystem + "\n")) {
            assertNull(session.format(system, endpoint, stage))
        }
    }

    private fun JSONArray.strings() = (0 until length()).map { getString(it) }

    private fun assertRecord(schema: JSONObject, fields: Set<String>) {
        assertEquals("object", schema.getString("type"))
        assertFalse(schema.getBoolean("additionalProperties"))
        assertEquals(fields, schema.getJSONObject("properties").keys().asSequence().toSet())
        assertEquals(fields.sorted(), schema.getJSONArray("required").strings().sorted())
        for (field in fields) {
            val property = schema.getJSONObject("properties").getJSONObject(field)
            assertEquals("string", property.getString("type"))
            if (field in setOf("input_direction", "expected_direction")) {
                val values = property.getJSONArray("enum").strings()
                assertEquals(2, values.size)
                assertEquals(setOf("lower", "higher"), values.toSet())
            } else assertFalse(field, property.has("enum"))
        }
    }

    @Test fun synthesisAloneOffersAQualitativeAnswerAndRewriteRequiresTheCompleteDirectionalClaim() {
        val session = TeamWriterFormatSession().apply { observe(endpoint, endpoint, "llama.cpp") }
        fun schema(stage: String): JSONObject {
            val format = checkNotNull(session.format(contrastWriterSystem, endpoint, stage))
            assertEquals("json_schema", format.getString("type"))
            val envelope = format.getJSONObject("json_schema")
            assertTrue(envelope.getBoolean("strict"))
            return envelope.getJSONObject("schema")
        }
        val variants = schema("synthesis").getJSONArray("anyOf")
        assertEquals(2, variants.length())
        val choices = (0 until variants.length()).map { variants.getJSONObject(it) }
        assertRecord(choices.single { it.getJSONObject("properties").has("input") }, claimFields)
        assertRecord(choices.single { it.getJSONObject("properties").has("answer") }, setOf("answer"))
        val rewrite = schema("rewrite")
        assertFalse(rewrite.has("anyOf"))
        assertRecord(rewrite, claimFields)
    }
}
