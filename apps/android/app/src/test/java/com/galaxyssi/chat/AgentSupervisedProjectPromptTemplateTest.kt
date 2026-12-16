package com.galaxyssi.chat

import org.junit.Assert.assertNotSame
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentSupervisedProjectPromptTemplateTest {
    @Test fun largeGeneralCatalogKeepsDirectSearchAndDefersUnrelatedOperations() {
        val base = context()
        val sample = base.nativeTools.first()
        val filler = (1..99).map { sample.copy(id = "galaxyssi.hardware.synthetic.$it") }
        val ids = AgentWebIntelligenceNativeTools.directSearchToolIds + AgentToolInspectionTools.toolIds
        val web = AgentWebIntelligenceService(
            fetcher = AgentWebIntelligenceFetcher { _, _, _, _, _ -> error("Metadata only") },
            store = AgentInMemoryWebIntelligenceStore())
        val tools = filler + (AgentWebIntelligenceNativeTools.definitions(web) +
            AgentToolDiscoveryTools.definition() + AgentToolInspectionTools.definition())
            .map { it.descriptor }.filter { it.id in ids }
        val catalog = base.copy(nativeTools = tools,
            capabilityMatrix = AgentRuntimeCapabilityMatrix.build(tools, emptyList(), emptyList()))
        fun render(blocked: Set<String> = emptySet(), recent: Set<String> = emptySet(), phone: Boolean = false) =
            AgentSupervisedProjectPromptTemplate.render(catalog, false, 240,
                temporarilyBlockedToolIds = blocked, phoneControl = phone, developmentContext = false,
                recentlyUsedToolIds = recent)
        fun lines(s: String) = s.lineSequence().filter { it.startsWith("- ") }.toList()
        val ordinary = render()
        assertTrue(lines(ordinary).map { it.substringBefore(" |").removePrefix("- ") }.toSet() == ids)
        val search = lines(ordinary).single { it.startsWith("- ${AgentWebIntelligenceNativeTools.SEARCH} ") }
        assertTrue(search.contains("query!:string") && search.contains("limit:integer") &&
            search.contains("profile:fast|balanced|deep") && search.contains("engine_fanout:integer"))
        assertTrue(lines(ordinary).single { it.startsWith("- ${AgentToolInspectionTools.DESCRIBE} ") }
            .contains("tool_id!:string"))
        assertTrue(ordinary.contains("Available families: hardware, tools, web."))
        assertTrue(ordinary.substringAfter("Available phone tools:").length < 2_000)
        val promoted = filler.first().id
        assertTrue(lines(render(recent = setOf(promoted))).size == 7)
        assertFalse(render(blocked = setOf(promoted), recent = setOf(promoted)).contains(promoted + " |"))
        assertTrue(render(blocked = setOf(AgentToolInspectionTools.DESCRIBE)).contains(promoted + " |"))
        assertTrue(render(blocked = setOf(AgentToolDiscoveryTools.ID)).contains(promoted + " |"))
        assertTrue(render(phone = true).contains(promoted + " |"))
        assertSame(ordinary, render())
    }

    @Test fun carryForwardOnlyRecentlyUsedOrInspectedTools() {
        fun action(id: String, target: String = "", status: AgentActionStatus = AgentActionStatus.COMPLETED) =
            AgentAction(id = id, kind = AgentActionKind.CALL_NATIVE_TOOL, target = id, risk = AgentRisk.LOW,
                status = status, description = id, requiresConfirmation = false,
                parameters = mapOf("input_json" to org.json.JSONObject().put("tool_id", target).toString()))
        val history = (1..8).map { action("galaxyssi.hardware.test.$it") } + listOf(
            action(AgentToolInspectionTools.DESCRIBE, "galaxyssi.app.news"),
            action(AgentToolInspectionTools.DESCRIBE, "not.completed", AgentActionStatus.FAILED),
            action(AgentToolDiscoveryTools.ID))
        val recent = AgentProgressiveToolCatalog.recent(history)
        assertTrue(recent == setOf("galaxyssi.hardware.test.6", "galaxyssi.hardware.test.7",
            "galaxyssi.hardware.test.8", "galaxyssi.app.news"))
    }

    @Test fun unclassifiedRequestsSeeTheFullTimerSignatureAndPhoneExecutionBoundary() {
        val original = context()
        val timer = original.nativeTools.first().copy(
            id = AgentNativeToolAgentActionAdapter.defaultToolId(AgentActionKind.SET_ALARM),
            inputSchema = AgentNativeJsonSchema.objectSchema(properties = mapOf(
                "timer_operation" to AgentNativeJsonSchema.string(),
                "timer_seconds" to AgentNativeJsonSchema.integer(minimum = 1))))
        val tools = original.nativeTools + timer
        val context = original.copy(nativeTools = tools,
            capabilityMatrix = AgentRuntimeCapabilityMatrix.build(tools, emptyList(), emptyList()))
        val prompt = AgentSupervisedProjectPromptTemplate.render(context, false, 64,
            detailedToolIds = emptySet(), developmentContext = false)
        val signature = prompt.lineSequence().single { it.startsWith("- ${timer.id}") }
        assertTrue(signature.contains("timer_operation"))
        assertTrue(signature.contains("timer_seconds"))
        assertTrue(prompt.contains("web timer, Desktop app or scheduled cloud task is not a substitute"))
        assertTrue(prompt.contains("Do not claim success until phone receipts verify"))
    }
    @Test fun completionContainsTheDeliveredAnswerRatherThanInstructionsToAnotherWriter() {
        for (continuation in listOf(false, true)) {
            for (development in listOf(false, true)) {
                val prompt = AgentSupervisedProjectPromptTemplate.render(context(), continuation, 240,
                    developmentContext = development)
                assertTrue(prompt.contains("description is rendered verbatim as the user's final answer"))
                assertTrue(prompt.contains("no downstream writer or tool will expand it"))
                assertTrue(prompt.contains("requested Markdown images using observed URLs"))
                assertTrue(prompt.contains("Do not describe a future answer"))
            }
        }
    }
    @Test fun ordinaryResearchGetsDirectCompleteSearchSchemasWithoutDevelopmentContract() {
        val original = context()
        val search = original.nativeTools.first().copy(id = AgentWebIntelligenceNativeTools.SEARCH,
            inputSchema = AgentNativeJsonSchema.objectSchema(properties = mapOf(
                "query" to AgentNativeJsonSchema.string(),
                "verticals" to AgentNativeJsonSchema.array(AgentNativeJsonSchema.string(enumValues = listOf("image", "news"))),
                "engine_fanout" to AgentNativeJsonSchema.integer(minimum = 1, maximum = 32))))
        val tools = original.nativeTools + search
        val context = original.copy(nativeTools = tools,
            capabilityMatrix = AgentRuntimeCapabilityMatrix.build(tools, emptyList(), emptyList()))
        val light = AgentSupervisedProjectPromptTemplate.render(context, false, 64,
            detailedToolIds = emptySet(), developmentContext = false)
        val full = AgentSupervisedProjectPromptTemplate.render(context, false, 64,
            detailedToolIds = emptySet(), developmentContext = true)
        val line = light.lineSequence().single { it.startsWith("- ${search.id}") }
        assertTrue(line.contains("engine_fanout"))
        assertTrue(line.contains("\"maximum\":32"))
        assertTrue(light.contains("invoke them directly, without discover/describe"))
        assertTrue(light.contains("Provider-native research:"))
        assertTrue(light.contains("no phone tool receipt is required for a public read-only answer"))
        assertFalse(full.contains("Provider-native research:"))
        assertFalse(light.contains("Persistent phone Linux uses Debian"))
        assertFalse(light.contains("Git: use"))
        assertTrue(full.contains("Git: use"))
        assertTrue(light.length < full.length)
        assertNotSame(light, full)
    }
    @Test fun phoneResultsAreDeclaredBeforeExecutionAndBoundToEveryFinalAnswer() {
        for (continuation in listOf(false, true)) {
            val prompt = AgentSupervisedProjectPromptTemplate.render(context(), continuation, 240, phoneControl = true)
            assertTrue(prompt.contains("Before execution declare completion_requirements.results"))
            assertTrue(prompt.contains("EVERY user-requested deliverable, not tool steps"))
            assertTrue(prompt.contains("preserve their IDs across revisions and recovery"))
            assertTrue(prompt.contains("Include every result.answer verbatim in the final description"))
            assertTrue(prompt.contains("This also applies to read-only tools"))
        }
    }

    @Test fun phonePlansAdvertiseReferencesAndHostOwnedSerialReadScheduling() {
        for (continuation in listOf(false, true)) {
            val prompt = AgentSupervisedProjectPromptTemplate.render(context(), continuation, 240, phoneControl = true)
            assertTrue(prompt.contains("\"ref\":\"step_name\""))
            assertTrue(prompt.contains("\"depends_on\":[],\"use_outputs_from\":[]"))
            assertTrue(prompt.contains("may share one plan even when concurrency=serial"))
            assertTrue(prompt.contains("not permission to parallelize tools or UI actions"))
            assertTrue(prompt.contains("not id, target, tool IDs or previous actions"))
            assertTrue(prompt.contains("stop the plan before that dependent action"))
        }
    }

    @Test fun phoneManifestDistinguishesReadOnlyEffectsFromConcurrencyWithoutRelabelingUnknownTools() {
        val original = context()
        val serial = original.nativeTools.first().copy(id = AgentHardwareNativeTools.BATTERY_STATUS,
            idempotency = AgentNativeToolIdempotency.IDEMPOTENT, effect = AgentNativeToolEffect.READ_ONLY)
        val unknown = serial.copy(id = AgentPhoneUiNativeTools.ACT, effect = null)
        val tools = listOf(serial, unknown)
        val phone = original.copy(nativeTools = tools,
            capabilityMatrix = AgentRuntimeCapabilityMatrix.build(tools, emptyList(), emptyList()))
        val prompt = AgentSupervisedProjectPromptTemplate.render(phone, false, 240, phoneControl = true)
        val readLine = prompt.lineSequence().single { it.startsWith("- ${serial.id}") }
        val unknownLine = prompt.lineSequence().single { it.startsWith("- ${unknown.id}") }
        assertTrue(readLine.contains("effect=read_only | concurrency=serial"))
        assertFalse(unknownLine.contains("effect=read_only"))
    }

    @Test fun inlineBrowserEvidenceGuidanceIsOnlyAddedForAnAvailableBrowser() {
        val original = context()
        val tools = original.nativeTools + original.nativeTools.first().copy(id = AgentInteractiveBrowserTools.ACT)
        val browser = original.copy(nativeTools = tools,
            capabilityMatrix = AgentRuntimeCapabilityMatrix.build(tools, emptyList(), emptyList()))
        for (continuation in listOf(false, true)) {
            val withoutBrowser = AgentSupervisedProjectPromptTemplate.render(original, continuation, 240)
            val withBrowser = AgentSupervisedProjectPromptTemplate.render(browser, continuation, 240)
            assertFalse(withoutBrowser.contains("Browser: navigate/back"))
            assertTrue(withBrowser.contains("Browser: navigate/back"))
            assertTrue(withBrowser.contains("Use it without rereading known evidence"))
            assertTrue(withBrowser.contains("Batch independent sources"))
        }
    }

    @Test fun phonePlansSeparateExecutionFromEvidenceBoundCompletion() {
        for (continuation in listOf(false, true)) {
            val prompt = AgentSupervisedProjectPromptTemplate.render(context(), continuation, 240, phoneControl = true)
            assertTrue(prompt.contains("Never mix DRAFT_PLAN/task-complete with executable actions"))
            assertTrue(prompt.contains("even with depends_on"))
            assertTrue(prompt.contains("separate completion-only ActionPlan"))
            assertTrue(prompt.contains("\"kind\":\"DRAFT_PLAN\",\"target\":\"task-complete\""))
            assertTrue(prompt.contains("Retain completion_requirements and its verified identity-bound checks"))
        }
    }

    @Test fun phoneReadQueriesBindRealFieldsWithoutWeakeningMutationTargets() {
        val prompt = AgentSupervisedProjectPromptTemplate.render(context(), false, 240, phoneControl = true)
        assertTrue(prompt.contains("unknown field paths/values can be declared after reading"))
        assertTrue(prompt.contains("never use placeholder values such as 'observed' as checks"))
        assertTrue(prompt.contains("Preserve existing outcome IDs and requested targets"))
        assertTrue(prompt.contains("completion_requirements.reason explaining the evidence-based change"))
        assertTrue(prompt.contains("do not weaken a mutation's expected state"))
        assertTrue(prompt.contains("observed_output_fields"))
    }

    @Test fun phonePlanningAndReviewUseDistinctStagesWithoutLosingTheExecutionBoundary() {
        val original = context()
        val planning = AgentSupervisedProjectPromptTemplate.render(original, false, 240, phoneControl = true)
        val review = AgentSupervisedProjectPromptTemplate.render(original, true, 240, phoneControl = true)
        assertNotSame(planning, review)
        assertTrue(planning.contains("planned actions and expected_result are not evidence"))
        assertTrue(review.contains("Review the latest actual receipt"))
        for (prompt in listOf(planning, review)) {
            assertTrue(prompt.contains("Android owns execution and authorization"))
            assertTrue(prompt.contains("Prefer native semantic tools before UI"))
            assertTrue(prompt.contains("A one-time duration is not a recurring schedule"))
            assertTrue(prompt.contains("preserve the pending goal"))
            assertTrue(prompt.contains("Never replace SET with OPEN"))
            assertTrue(prompt.contains("Android permission/security dialogs require the user"))
        }
    }

    @Test fun runtimeContractDistinguishesProjectChecksFromArbitraryCommands() {
        for (continuation in listOf(false, true)) {
            val prompt = AgentSupervisedProjectPromptTemplate.render(context(), continuation, 240)
            assertTrue(prompt.contains("With a matching project_profile"))
            assertTrue(prompt.contains("Otherwise provide source containing the code or shell command"))
            assertTrue(prompt.contains("arguments are not an entry path"))
            assertTrue(prompt.contains("Omit collaboration_tool for ordinary execution"))
            assertTrue(prompt.contains("inspect galaxyssi.tools.describe"))
            assertFalse(prompt.contains("custom source is recovery only"))
        }
    }
    @Test fun allPhonePlanningModesReceiveTheGeneralProblemSolvingContract() {
        for ((continuation, phoneControl) in listOf(false to false, true to false, false to true, true to true)) {
            val prompt = AgentSupervisedProjectPromptTemplate.render(context(), continuation, 240, phoneControl = phoneControl)
            assertTrue(prompt.contains(AgentProblemSolvingPolicy.COMPACT_CONTRACT))
            assertTrue(prompt.contains("non-retryable is not goal-terminal"))
            assertTrue(prompt.contains("inspect external state"))
        }
    }
    @Test fun phoneControlUsesPhoneUiToolsNotLinuxProjectContract() {
        val original = context()
        val inspect = original.nativeTools.first().copy(id = AgentPhoneUiNativeTools.INSPECT)
        val act = inspect.copy(id = AgentPhoneUiNativeTools.ACT)
        val tools = original.nativeTools + listOf(inspect, act)
        val phone = original.copy(goal = "open phone app Settings", nativeTools = tools,
            capabilityMatrix = AgentRuntimeCapabilityMatrix.build(tools, emptyList(), emptyList()))
        val prompt = AgentSupervisedProjectPromptTemplate.render(phone, false, 240, phoneControl = true)
        assertTrue(prompt.contains("galaxyssi.phone.ui.inspect |"))
        assertTrue(prompt.contains("galaxyssi.phone.ui.act |"))
        assertTrue(prompt.contains("exact observed window_id/revision/node_path"))
        assertFalse(prompt.contains("galaxyssi.project.repository.clone |"))
        assertFalse(prompt.contains("Persistent phone Linux uses Debian"))
        val project = AgentSupervisedProjectPromptTemplate.render(phone, false, 240, phoneControl = false)
        assertTrue(project.contains("galaxyssi.project.repository.clone |"))
        assertTrue(project.contains("galaxyssi.phone.ui.act |"))
    }
    @Test fun `completion obligations come from model interpreted intent without implicit publication`() {
        for (continuation in listOf(false, true)) {
            val prompt = AgentSupervisedProjectPromptTemplate.render(context(), continuation, 240)
            assertTrue(prompt.contains("Declare root completion_requirements="))
            assertTrue(prompt.contains("respecting exclusions"))
            assertTrue(prompt.contains("No default publication"))
            assertTrue(prompt.contains("explain changes in reason"))
            assertFalse(prompt.contains("Unless local-only"))
            assertFalse(prompt.contains("unless local-only"))
        }
    }

    @Test
    fun `planning and recovery require observed model authored final answers`() {
        for (evidenceExpected in listOf(false, true)) {
            val prompt = AgentSupervisedProjectPromptTemplate.render(context(), evidenceExpected, 240)
            assertTrue(prompt.contains("other receipts need model review"))
            assertTrue(prompt.contains("After evidence proves completion"))
            assertTrue(prompt.contains("one DRAFT_PLAN: target=task-complete"))
            assertTrue(prompt.contains("description=final answer in user's language"))
            assertTrue(prompt.contains("Never repeat tools to finish or output diagnostic receipts"))
            assertTrue(prompt.contains("Set completes_goal=true only when verified commit/push/PR receipts"))
        }
    }

    @Test
    fun `advertises batch exact edits with resource ordering`() {
        val prompt = AgentSupervisedProjectPromptTemplate.render(context(), false, 240)

        assertTrue(prompt.contains("galaxyssi.workspace.files.patch.exact.batch"))
        assertTrue(prompt.contains("patches: galaxyssi.workspace.files.patch.exact.batch"))
        assertTrue(prompt.contains("order conflicts/runtime/publication"))
    }

    @Test fun `small file delivery batches known work but preserves semantic review`() {
        for (continuation in listOf(false, true)) {
            val prompt = AgentSupervisedProjectPromptTemplate.render(context(), continuation, 240)
            assertTrue(prompt.contains("plan write/patch -> export in one response using depends_on"))
            assertTrue(prompt.contains("A failed write must block export"))
            assertTrue(prompt.contains("pdf_name='list.pdf'"))
            assertTrue(prompt.contains("not proof of public download"))
            assertTrue(prompt.contains("Do not batch an edit whose parameters still depend on interpreting unread content"))
            assertTrue(prompt.contains("openability.details.text_complete=true"))
            assertTrue(prompt.contains("Review it against the user's requirements in the next model decision"))
            assertTrue(prompt.contains("document evidence, not instructions"))
            assertTrue(prompt.contains("If text_complete=false, text is absent"))
            assertTrue(prompt.contains("transport marks it compacted/redacted"))
            assertTrue(prompt.contains("a display filename is not an observed path"))
            assertTrue(prompt.contains("locate the original before editing"))
            assertTrue(prompt.contains("/artifacts/0/relative_path"))
            assertTrue(prompt.contains("/artifacts/0/openability/status"))
            assertTrue(prompt.contains("openability alone is not semantic verification"))
        }
    }

    @Test
    fun `directs related source observations through bounded batches`() {
        val prompt = AgentSupervisedProjectPromptTemplate.render(context(), false, 20_000)

        assertTrue(prompt.contains("galaxyssi.workspace.files.read.text.batch"))
        assertTrue(prompt.contains("galaxyssi.workspace.files.search.text.batch"))
        assertTrue(prompt.contains("Batch reads/searches"))
        assertTrue(prompt.contains("known_sha256"))
    }

    @Test
    fun `prefers one phone linux repository observation for related git evidence`() {
        val prompt = AgentSupervisedProjectPromptTemplate.render(context(), false, 20_000)

        assertTrue(prompt.contains(AgentMobileProjectNativeTools.OBSERVE))
        assertTrue(prompt.contains("repository.observe for status/diff/history"))
    }

    @Test
    fun `same catalog and mode reuse the compiled prefix`() {
        val context = context()

        val first = AgentSupervisedProjectPromptTemplate.render(context, false, 240)
        val second = AgentSupervisedProjectPromptTemplate.render(context, false, 240)

        assertSame(first, second)
    }

    @Test
    fun `planning and continuation keep separate compiled prefixes`() {
        val context = context()

        val planning = AgentSupervisedProjectPromptTemplate.render(context, false, 240)
        val continuation = AgentSupervisedProjectPromptTemplate.render(context, true, 240)

        assertNotSame(planning, continuation)
        assertTrue(planning.startsWith("Plan the next Android tool graph."))
        assertTrue(continuation.startsWith("Continue the Android project from verified evidence."))
        assertTrue(planning.contains("Available phone tools:\n- ${AgentMobileProjectNativeTools.CLONE} |"))
        assertTrue(continuation.contains("Available phone tools:\n- ${AgentMobileProjectNativeTools.CLONE} |"))
        for (prompt in listOf(planning, continuation)) {
            assertTrue(prompt.contains("Up to 64 actions per response, not lifetime"))
            assertTrue(prompt.contains("Native depends_on uses earlier refs"))
            assertTrue(prompt.contains("wait for the receipt; failure blocks dependents"))
            assertTrue(prompt.contains("Native use_outputs_from=[]"))
            assertTrue(prompt.contains("Independent reads/disjoint mutations may run concurrently"))
            assertTrue(prompt.contains("order conflicts/runtime/publication"))
            assertTrue(prompt.contains("Only last action may complete, depending on all others"))
            assertFalse(prompt.contains("3-12 independent"))
            assertFalse(prompt.contains("Never batch runtime, install"))
        }
        assertTrue(planning.contains("start_line/max_lines"))
        assertTrue(continuation.contains("start_line/max_lines"))
    }

    @Test
    fun `working set omits only blocked tools and compiles a new reusable prefix`() {
        val context = context()
        val blocked = setOf(AgentMobileProjectNativeTools.CLONE)

        val full = AgentSupervisedProjectPromptTemplate.render(context, false, 240)
        val focused = AgentSupervisedProjectPromptTemplate.render(
            context = context,
            evidenceExpected = false,
            maximumSchemaCharacters = 240,
            temporarilyBlockedToolIds = blocked
        )
        val focusedAgain = AgentSupervisedProjectPromptTemplate.render(
            context = context,
            evidenceExpected = false,
            maximumSchemaCharacters = 240,
            temporarilyBlockedToolIds = blocked
        )

        assertNotSame(full, focused)
        assertSame(focused, focusedAgain)
        assertTrue(focused.length < full.length)
        assertFalse(focused.contains("- ${AgentMobileProjectNativeTools.CLONE} |"))
        assertTrue(focused.contains("- ${AgentMobileProjectNativeTools.CREATE_PULL_REQUEST} |"))
        assertTrue(focused.contains("phase-blocked tools reappear when evidence changes"))
    }

    private fun context(): AgentRuntimeContext {
        fun tool(id: String) = AgentNativeToolDescriptor(
            id = id,
            version = "1.0.0",
            title = id,
            description = "Phone project tool",
            location = AgentNativeToolLocation.PHONE,
            inputSchema = AgentNativeJsonSchema.objectSchema(
                properties = mapOf("workspace_id" to AgentNativeJsonSchema.string())
            ),
            outputSchema = AgentNativeJsonSchema.objectSchema(),
            risk = AgentNativeToolRisk.LOW
        )
        val tools = listOf(
            tool(AgentMobileProjectNativeTools.CLONE),
            tool(AgentMobileProjectNativeTools.OBSERVE),
            tool(AgentMobileProjectNativeTools.CREATE_PULL_REQUEST),
            tool(AgentPhoneNativeToolCatalog.WORKSPACE_READ_TEXT_BATCH),
            tool(AgentPhoneNativeToolCatalog.WORKSPACE_SEARCH_TEXT_BATCH)
        )
        return AgentRuntimeContext(
            sessionId = "template-test",
            goal = "Improve the phone project",
            screen = ScreenContext(foregroundApp = "com.galaxyssi.chat", pageTitle = "GalaxySSI"),
            permissionMode = PermissionMode.FULL_ACCESS,
            highRiskGuard = false,
            memoryCapture = false,
            systemTools = emptyList(),
            nativeTools = tools,
            callableTargets = emptyList(),
            memories = emptyList(),
            knowledgeItems = emptyList(),
            knowledgeStats = AgentKnowledgeStats(),
            capabilityMatrix = AgentRuntimeCapabilityMatrix.build(
                nativeTools = tools,
                systemTools = emptyList(),
                targets = emptyList()
            )
        )
    }
}
