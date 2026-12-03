package com.galaxyssi.chat

import java.io.IOException
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AutoGoalTeamEngineTest {
    @Test fun malformedMemberAloneRetriesWhileItsSiblingAndCompletedDependenciesSurvive() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val repaired = CompletableDeferred<Unit>()
        val calls = mutableListOf<String>()
        val objective = "Summarize this inventory (5 and 9 in stock, 2 unusable) and independently review the final report."
        val result = withTimeout(5000) { runAutoGoalTeamDelivery(objective, TeamResultLabels(), { system, raw ->
            val p = JSONObject(raw)
            val stage = p.getString("stage")
            val id = p.optString("id")
            calls += "$stage:$id"
            when (stage) {
                "plan" -> plan("WORK|-|Count stock", "WORK|-|Check dispatch", "WORK|1|Read the count", "REVIEW|-|Audit the report")
                "role" -> when (id) {
                    "role1" -> """{"finding":"Two boxes on hand; two units unavailable.","sum_terms":[5,9,-2]}"""
                    "role2" -> { started.await(); "An unstructured reply." }
                    "role3" -> {
                        val sum = p.getJSONArray("reports").getJSONObject(0).getJSONObject("checked_sum")
                        assertEquals(12L, sum.getLong("total"))
                        assertEquals("[5,9,-2]", sum.getJSONArray("signed_terms").toString())
                        started.complete(Unit)
                        repaired.await()
                        """{"finding":"Read the count."}"""
                    }
                    else -> error("unexpected role")
                }
                "role_retry" -> {
                    assertEquals(independentTextMemberSystem, system)
                    assertEquals("role2", id)
                    assertEquals("Check dispatch", p.getString("assignment"))
                    assertEquals(0, p.getJSONArray("reports").length())
                    assertFalse(raw.contains("An unstructured reply."))
                    repaired.complete(Unit)
                    """{"finding":"Dispatch unconfirmed.","dissent":"Delivery is not assured.","sum_terms":[]}"""
                }
                "synthesis" -> {
                    val reports = p.getJSONArray("reports")
                    assertEquals(listOf("role1","role2","role3"), (0 until reports.length()).map { reports.getJSONObject(it).getString("id") })
                    assertFalse(reports.getJSONObject(1).has("checked_sum"))
                    """{"answer":"12 on hand; delivery unconfirmed."}"""
                }
                "audit" -> {
                    assertEquals(0, p.getJSONArray("reports").length())
                    assertFalse(raw.contains("signed_terms"))
                    assertEquals("Delivery is not assured.", p.getJSONArray("additional_objections").getJSONObject(0).getString("dissent"))
                    """{"verdict":"accept"}"""
                }
                else -> error("unexpected stage")
            }
        }) }
        assertTrue(result.text.startsWith("12 on hand"))
        assertEquals(7, calls.size)
        assertEquals(calls.size, calls.toSet().size)
    }

    @Test fun aBadMemberCannotBuyUnboundedRetriesOrSubmitACalculatedTotalAsVerified() = runBlocking {
        val objective = "Check the inventory and independently review the final report."
        for (bad in listOf("""{"finding":"ok","checked_sum":{"total":99}}""",
            """{"finding":"ok","sum_terms":["5"]}""", """{"finding":"ok","sum_terms":[1.1]}""",
            """{"finding":"ok","sum_terms":[1000000001]}""", """{"finding":"first","finding":"second"}""",
            """{"finding":"ok","sum_terms":[1,2,3,4,5,6,7,8,9,10,11,12,13]}""", "transport", "cancel", "no headroom")) {
            val stages = mutableListOf<String>()
            val result = runCatching { runAutoGoalTeamDelivery(objective, TeamResultLabels(), { _, raw ->
                val p = JSONObject(raw)
                val stage = p.getString("stage")
                stages += stage
                when (stage) {
                    "plan" -> plan(*((1..(if (bad == "no headroom") 7 else 1)).map { "WORK|-|Count box $it" } + "REVIEW|-|Audit the count").toTypedArray())
                    "role", "role_retry" -> when (bad) {
                        "transport" -> throw IOException("offline")
                        "cancel" -> throw CancellationException()
                        else -> bad
                    }
                    else -> error("Unexpected stage")
                }
            }) }
            assertTrue(result.isFailure)
            if (bad == "cancel") assertTrue(result.exceptionOrNull() is CancellationException)
            assertFalse("synthesis" in stages)
            assertEquals(if (bad in setOf("transport", "cancel", "no headroom")) 0 else 1, stages.count { it == "role_retry" })
        }
    }

    @Test fun copiedFindingsAreMarkedForTheWriterWithoutSuppressingDissentOrLeakingReportsToReview() = runBlocking {
        val objective = "Compare two event ledgers. Then independently review the final report."
        val seen = Collections.synchronizedList(mutableListOf<String>())
        val delivery = runAutoGoalTeamDelivery(objective, TeamResultLabels(), { system, raw ->
            val p = JSONObject(raw)
            val stage = p.getString("stage")
            seen.add(stage)
            when (stage) {
                "plan" -> plan("WORK|-|Inspect ledger A", "WORK|-|Inspect ledger B", "WORK|-|Inspect schedule", "REVIEW|-|Check the report")
                "role" -> when (p.getString("id")) {
                    "role1" -> """{"finding":"18 open."}"""
                    "role2" -> """{"finding":"18 open.","dissent":"One entry is disputed."}"""
                    else -> report("Closed on Friday.")
                }
                "synthesis", "rewrite" -> {
                    assertEquals(3, p.getJSONArray("reports").length())
                    val copies = p.getJSONArray("matching_finding_ids")
                    assertEquals(1, copies.length())
                    assertEquals(listOf("role1", "role2"), copies.getJSONArray(0).let { (0 until it.length()).map(it::getString) })
                    if (stage == "rewrite") """{"answer":"18 open; one is disputed."}""" else """{"answer":"18 open."}"""
                }
                "audit", "recheck" -> {
                    assertEquals(if (stage == "audit") independentTextAuditSystem else independentTextRecheckSystem, system)
                    assertFalse(p.has("matching_finding_ids"))
                    assertEquals(0, p.getJSONArray("reports").length())
                    assertEquals("One entry is disputed.", p.getJSONArray("additional_objections").getJSONObject(0).getString("dissent"))
                    if (stage == "audit") """{"verdict":"request_changes","objection":"Dispute missing.","source_quote":"Compare two event ledgers","draft_quote":""}""" else """{"verdict":"accept"}"""
                }
                else -> error("Unexpected stage")
            }
        })
        assertEquals(8, seen.size)
        assertEquals(TeamReviewReceipt(4, TeamReviewScope.REVISION), delivery.review)
        assertTrue(delivery.text.startsWith("18 open; one is disputed."))
    }

    @Test fun aPlannersConclusionIsNotWriterEvidenceAndBothHandbacksUseOnlyVerifiedPassages() = runBlocking {
        val source = "Note B: handover moved to Thursday."
        val task = "Write a notice. $source Then independently review the final report."
        val original = "Handover is Friday."
        val revised = "Handover is Thursday."
        val badBrief = "Announce Monday as confirmed"
        for (mode in listOf("error", "omission", "invented-source", "invented-draft", "missing-source", "blank", "non-string", "uncited-editor")) {
            var turns = 0
            val result = runCatching { runAutoGoalTeamDelivery(task, TeamResultLabels(), { system, raw ->
                turns++
                val input = JSONObject(raw)
                when (val stage = input.getString("stage")) {
                    "plan" -> JSONObject().put("roles", org.json.JSONArray()).put("synthesis", badBrief)
                        .put("final_review", "Check the date in the notice").toString()
                    "synthesis", "rewrite" -> {
                        assertEquals(if (stage == "synthesis") independentTextWriterSystem else independentTextRewriteSystem, system)
                        assertFalse(raw.contains(badBrief))
                        assertFalse(input.has("brief"))
                        assertEquals(task, input.getString("objective"))
                        if (stage == "rewrite") assertEquals(source, input.getJSONObject("citation").getString("source_quote"))
                        JSONObject().put("answer", if (stage == "synthesis") original else revised).toString()
                    }
                    "audit" -> JSONObject().put("verdict", if (mode == "uncited-editor") "revise" else "request_changes")
                        .apply { if (mode == "uncited-editor") put("answer", "Unverified replacement") }
                        .put("objection", "Use the date in note B.")
                        .put("source_quote", when (mode) {
                            "invented-source" -> "Note C: Tuesday."
                            "blank" -> " "
                            "non-string" -> 12
                            "missing-source", "uncited-editor" -> null
                            else -> source
                        }).put("draft_quote", when (mode) { "invented-draft" -> "Saturday"; "omission" -> ""; else -> "Friday" }).toString()
                    "recheck" -> {
                        assertEquals(if (mode == "omission") "" else "Friday", input.getJSONObject("citation").getString("draft_quote"))
                        assertEquals(original, input.getString("rejected_draft"))
                        assertEquals(revised, input.getString("draft"))
                        """{"verdict":"accept"}"""
                    }
                    else -> error("unexpected stage")
                }
            }) }
            if (mode in setOf("error", "omission")) {
                assertEquals(5, turns)
                assertTrue(result.getOrThrow().text.startsWith(revised))
            } else {
                assertEquals(3, turns)
                assertEquals(TeamResultLabels().unverifiedReview, (result.exceptionOrNull() as TeamAnswerWithheld).reservation)
            }
        }
    }

    @Test fun explicitFinalAuditCannotPublishTheReviewersOwnReplacement() = runBlocking {
        val objective = "Check the release checklist. Offline results are missing. Then independently review the final report."
        for (accept in listOf(true, false)) {
            val stages = mutableListOf<String>()
            val result = runCatching { runAutoGoalTeamDelivery(objective, TeamResultLabels(), { _, raw ->
                val p = JSONObject(raw)
                stages += p.getString("stage")
                when (stages.last()) {
                    "plan" -> plan("WORK|-|Check the offline case", "REVIEW|-|Review release readiness")
                    "role" -> report("Offline check is missing.")
                    "synthesis" -> """{"answer":"Ready to release."}"""
                    "audit" -> """{"verdict":"revise","objection":"No offline test result.","answer":"Release tomorrow.","source_quote":"Offline results are missing.","draft_quote":"Ready to release."}"""
                    "rewrite" -> {
                        assertFalse(raw.contains("Release tomorrow."))
                        """{"answer":"Release is pending an offline test."}"""
                    }
                    "recheck" -> {
                        assertEquals("role2", p.getString("id"))
                        assertEquals("Release is pending an offline test.", p.getString("draft"))
                        if (accept) """{"verdict":"accept"}""" else """{"verdict":"withhold","objection":"No result yet."}"""
                    }
                    else -> error("Unexpected stage")
                }
            }) }
            assertEquals(listOf("plan", "role", "synthesis", "audit", "rewrite", "recheck"), stages)
            if (accept) {
                val delivery = result.getOrThrow()
                assertEquals(TeamReviewReceipt(2, TeamReviewScope.REVISION), delivery.review)
                assertTrue(delivery.withReceipt("2 roles", "rechecked").startsWith("Release is pending an offline test."))
                assertTrue(delivery.withReceipt("2 roles", "rechecked").endsWith("2 roles\nrechecked"))
                assertFalse(delivery.text.contains("Release tomorrow."))
            } else assertEquals("No result yet.", (result.exceptionOrNull() as TeamAnswerWithheld).reservation)
        }
    }

    @Test fun tableOnlyReceiptCannotPassForAnExplicitReviewOfTheWholeDraft() = runBlocking {
        val objective = "Compare bids. Then independently review the final report.\n" +
            "| input | gate | west | east |\n|---|---|---|---|\n| price | < 2 | 2 | 1 |"
        for (mode in listOf("accept", "table-only", "wrong-set", "veto")) {
            var checkedText = ""
            val result = runCatching { runAutoGoalTeamDelivery(objective, TeamResultLabels(), { _, raw ->
                val p = JSONObject(raw)
                when (p.getString("stage")) {
                    "plan" -> plan("REVIEW|-|Review the report")
                    "synthesis" -> """{"answer":"Only east meets the price limit."}"""
                    "audit" -> {
                        checkedText = p.getString("draft")
                        assertTrue("Pass all gates: east" in checkedText)
                        when (mode) {
                            "accept" -> """{"verdict":"accept","pass_all":["east"]}"""
                            "table-only" -> """{"pass_all":["east"],"purpose":"Compare","limitation":"Quoted prices only."}"""
                            "wrong-set" -> """{"verdict":"accept","pass_all":["west"]}"""
                            else -> """{"verdict":"withhold","objection":"Quotes expired."}"""
                        }
                    }
                    else -> error("Unexpected stage")
                }
            }) }
            when (mode) {
                "accept" -> {
                    assertEquals(checkedText, result.getOrThrow().text)
                    assertEquals(TeamReviewReceipt(1, TeamReviewScope.DRAFT), result.getOrThrow().review)
                }
                "veto" -> assertEquals("Quotes expired.", (result.exceptionOrNull() as TeamAnswerWithheld).reservation)
                else -> assertTrue(result.exceptionOrNull() is TeamTableMismatch)
            }
        }
    }

    @Test fun rewriteMustReachTheSameIndependentEditorAndCanStillBeVetoed() = runBlocking {
        for (mode in listOf("approve", "request", "repeat-request", "reject", "ambiguous", "duplicate", "cut-review", "cut-rewrite", "unchanged", "cancel", "offline", "blank", "oversized")) {
            val draft = "Confirmed on Friday."
            val changed = "Friday is provisional."
            val objection = "No confirmation."
            val fake = Fake(plan("WORK|-|Check availability", "REVIEW|-|Audit booking")) { p ->
                when (p.getString("stage")) {
                    "role" -> """{"finding":"A private-to-the-writer finding.","dissent":"Still unresolved."}"""
                    "synthesis" -> JSONObject().put("answer", draft).toString()
                    "audit" -> if (mode in listOf("request", "repeat-request"))
                        JSONObject().put("verdict", "request_changes").put("objection", objection).toString()
                    else JSONObject().put("verdict", "revise").put("objection", objection).put("answer", draft).toString()
                    "rewrite" -> {
                        assertEquals(draft, p.getString("draft"))
                        assertEquals(objection, p.getString("objection"))
                        assertEquals("A private-to-the-writer finding.", p.getJSONArray("reports").getJSONObject(0).getString("finding"))
                        if (mode == "cancel") throw CancellationException()
                        if (mode == "cut-rewrite") """{"answer":"""
                        else JSONObject().put("answer", if (mode == "unchanged") "Confirmed  on Friday." else changed).toString()
                    }
                    "recheck" -> {
                        assertEquals("role2", p.getString("id"))
                        assertEquals(draft, p.getString("rejected_draft"))
                        assertEquals(changed, p.getString("draft"))
                        assertEquals(objection, p.getString("objection"))
                        assertEquals(0, p.getJSONArray("reports").length())
                        assertEquals("Still unresolved.", p.getJSONArray("additional_objections").getJSONObject(0).getString("dissent"))
                        when (mode) {
                            "approve", "request" -> """{"verdict":"accept"}"""
                            "repeat-request" -> """{"verdict":"request_changes","objection":"No support for Friday."}"""
                            "reject" -> """{"verdict":"withhold","objection":"No support for Friday."}"""
                            "duplicate" -> """{"verdict":"withhold","verdict":"accept"}"""
                            "cut-review" -> """{"verdict":"accept""""
                            "offline" -> throw IOException("fixture offline")
                            "blank" -> ""
                            "oversized" -> "x".repeat(1500)
                            else -> """{"verdict":"accept","objection":"But maybe not."}"""
                        }
                    }
                    else -> error("unexpected stage")
                }
            }
            val run = runCatching { fake.run() }
            assertEquals(mode, if (mode in listOf("unchanged", "cut-rewrite", "cancel")) 5 else 6, fake.calls.size)
            if (mode in listOf("approve", "request")) {
                assertTrue(changed in run.getOrThrow() && objection in run.getOrThrow() && draft !in run.getOrThrow())
            } else if (mode == "cancel") {
                assertTrue(run.exceptionOrNull() is CancellationException)
            } else {
                val held = run.exceptionOrNull() as TeamAnswerWithheld
                assertEquals(if (mode in listOf("reject", "repeat-request")) "No support for Friday." else objection, held.reservation)
                assertFalse("Team completed." in fake.events)
            }
        }
    }

    @Test fun handbackFundsBothTurnsOrNeither() = runBlocking {
        for (roles in 8..10) for (explicitRequest in listOf(false, true)) {
            val jobs = (1 until roles).map { "WORK|-|Check item $it" } + "REVIEW|-|Final check"
            val fake = Fake(plan(*jobs.toTypedArray())) { p ->
                when (p.getString("stage")) {
                    "role" -> report("Found.")
                    "synthesis" -> """{"answer":"Initial"}"""
                    "audit" -> if (explicitRequest) """{"verdict":"request_changes","objection":"Disputed"}"""
                        else """{"verdict":"revise","objection":"Disputed","answer":"Initial"}"""
                    "rewrite" -> """{"answer":"Changed"}"""
                    "recheck" -> """{"verdict":"accept"}"""
                    else -> error("unexpected stage")
                }
            }
            val run = runCatching { fake.run() }
            assertEquals(if (roles == 8) 12 else roles + 2, fake.calls.size)
            if (roles == 8) assertTrue(run.getOrThrow().startsWith("Changed"))
            else assertEquals("Disputed", (run.exceptionOrNull() as TeamAnswerWithheld).reservation)
        }
    }

    @Test fun requestChangesRequiresOnlyAnExplicitNonblankObjection() = runBlocking {
        for (receipt in listOf("""{"verdict":"request_changes"}""", """{"verdict":"request_changes","objection":" "}""",
            """{"verdict":"request_changes","objection":"No source","answer":"Unchecked"}""")) {
            val fake = Fake(plan("REVIEW|-|Verify")) {
                if (it.getString("stage") == "synthesis") """{"answer":"Draft"}""" else receipt
            }
            assertTrue(runCatching { fake.run() }.isFailure)
            assertEquals(listOf("plan", "synthesis", "audit"), fake.calls)
        }
    }

    @Test fun echoedExampleIsNotAPublicCorrectionOrAReasonToStartMoreWork() = runBlocking {
        for (decision in listOf("revise", "request_changes", "withhold")) {
            val fake = Fake(plan("WORK|-|Find the source", "REVIEW|-|Final check")) { p ->
                when (p.getString("stage")) {
                    "role" -> report("No source.", "Source is missing.")
                    "synthesis" -> """{"answer":"Draft."}"""
                    "audit" -> JSONObject().put("verdict", decision).put("objection", "Brief error in draft.")
                        .apply { if (decision == "revise") put("answer", "Unreviewed.") }.toString()
                    else -> error("unexpected stage")
                }
            }
            val withheld = runCatching { fake.run() }.exceptionOrNull() as TeamAnswerWithheld
            assertEquals(TeamResultLabels().noReviewReason, withheld.reservation)
            assertTrue("Source is missing." in withheld.publicObjections)
            assertEquals(4, fake.calls.size)
        }
    }

    @Test fun trimmingLegacyDraftIsNotAnEditorialCorrection() = runBlocking {
        val fake = Fake(plan("REVIEW|-|Final check")) { p ->
            when (p.getString("stage")) {
                "synthesis" -> "  Initial response\nEND"
                "audit" -> """{"verdict":"revise","objection":"Not supported","answer":"Initial response"}"""
                "rewrite" -> """{"answer":"Initial response"}"""
                else -> error("unexpected stage")
            }
        }
        assertEquals("Not supported", (runCatching { fake.run() }.exceptionOrNull() as TeamAnswerWithheld).reservation)
        assertEquals(listOf("plan", "synthesis", "audit", "rewrite"), fake.calls)
    }

    @Test fun finalEditorIsAnAllocatedRoleAndItsDecisionIsNotAnotherSynthesis() = runBlocking {
        val jobs = (1..9).map { "WORK|-|Evaluate item $it" } + "REVIEW|2,5|Audit edge cases"
        val fake = Fake(plan(*jobs.toTypedArray())) { request ->
            when (request.getString("stage")) {
                "role" -> report(request.getString("id"), if (request.getString("id") == "role9") "Still disputed." else "-")
                "synthesis" -> {
                    assertEquals(9, request.getJSONArray("reports").length())
                    """{"answer":"Both cases pass."}"""
                }
                "audit" -> {
                    assertEquals("Both cases pass.", request.getString("draft"))
                    val parents = request.getJSONArray("reports")
                    assertEquals(listOf("role2", "role5"), (0 until parents.length()).map { parents.getJSONObject(it).getString("id") })
                    val other = request.getJSONArray("additional_objections")
                    assertEquals(1, other.length())
                    assertEquals(setOf("id", "dissent"), other.getJSONObject(0).keys().asSequence().toSet())
                    assertEquals("role9", other.getJSONObject(0).getString("id"))
                    assertEquals("Still disputed.", other.getJSONObject(0).getString("dissent"))
                    """{"verdict":"revise","objection":"One threshold was missed.","answer":"Only the second passes."}"""
                }
                else -> error("Unexpected stage")
            }
        }
        val result = fake.run()
        assertFalse(result.contains("Both cases pass."))
        for (part in listOf("Only the second passes.", "One threshold was missed.", "Still disputed.")) assertTrue(part in result)
        assertEquals(12, fake.calls.size)
        assertEquals(listOf("synthesis", "audit"), fake.calls.takeLast(2))
    }

    @Test fun independentObjectionCanVetoAnApparentlyCompleteSynthesisWithoutExposingItsReport() = runBlocking {
        for (dispute in listOf(false, true)) {
            val objection = "The readings come from a simulation, not a measured sample."
            val unpublished = "The candidate was experimentally verified."
            val reviewerReason = "No candidate-specific measurements were supplied."
            val fake = Fake(plan("WORK|-|Summarize readings", "CRITIC|-|Check provenance",
                "REVIEW|1|Review the conclusion")) { p ->
                when (p.getString("stage")) {
                    "role" -> {
                        assertFalse(p.has("additional_objections"))
                        assertEquals(0, p.getJSONArray("reports").length())
                        if (p.getString("id") == "role2") report("Non-parent finding must stay out of the audit.", if (dispute) objection else "-")
                        else report("Reported readings.")
                    }
                    "synthesis" -> JSONObject().put("answer", unpublished).toString()
                    "audit" -> {
                        assertFalse(p.toString().contains("Non-parent finding"))
                        if (p.has("additional_objections")) {
                            assertEquals(objection, p.getJSONArray("additional_objections").getJSONObject(0).getString("dissent"))
                            JSONObject().put("verdict", "withhold").put("objection", reviewerReason).toString()
                        } else """{"verdict":"accept"}"""
                    }
                    else -> error("Unexpected stage")
                }
            }
            val result = runCatching { fake.run() }
            if (dispute) {
                val failure = result.exceptionOrNull() as TeamAnswerWithheld
                assertEquals(reviewerReason, failure.reservation)
                assertEquals("\n\nReported disagreements:\n- [role2] $objection", failure.publicObjections)
                assertFalse(unpublished in failure.publicObjections)
                assertFalse("Team completed." in fake.events)
            } else assertEquals(unpublished, result.getOrThrow())
            assertEquals(5, fake.calls.size)
        }
    }

    @Test fun withheldMalformedOrCancelledAuditsCannotPublishTheDraft() = runBlocking {
        for (audit in listOf("""{"verdict":"withhold","objection":"No source."}""",
            """{"verdict":"accept","answer":"unexpected"}""", """{"verdict":"revise","objection":"wrong","answer":"Unreviewed"}""",
            """{"verdict":"revise","objection":"wrong"}""", "partial", "cancel")) {
            val fake = Fake(plan("WORK|-|Find the source", "REVIEW|1|Audit it")) { request ->
                when (request.getString("stage")) {
                    "role" -> report("first")
                    "audit" -> if (audit == "cancel") throw CancellationException() else audit
                    else -> """{"answer":"Unreviewed"}"""
                }
            }
            val failure = runCatching { fake.run() }.exceptionOrNull()
            assertNotNull(failure)
            if ("withhold" in audit) assertEquals("No source.", (failure as TeamAnswerWithheld).reservation)
            if (audit == "cancel") assertTrue(failure is CancellationException)
            assertFalse("Team completed." in fake.events)
        }
    }

    @Test fun reviewerWithDownstreamConsumersStaysInDependencyOrder() = runBlocking {
        val fake = Fake(plan("WORK|-|Count", "REVIEW|1|Check count", "WORK|2|Estimate cost")) {
            if (it.getString("stage") == "synthesis") "Done.\nEND" else report(it.getString("id"))
        }
        assertEquals("Done.", fake.run())
        assertEquals(listOf("plan", "role1", "role2", "role3", "synthesis"), fake.calls)
    }

    @Test fun completeJsonFindingsAllowUnreportedReservationsButNotPartialOrMixedObjects() = runBlocking {
        for (text in listOf("""{"finding":"Reported."}""", """{"finding":"Reported.","dissent":null}""",
            """{"finding":"Reported.","dissent":"Unresolved."}""")) {
            val fake = Fake(plan(role("author"))) { if (it.getString("stage") == "role") text else "Summary.\nEND" }
            assertEquals("Unresolved." in text, "Unresolved." in fake.run())
        }
        for (bad in listOf("""{"finding":"partial"""", """{"dissent":"missing result"}""", """{"finding":7}""",
            """{"finding":"ok","dissent":false}""", """{"finding":"ok","tools":[]}""", """{"finding":"ok"}{}""")) {
            val fake = Fake(plan(role("author"))) { bad }
            assertTrue(runCatching { fake.run() }.isFailure)
            assertEquals(listOf("plan", "author"), fake.calls)
        }
    }

    @Test fun jsonSynthesisMustBeOneCompletePublicAnswer() = runBlocking {
        assertEquals("Combined.", Fake(plan()) { """{"answer":"Combined."}""" }.run())
        for (bad in listOf("{\"answer\":\"cut", """{"answer":false}""", """{"answer":" "}""",
            """{"answer":"ok","tool_calls":[]}""", """{"answer":"ok"} trailing""")) {
            assertTrue(runCatching { Fake(plan()) { bad }.run() }.isFailure)
        }
    }

    @Test fun positionalRolesUseHostIdsAndKeepDistinctDependencies() = runBlocking {
        val fake = Fake(plan("WORK|-|Summarize counts.", "CRITIC|-|Consider omissions.", "REVIEW|1, 2|Audit both.")) {
            if (it.getString("stage") == "synthesis") "Done.\nEND" else {
                if (it.getString("id") == "role3") {
                    val inputs = it.getJSONArray("reports")
                    assertEquals(listOf("role1", "role2"), (0 until inputs.length()).map { i -> inputs.getJSONObject(i).getString("id") })
                }
                if (it.getString("stage") == "audit") {
                    assertEquals("Done.", it.getString("draft"))
                    """{"verdict":"accept"}"""
                } else report(it.getString("id"))
            }
        }
        assertEquals("Done.", fake.run())
        for (bad in listOf("REVIEW|2|self", "CRITIC|0|zero", "WORK|1,1|duplicate", "ROLE|x|worker|-|mixed")) {
            val rejected = Fake(plan("WORK|-|first", bad))
            assertTrue(runCatching { rejected.run() }.isFailure)
            assertEquals(listOf("plan"), rejected.calls)
        }
    }

    private fun role(id: String, parents: String = "-", kind: String = "worker") =
        "ROLE|$id|$kind|$parents|private-assignment-$id"

    private fun plan(vararg roles: String) = (roles.toList() + "SYNTHESIS|private-brief").joinToString("\n")
    private fun report(id: String, dissent: String = "-") = "FINDING|public-$id\nDISSENT|$dissent\nEND"

    private class Fake(val plan: String, val respond: suspend (JSONObject) -> String = { error("Unexpected call") }) {
        val calls = Collections.synchronizedList(mutableListOf<String>())
        val events = mutableListOf<String>()

        suspend fun run(objective: String = "private-objective"): String = runAutoGoalTeam(objective, { system, input ->
            val message = JSONObject(input)
            assertEquals(objective, message.getString("objective"))
            assertFalse(system.contains(objective))
            val stage = message.getString("stage")
            calls.add(if (stage == "role") message.getString("id") else stage)
            if (stage == "plan") plan else respond(message)
        }, { events.add(it) })
    }

    @Test fun zeroRolesStillMakesASeparateDirectAnswerCall() = runBlocking {
        val fake = Fake(plan()) {
            assertEquals("private-brief", it.getString("brief"))
            assertEquals(0, it.getJSONArray("reports").length())
            "First line.\r\nSecond line.\r\nEND\r\n"
        }
        assertEquals("First line.\r\nSecond line.", fake.run())
        assertEquals(listOf("plan", "synthesis"), fake.calls)
        assertEquals(listOf("Planning team.", "Plan accepted: 0 roles.", "Synthesizing answer.", "Team completed."), fake.events)
    }

    @Test fun tenIndependentJobsOverlapAtMostThreeAtATimeAndUseExactlyTwelveCalls() = runBlocking {
        withTimeout(5000) {
            val ids = (1..10).map { "job$it" }
            val active = AtomicInteger()
            val peak = AtomicInteger()
            val full = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val fake = Fake(plan(*ids.map { role(it) }.toTypedArray())) { request ->
                if (request.getString("stage") == "synthesis") {
                    assertEquals(0, active.get())
                    val reports = request.getJSONArray("reports")
                    assertEquals(ids, (0 until reports.length()).map { reports.getJSONObject(it).getString("id") })
                    "Combined.\nEND"
                } else {
                    assertEquals(0, request.getJSONArray("reports").length())
                    val count = active.incrementAndGet()
                    peak.updateAndGet { maxOf(it, count) }
                    if (count == 3) full.complete(Unit)
                    try {
                        release.await()
                        report(request.getString("id"))
                    } finally {
                        active.decrementAndGet()
                    }
                }
            }
            val result = async { fake.run() }
            full.await()
            release.complete(Unit)
            assertEquals("Combined.", result.await())
            assertEquals(3, peak.get())
            assertEquals(12, fake.calls.size)
            assertEquals(ids.toSet(), fake.calls.drop(1).dropLast(1).toSet())
        }
    }

    @Test fun forwardDependenciesReceiveOnlyDirectReportsAndDissentSurvivesSynthesis() = runBlocking {
        withTimeout(5000) {
            val reservation = "The sample omits weekends."
            val objection = "The dates are unconfirmed."
            val reviewDone = CompletableDeferred<Unit>()
            val fake = Fake(plan(role("review", "draft,critic", "reviewer"), role("critic", "source", "dissent"),
                role("slow"), role("draft"), role("source"))) { request ->
                val inputs = request.getJSONArray("reports")
                val reports = (0 until inputs.length()).map { inputs.getJSONObject(it) }
                when (request.optString("id", "")) {
                    "slow" -> {
                        // An unrelated root must not hold up a dependency-ready reviewer.
                        reviewDone.await()
                        report("slow")
                    }
                    "source", "draft" -> {
                        assertTrue(reports.isEmpty())
                        report(request.getString("id"))
                    }
                    "critic" -> {
                        assertEquals("dissent", request.getString("kind"))
                        assertEquals("public-source", reports.single().getString("finding"))
                        report("critic", reservation)
                    }
                    "review" -> {
                        assertEquals("reviewer", request.getString("kind"))
                        assertEquals(listOf("public-draft", "public-critic"), reports.map { it.getString("finding") })
                        assertEquals(reservation, reports.last().getString("dissent"))
                        reviewDone.complete(Unit)
                        report("review", objection)
                    }
                    else -> {
                        assertEquals("synthesis", request.getString("stage"))
                        assertEquals(5, reports.size)
                        "A summary that omits the reservations.\nEND"
                    }
                }
            }
            val answer = fake.run()
            assertTrue(answer.endsWith("Reported disagreements:\n- [review] $objection\n- [critic] $reservation"))
            assertEquals("synthesis", fake.calls.last())
            val progress = Regex("Role [1-5]/5 \\((worker|reviewer|dissent)\\) (started|completed)\\.")
            val roleEvents = fake.events.filter { progress.matches(it) }
            assertEquals(10, roleEvents.distinct().size)
            assertEquals(listOf("Planning team.", "Plan accepted: 5 roles.", "Synthesizing answer.", "Team completed."),
                fake.events - roleEvents.toSet())
        }
    }

    @Test fun invalidPlansCannotDispatchEvenAnOtherwiseReadyRoot() = runBlocking {
        val invalid = listOf(
            plan(role("bad id")), plan(role("a"), role("a")), plan(role("a", "missing")),
            plan(role("a", "a")), plan(role("ok"), role("a", "b"), role("b", "a")),
            plan(role("a"), role("b", "a,a")), plan(role("a", kind = "executor")),
            plan(*(1..11).map { role("r$it") }.toTypedArray()),
            plan(role("a"), role("b", "a"), role("c", "a"), role("d", "a"), role("e", "a")),
            plan(role("a"), role("b"), role("c"), role("d"), role("e", "a,b,c,d")),
            plan("ROLE|a|worker|-|"), plan("ROLE|a|worker|-|unexpected|field"),
            role("a"), plan(role("a")) + "\nextra", "SYNTHESIS|" + "a".repeat(401), "x".repeat(6001)
        )
        for (bad in invalid) {
            val fake = Fake(bad)
            assertTrue(runCatching { fake.run() }.exceptionOrNull() is IllegalStateException)
            assertEquals(listOf("plan"), fake.calls)
            assertEquals("Team stopped without an answer.", fake.events.last())
        }
    }

    @Test fun interruptedOrFailedBranchCancelsSiblingAndCannotSynthesize() = runBlocking {
        withTimeout(5000) {
            for (fault in listOf("transport", "cancel", "truncated", "blank", "oversized")) {
                val started = CompletableDeferred<Unit>()
                val stopped = CompletableDeferred<Unit>()
                val fake = Fake(plan(role("waiter"), role("broken"), role("later", "broken"))) { request ->
                    when (request.getString("id")) {
                        "waiter" -> try {
                            started.complete(Unit)
                            awaitCancellation()
                        } finally {
                            stopped.complete(Unit)
                        }
                        "broken" -> {
                            started.await()
                            when (fault) {
                                "transport" -> throw IOException("private transport detail")
                                "cancel" -> throw CancellationException("private interruption detail")
                                "blank" -> " "
                                "oversized" -> report("x".repeat(2100))
                                else -> "FINDING|partial\nDISSENT|-"
                            }
                        }
                        else -> error("Unexpected dependent or synthesis")
                    }
                }
                val failure = runCatching { fake.run() }.exceptionOrNull()
                if (fault == "cancel") {
                    assertTrue(failure is CancellationException)
                    assertEquals("Team interrupted.", fake.events.last())
                } else {
                    assertTrue("$fault: $failure", failure is IllegalStateException && failure !is CancellationException)
                    assertEquals("Team stopped without an answer.", fake.events.last())
                }
                assertTrue(stopped.isCompleted)
                assertEquals(setOf("plan", "waiter", "broken"), fake.calls.toSet())
                assertFalse(fake.events.any { "private" in it || "Team completed." == it })
            }
        }
    }

    @Test fun callerCancellationPropagatesWithoutNewCalls() = runBlocking {
        withTimeout(5000) {
            val started = CompletableDeferred<Unit>()
            val fake = Fake(plan(role("first"), role("later", "first"))) {
                started.complete(Unit)
                awaitCancellation()
            }
            val result = async { fake.run() }
            started.await()
            result.cancelAndJoin()
            assertTrue(result.isCancelled)
            assertEquals(listOf("plan", "first"), fake.calls)
            assertEquals("Team interrupted.", fake.events.last())
        }
    }

    @Test fun invalidObjectivesAndIncompleteFinalResponsesCannotReturnAnAnswer() = runBlocking {
        for (objective in listOf("  ", "x".repeat(8001))) {
            val fake = Fake(plan())
            assertTrue(runCatching { fake.run(objective) }.exceptionOrNull() is IllegalArgumentException)
            assertTrue(fake.calls.isEmpty())
        }
        for (reply in listOf("partial answer", "END", "x".repeat(8001) + "\nEND")) {
            val fake = Fake(plan()) { reply }
            assertTrue(runCatching { fake.run() }.exceptionOrNull() is IllegalStateException)
            assertEquals(listOf("plan", "synthesis"), fake.calls)
            assertFalse("Team completed." in fake.events)
        }
    }

    @Test fun plannerAndSynthesisTransportFailuresStopWithoutRetry() = runBlocking {
        for (broken in listOf("plan", "synthesis")) {
            val calls = mutableListOf<String>()
            val events = mutableListOf<String>()
            val failure = runCatching {
                runAutoGoalTeam("Summarize a paragraph.", { _, input ->
                    val stage = JSONObject(input).getString("stage")
                    calls.add(stage)
                    if (stage == broken) throw IOException("private transport detail")
                    plan()
                }, { events.add(it) })
            }.exceptionOrNull()
            assertTrue(failure is IllegalStateException && failure.cause is IOException)
            assertEquals(if (broken == "plan") listOf("plan") else listOf("plan", "synthesis"), calls)
            assertEquals("Team stopped without an answer.", events.last())
            assertFalse(events.any { "private" in it })
        }
    }
}
