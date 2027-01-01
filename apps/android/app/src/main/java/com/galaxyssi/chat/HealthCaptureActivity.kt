package com.galaxyssi.chat

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.CheckBox
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import java.util.UUID
import java.util.concurrent.Executors

internal enum class HealthCaptureEntry { CAMERA, FILE }

internal fun healthCaptureIntent(context: Context, names: HealthOverviewDatabases, entry: HealthCaptureEntry) =
    Intent(context, HealthCaptureActivity::class.java).putHealthNavigationFixture(names).putExtra("health_capture_entry", entry.name)

/** Collects originals and coordinates local review or confirmed model imports. */
class HealthCaptureActivity : Activity() {
    private val ui by lazy { HealthCenterViews(this) }
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val names by lazy {
        val fixture = intent.getStringExtra("health_review_test_id").orEmpty().takeIf { BuildConfig.DEBUG && HealthProfilePolicy.uuid(it) }
        if (fixture != null) HealthOverviewDatabases(fixture) else intent.healthNavigationDatabases()
    }
    private val originals by lazy { HealthOriginalStore(applicationContext, names.originals, names.originalRoot(applicationContext)) }
    private val pdfPasswords by lazy { HealthPdfPasswordUi(this) }
    private val visionUi by lazy { HealthReportVisionUi(this, names, ::showReportProgress) { id ->
        if (route == "file_batch" && batchRunning == id) {
            batchRunning = ""; batchStage = null; generation++; refresh()
        }
        reportProgress = null
        if (route == "report_import" && selectedId == id) { generation++; refresh() }
    } }
    private var reportProgress: HealthReportImportScreen? = null
    private var legacyReportStarted = ""
    private val reportView by lazy { HealthReportImportView(this, ui) }
    private lateinit var body: LinearLayout
    private lateinit var title: TextView
    private lateinit var healthFunctions: View
    private var route = "capture"
    private var selectedId = ""
    private var page = 1
    private var candidateOffset = 0
    private var mode = "report"
    private var originalOnly = false; private var pickOnStart = false
    private var retentionRequest: Any? = null
    private var retentionOverride: Boolean? = null
    private var pendingPickRetention: Boolean? = null
    private var pickerApproval: HealthReportPickerApproval? = null
    private var selectedApproval: HealthReportPickerApproval? = null
    private var batchIds = emptyList<String>()
    private var batchRunning = ""
    private var batchStage: HealthReportImportScreen? = null
    private val batchFailures = mutableMapOf<String, Int>()
    private val batchSourceFailures = mutableSetOf<String>()
    private val promptedReportGroups = mutableSetOf<String>()
    private val failedReportConfirmations = mutableSetOf<List<String>>()
    private var confirmingReports = false
    private var batchRefreshQueued = false
    private val refreshBatch = Runnable { batchRefreshQueued = false; refresh() }
    private var choosingDocument = false
    private var directPickerRequested = false
    private var quickReportId = ""
    private var firstEntry: HealthCaptureEntry? = null
    private var active = false
    private var generation = 0
    private var querying = false
    private var dirty = false
    private var pendingCamera = ""
    private var pendingOriginalSave: HealthOriginalSaveScope? = null
    private var originalSaveDialog: AlertDialog? = null
    private var savingOriginal = false
    private var preview: android.app.Dialog? = null
    internal val skydivePreview get() = preview?.takeIf { it.isShowing }
    private var sourceView: HealthReviewSourceView? = null
    private var sourceBitmap: Bitmap? = null
    private var sourceDialog: HealthReviewSourceDialog? = null
    private var sourceEvidence: HealthEvidence? = null
    private var selectedCandidate = ""
    private val reviewSelection = linkedMapOf<String, HealthOcrReviewSelection>()
    private var reviewSelectionJob = ""
    private var savingReview = false
    private var rawDialog: AlertDialog? = null
    private var actionDialog: AlertDialog? = null
    private var originalRemovalDialog: AlertDialog? = null
    private var originalRemovalBusy = false
    private var originalRemovalRequest = 0
    private val jobPages = arrayListOf<Pair<Long, String>>()
    private val recordPages = arrayListOf<HealthPageCursor>()
    private var renderedKey = ""
    private val taskViews = linkedMapOf<String, HealthImportTaskView>()
    private var nextReviewPage: TextView? = null
    private var availableReviewPages = 0
    private val stack = ArrayDeque<Triple<String, String, Int>>()
    private val observer = object : ContentObserver(main) {
        override fun onChange(selfChange: Boolean) { refresh() }
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            if (uri?.pathSegments?.getOrNull(1)?.let { it !in listOf("jobs", "originals", "capture", "observations") } == true) return
            if (route == "file_batch") {
                if (!batchRefreshQueued) { batchRefreshQueued = true; main.postDelayed(refreshBatch, 100) }
            } else if (uri?.lastPathSegment != "jobs" || route in listOf("capture", "review", "report_import", "direct_file")) refresh()
        }
    }
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.statusBarColor = getColor(R.color.page_bg); window.navigationBarColor = getColor(R.color.page_bg)
        if (android.os.Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(false)
        route = state?.getString("route") ?: intent.getStringExtra("route") ?: "capture"
        selectedId = state?.getString("selected") ?: intent.getStringExtra("original").orEmpty()
        if (state == null && selectedId.isNotBlank()) route = "original"
        if (state == null && !intent.getStringExtra("health_job").isNullOrBlank()) {
            selectedId = intent.getStringExtra("health_job").orEmpty()
            require(runCatching { UUID.fromString(selectedId).toString() == selectedId }.getOrDefault(false)); route = "review"
        }
        page = state?.getInt("page", 1) ?: 1
        batchIds = state?.getStringArrayList("file_batch").orEmpty().filter(HealthProfilePolicy::uuid)
        batchSourceFailures.addAll(state?.getStringArrayList("batch_source_failures").orEmpty().filter { it in batchIds })
        promptedReportGroups.addAll(state?.getStringArrayList("report_prompts").orEmpty())
        candidateOffset = state?.getInt("candidate_offset", 0) ?: 0
        selectedCandidate = state?.getString("selected_candidate").orEmpty()
        reviewSelectionJob = state?.getString("review_selection_job").orEmpty()
        state?.getStringArrayList("review_selection")?.take(HEALTH_OCR_REVIEW_SELECTION_LIMIT)
            ?.mapNotNull(HealthOcrReviewSelection::decode)?.forEach { reviewSelection[it.key] = it }
        mode = state?.getString("mode") ?: "report"
        originalOnly = state?.getBoolean("original_only") ?: intent.getBooleanExtra("health_original_only", false)
        retentionOverride = if (state == null) intent.getBooleanExtra(HEALTH_KEEP_ORIGINAL, false)
            .takeIf { intent.hasExtra(HEALTH_KEEP_ORIGINAL) }
        else state.takeIf { it.containsKey("retention_override") }?.getBoolean("retention_override")
        pendingPickRetention = state?.takeIf { it.containsKey("pick_retention") }?.getBoolean("pick_retention")
        choosingDocument = state?.getBoolean("choosing_document") == true
        pickOnStart = state == null && intent.getBooleanExtra("health_pick_files", false)
        if (state == null) firstEntry = HealthCaptureEntry.entries.firstOrNull { it.name == intent.getStringExtra("health_capture_entry") }
        if (firstEntry == HealthCaptureEntry.FILE) route = "direct_file"
        pendingCamera = state?.getString("camera") ?: getSharedPreferences("health_capture_pending", MODE_PRIVATE).getString("token", "").orEmpty()
        pendingOriginalSave = state?.getStringArrayList("original_save")
            ?.takeIf { it.size == 2 && it.all(HealthProfilePolicy::uuid) }
            ?.let { HealthOriginalSaveScope(it[0], it[1]) }
        fun restore(key: String) = state?.getStringArrayList(key).orEmpty().mapNotNull { value ->
            val parts = value.split('|'); val time = parts.firstOrNull()?.toLongOrNull()
            if (parts.size == 2 && time != null && runCatching { UUID.fromString(parts[1]) }.isSuccess) time to parts[1] else null
        }
        jobPages.addAll(restore("job_pages"))
        recordPages.addAll(restore("record_pages").map { HealthPageCursor(it.first, it.second) })
        state?.getStringArrayList("stack")?.forEach { value ->
            val parts = value.split('|'); if (parts.size == 3) stack.addLast(Triple(parts[0], parts[1], parts[2].toInt()))
        }
        val root = ui.column().apply { setBackgroundColor(getColor(R.color.page_bg)) }
        root.addView(ui.line().apply {
            addView(ui.icon(R.drawable.ic_navigation_back, R.string.health_back) { back() })
            title = ui.text("", 19f, bold = true).apply { gravity = Gravity.CENTER }
            addView(title, LinearLayout.LayoutParams(0, -2, 1f))
            healthFunctions = ui.icon(R.drawable.ic_health_grid, R.string.health_functions) {
                startActivity(Intent(this@HealthCaptureActivity, HealthCenterActivity::class.java).putExtra("health_functions", true))
            }
            addView(healthFunctions)
        }, LinearLayout.LayoutParams(-1, ui.dp(56)))
        body = ui.column(); root.addView(body, LinearLayout.LayoutParams(-1, 0, 1f)); setContentView(root)
    }
    override fun onStart() {
        super.onStart(); active = true
        contentResolver.registerContentObserver(HealthOriginalStore.changesUri(this), true, observer)
        worker.execute { runCatching { HealthProtectedPdfImport.recoverInterrupted(originals) } }
        refresh()
        val entry = firstEntry
        firstEntry = null
        when (entry) {
            HealthCaptureEntry.CAMERA -> camera()
            HealthCaptureEntry.FILE -> Unit
            null -> if (pickOnStart) { pickOnStart = false; choose() }
        }
    }
    override fun onResume() {
        super.onResume()
        if (route == "direct_file" && selectedId.isEmpty() && !choosingDocument && !directPickerRequested && !isFinishing)
            chooseDirectFile()
    }
    override fun onPause() {
        visionUi.clear()
        reportProgress = null
        batchRunning = ""; batchStage = null
        confirmingReports = false
        legacyReportStarted = ""
        quickReportId = ""
        if (!choosingDocument) {
            directPickerRequested = false
            selectedApproval = null
            pickerApproval = null
        }
        originalRemovalRequest++
        originalRemovalDialog?.dismiss(); originalRemovalDialog = null
        originalSaveDialog?.dismiss(); originalSaveDialog = null
        super.onPause()
    }
    override fun onStop() {
        active = false; generation++; contentResolver.unregisterContentObserver(observer)
        main.removeCallbacks(refreshBatch)
        batchRefreshQueued = false
        retentionRequest = null
        pdfPasswords.cancel()
        preview?.dismiss(); preview = null; rawDialog?.dismiss(); rawDialog = null; actionDialog?.dismiss(); actionDialog = null
        clearReviewSource()
        taskViews.clear(); renderedKey = ""; nextReviewPage = null; body.removeAllViews()
        super.onStop()
    }
    override fun onDestroy() { visionUi.destroy(); worker.execute { originals.close() }; worker.shutdown(); super.onDestroy() }
    override fun onSaveInstanceState(out: Bundle) {
        out.putString("route", route); out.putString("selected", selectedId); out.putInt("page", page); out.putString("mode", mode)
        out.putInt("candidate_offset", candidateOffset)
        if (batchIds.isNotEmpty()) out.putStringArrayList("file_batch", ArrayList(batchIds))
        if (batchSourceFailures.isNotEmpty()) out.putStringArrayList("batch_source_failures", ArrayList(batchSourceFailures))
        if (promptedReportGroups.isNotEmpty()) out.putStringArrayList("report_prompts", ArrayList(promptedReportGroups))
        out.putString("selected_candidate", selectedCandidate)
        out.putString("review_selection_job", reviewSelectionJob)
        out.putStringArrayList("review_selection", ArrayList(reviewSelection.values.map { it.encode() }))
        out.putBoolean("original_only", originalOnly)
        retentionOverride?.let { out.putBoolean("retention_override", it) }
        pendingPickRetention?.let { out.putBoolean("pick_retention", it) }
        out.putBoolean("choosing_document", choosingDocument)
        out.putString("camera", pendingCamera)
        pendingOriginalSave?.let { out.putStringArrayList("original_save", arrayListOf(it.originalId, it.streamId)) }
        out.putStringArrayList("job_pages", ArrayList(jobPages.map { "${it.first}|${it.second}" }))
        out.putStringArrayList("record_pages", ArrayList(recordPages.map { "${it.measuredAt}|${it.id}" }))
        out.putStringArrayList("stack", ArrayList(stack.map { "${it.first}|${it.second}|${it.third}" }))
        super.onSaveInstanceState(out)
    }
    @Deprecated("Native activity back callback") override fun onBackPressed() = back()
    private fun back() {
        if (savingReview || confirmingReports) return
        if (route == "report_import") { visionUi.clear(); reportProgress = null; legacyReportStarted = "" }
        if (stack.isEmpty()) { finish(); return }
        val previous = stack.removeLast(); route = previous.first; selectedId = previous.second; page = previous.third
        generation++; refresh()
    }
    private fun open(next: String, id: String = "", number: Int = 1) {
        if (savingReview) return
        if (next == "library") { startActivity(Intent(this, HealthOriginalLibraryActivity::class.java)); return }
        if (next == "original" && selectedId != id) recordPages.clear()
        stack.addLast(Triple(route, selectedId, page)); route = next; selectedId = id; page = number; candidateOffset = 0
        generation++; refresh()
    }
    private fun content(): LinearLayout {
        clearReviewSource()
        body.removeAllViews()
        val content = ui.column().apply { setPadding(ui.dp(16), ui.dp(16), ui.dp(16), ui.dp(24)) }
        body.addView(ScrollView(this).apply { addView(content) }, LinearLayout.LayoutParams(-1, 0, 1f))
        return content
    }
    private fun showReportProgress(status: HealthReportImportScreen) {
        if (!active) return
        if (route == "file_batch" && batchRunning == status.id) {
            batchStage = status
            status.failure?.let {
                batchFailures[status.id] = it
                batchRunning = ""; batchStage = null; generation++
            }
            refresh()
            return
        }
        reportProgress = status
        if (route != "report_import" || selectedId != status.id) {
            if (route != "review" || selectedId != status.id) stack.addLast(Triple(route, selectedId, page))
            route = "report_import"; selectedId = status.id; page = 1; generation++
        }
        title.text = getString(R.string.health_report_import_title)
        healthFunctions.visibility = View.INVISIBLE
        reportView.progress(content(), status) {
            if (status.legacy) visionUi.finishImport(status.id, status.name) else visionUi.show(status.id)
        }
    }
    private fun refresh() {
        if (!active) return
        if (route == "library") { route = "capture"; startActivity(Intent(this, HealthOriginalLibraryActivity::class.java)); return }
        if (querying) { dirty = true; return }
        querying = true
        val token = generation
        val currentRoute = route; val id = selectedId; val number = page; val offset = candidateOffset
        val picks = batchIds
        val quickId = quickReportId
        val cameraToken = pendingCamera
        val taskCursor = jobPages.lastOrNull(); val recordCursor = recordPages.lastOrNull()
        worker.execute {
            val result = runCatching {
                when (currentRoute) {
                    "direct_file" -> CaptureSnapshot(job = id.takeIf(String::isNotBlank)?.let(originals::job))
                    "file_batch" -> {
                        val jobs = picks.mapNotNull(originals::job)
                        CaptureSnapshot(jobs = jobs, confirmations = jobs.filter { it.modelRecognized }.mapNotNull { job ->
                            val page = originals.page(job.id, 1) ?: return@mapNotNull null
                            val source = originals.original(job.originalId) ?: return@mapNotNull null
                            val receipt = page.visionImport ?: return@mapNotNull null
                            val vision = page.vision ?: return@mapNotNull null
                            ReportConfirmation(job.id, receipt, vision.supplementScope(job, source, receipt,
                                java.time.ZoneId.systemDefault(), System.currentTimeMillis()),
                                vision.rows.takeIf { receipt.pendingConfirmation }.orEmpty())
                        })
                    }
                    "original" -> {
                        val original = originals.original(id)
                        val records = HealthRecordStore(applicationContext, names.records).use { it.originalPage(id, after = recordCursor) }
                        CaptureSnapshot(original = original, available = original?.let(originals::present) == true,
                            saved = records.records, recordsNext = records.next)
                    }
                    "review", "report_import" -> {
                        val job = originals.job(id)
                        val original = job?.originalId?.takeIf(String::isNotBlank)?.let(originals::original)
                        val scanned = if (job == null || job.protectedReviewPending()) null else originals.page(id, number)
                        if (currentRoute == "report_import" || job?.modelFirst == true || scanned?.vision != null) {
                            val outcome = scanned?.visionImport
                            val saved = if (outcome == null) emptyList() else HealthRecordStore(applicationContext, names.records).use {
                                outcome.recordIds.mapNotNull(it::record)
                            }
                            val deferred = if (outcome == null || job == null) emptyList() else
                                scanned?.vision?.deferredRows(outcome, job, original).orEmpty()
                            val scope = if (job == null || original == null || outcome == null) null else scanned.vision
                                ?.supplementScope(job, original, outcome, java.time.ZoneId.systemDefault(), System.currentTimeMillis())
                            CaptureSnapshot(job = job, original = original, page = scanned, saved = saved, deferred = deferred,
                                confirmations = if (job != null && outcome != null && scope != null)
                                    listOf(ReportConfirmation(job.id, outcome, scope, scanned?.vision?.rows.orEmpty())) else emptyList())
                        } else {
                            val zone = java.time.ZoneId.systemDefault()
                            val suggestions = if (job == null || original == null || scanned == null) emptyList()
                                else HealthOcrCandidates.suggest(job, original, scanned)
                            val visible = suggestions.drop(offset).take(HEALTH_OCR_REVIEW_PAGE_SIZE)
                            val review = HealthRecordStore(applicationContext, names.records).use { it.prepareOcrReviewPage(visible) }
                            CaptureSnapshot(job = job, original = original, available = original?.let(originals::present) == true,
                                page = scanned, review = review, hasMore = suggestions.size > offset + visible.size,
                                sourceContext = scanned?.let { HealthOcrSourceContext.inspect(it, zone) })
                        }
                    }
                    else -> {
                        val jobs = originals.jobs(taskCursor)
                        val structured = jobs.filter { it.state == HealthImportState.TABLE_REVIEW }
                        val batches = if (structured.isEmpty()) emptyMap() else HealthTableStore(applicationContext).use { tables ->
                            structured.mapNotNull { job -> tables.batch(job.id)?.let { job.id to it } }.toMap()
                        }
                        CaptureSnapshot(jobs = jobs, tableJobs = batches, pendingPhoto = cameraToken.isNotBlank() && HealthCaptureFiles.file(applicationContext, cameraToken).let { it.isFile && it.length() > 0 },
                            quickReport = quickId.takeIf(String::isNotBlank)?.let(originals::job))
                    }
                }
            }
            main.post {
                querying = false
                if (active && token == generation && !isDestroyed) result.fold({ render(currentRoute, it) }, { showFailure("storage") })
                if (active && (dirty || token != generation)) { dirty = false; refresh() }
            }
        }
    }
    private fun render(screen: String, data: CaptureSnapshot) {
        healthFunctions.visibility = View.VISIBLE
        if (screen == "file_batch") {
            renderFileBatch(data.jobs, data.confirmations)
            return
        }
        if (screen == "direct_file") {
            renderDirectFile(data.job)
            return
        }
        if (screen == "report_import" || screen == "review" && (data.job?.modelFirst == true || data.page?.vision != null)) {
            renderReportImport(data)
            return
        }
        if (screen == "review" && data.job?.state == HealthImportState.TABLE_REVIEW) {
            startActivity(Intent(this, HealthTableActivity::class.java).putExtra("health_table", data.job.id).putHealthNavigationFixture(names)); back(); return
        }
        data.quickReport?.takeIf { it.id == quickReportId }?.let { pending ->
            if (HealthReportVisionReader.eligible(pending)) {
                quickReportId = ""; visionUi.show(pending.id)
            } else if (pending.state in setOf(HealthImportState.FAILED, HealthImportState.ORIGINAL_ONLY,
                    HealthImportState.TABLE_REVIEW, HealthImportState.CANCELLED, HealthImportState.REVIEW)) quickReportId = ""
        }
        val key = when (screen) {
            "capture" -> "capture|$mode|${data.pendingPhoto}|${data.jobs.joinToString { it.id }}"
            "review" -> "review|$selectedId|$page|$candidateOffset|${data.job?.state}|${data.job?.error}|${data.page?.page}|${data.available}|${data.sourceContext.hashCode()}|" +
                data.review.joinToString { row -> row.saved?.let { "${it.id}:${it.revision}:${row.linked}" } ?:
                    "${row.version}:${row.link?.id}:${row.link?.revision}" }
            else -> ""
        }
        if (key.isNotBlank() && key == renderedKey && body.childCount > 0) {
            if (screen == "capture") data.jobs.forEach { taskViews[it.id]?.bind(it, jobState(it, data.tableJobs[it.id])) }
            else {
                availableReviewPages = data.job?.nextPage ?: 0
                nextReviewPage?.visibility = if (page < availableReviewPages) View.VISIBLE else View.GONE
            }
            return
        }
        val previousScroll = if (renderedKey.substringBefore('|') == screen) (body.getChildAt(0) as? ScrollView)?.scrollY ?: 0 else 0
        renderedKey = key; taskViews.clear(); nextReviewPage = null
        title.text = getString(when (screen) {
            "library" -> R.string.health_original_library
            "original" -> R.string.health_original_detail
            "review" -> R.string.health_review_title
            else -> R.string.health_import_tasks
        })
        val content = content()
        when (screen) {
            "original" -> renderOriginal(content, data.original, data.available, data.saved, data.recordsNext)
            "review" -> renderReview(content, data)
            else -> renderCapture(content, data.jobs, data.pendingPhoto, data.tableJobs)
        }
        if (previousScroll > 0) (body.getChildAt(0) as? ScrollView)?.let { scroll -> scroll.post { if (active) scroll.scrollTo(0, previousScroll) } }
    }
    private fun renderDirectFile(job: HealthImportJob?) {
        healthFunctions.visibility = View.INVISIBLE
        title.text = getString(R.string.health_choose_files)
        if (job == null) {
            if (body.childCount == 0) content().addView(ui.text(getString(R.string.health_loading), 14f, muted = true))
            return
        }
        val approval = selectedApproval
        if (job.modelFirst && job.state == HealthImportState.REVIEW && HealthReportVisionReader.eligible(job) && approval != null) {
            selectedApproval = null
            route = "report_import"; generation++
            visionUi.importSelected(job, approval)
            return
        }
        val routed = when (job.state) {
            HealthImportState.REVIEW -> if (job.modelFirst) "report_import" else "review"
            HealthImportState.TABLE_REVIEW -> "review"
            HealthImportState.ORIGINAL_ONLY -> "original"
            else -> null
        }
        if (routed != null) {
            if (job.state == HealthImportState.TABLE_REVIEW) {
                startActivity(Intent(this, HealthTableActivity::class.java).putExtra("health_table", job.id).putHealthNavigationFixture(names))
                finish()
                return
            }
            route = routed; selectedId = if (routed == "original") job.originalId else job.id
            selectedApproval = null
            generation++; refresh()
            return
        }
        content().apply {
            addView(ui.text(job.name.ifBlank { getString(R.string.health_import_preparing) }, 18f, bold = true))
            ui.add(this, ui.text(jobState(job), 14f, muted = true), 8)
            if (job.needsPdfPassword()) ui.add(this, ui.command(R.string.health_pdf_unlock) { retry(job) }, 12)
            else if (job.state in setOf(HealthImportState.FAILED, HealthImportState.CANCELLED)) {
                ui.add(this, ui.command(R.string.common_retry) {
                    selectedId = ""; selectedApproval = null; chooseDirectFile()
                }, 12)
            }
        }
    }
    private fun confirmReports(key: String, reports: List<ReportConfirmation>, force: Boolean = false) {
        if (reports.isEmpty() || confirmingReports) return
        val scope = reports.fold(HealthReportSupplementScope()) { combined, report -> combined + report.scope }
        val ids = reports.map { it.id }
        if (!force && (scope.needed && key in promptedReportGroups || ids in failedReportConfirmations)) return
        if (scope.needed) promptedReportGroups += key
        confirmingReports = true
        visionUi.completeReports(ids, scope) { success ->
            confirmingReports = false
            if (!success) failedReportConfirmations += ids else failedReportConfirmations -= ids
            generation++; refresh()
        }
    }
    private fun showRecognizedFields(content: LinearLayout, rows: List<HealthVisionRow>) {
        rows.forEach { row ->
            val value = row.metric.fields.mapNotNull(row.values::get).joinToString(" / ")
            ui.add(content, ui.text("${getString(row.metric.titleResource())}: ${listOf(value, row.unit).filter(String::isNotBlank).joinToString(" ")}",
                13f, muted = true), 2)
        }
    }
    private fun renderFileBatch(jobs: List<HealthImportJob>, reports: List<ReportConfirmation>) {
        healthFunctions.visibility = View.INVISIBLE
        title.text = getString(R.string.health_choose_files)
        val approval = selectedApproval
        if (batchRunning.isEmpty() && approval != null) {
            val next = jobs.firstOrNull { it.modelFirst && it.state == HealthImportState.REVIEW &&
                HealthReportVisionReader.eligible(it) && it.id !in batchFailures }
            if (next != null) {
                batchRunning = next.id
                visionUi.importSelected(next, approval, holdForBatch = true)
                return
            }
        }
        val byId = jobs.associateBy { it.id }
        fun done(id: String, job: HealthImportJob?): Boolean {
            if (id in batchFailures || id in batchSourceFailures) return true
            return when (job?.state) {
                HealthImportState.REVIEW -> !job.modelFirst || job.modelRecognized || approval == null
                HealthImportState.FAILED, HealthImportState.CANCELLED, HealthImportState.TABLE_REVIEW, HealthImportState.ORIGINAL_ONLY -> true
                else -> false
            }
        }
        val finished = batchIds.count { done(it, byId[it]) }
        val ready = finished == batchIds.size && batchRunning.isEmpty()
        val pending = reports.filter { it.receipt.pendingConfirmation || it.scope.needed }
        val key = "batch:${batchIds.firstOrNull().orEmpty()}"
        val byReport = reports.associateBy { it.id }
        val previous = (body.getChildAt(0) as? ScrollView)?.scrollY ?: 0
        content().apply {
            addView(ui.text(getString(R.string.health_report_batch_heading, finished, batchIds.size), 18f, bold = true)
                .apply { tag = "health-import-batch-count" })
            if (ready && pending.isNotEmpty()) ui.add(this, ui.command(R.string.health_report_confirm_title) {
                confirmReports(key, pending, force = true)
            }.apply { tag = "health-report-complete-batch" }, 10)
            batchIds.forEach { id ->
                val job = byId[id]
                val stage = batchStage?.takeIf { it.id == id }
                val description = when {
                    id in batchSourceFailures -> getString(R.string.health_import_source_unavailable)
                    id in batchFailures -> getString(batchFailures.getValue(id))
                    stage != null -> getString(when (stage.stage) {
                        HealthReportImportStage.COMPRESSING -> R.string.health_report_compressing
                        HealthReportImportStage.SENDING -> R.string.health_report_recognizing
                        HealthReportImportStage.SAVING -> R.string.health_report_saving
                    })
                    job == null -> getString(R.string.health_import_preparing)
                    ready && byReport[id]?.receipt?.pendingConfirmation == true -> getString(R.string.health_report_confirm_pending)
                    job.modelRecognized || job.state in setOf(HealthImportState.TABLE_REVIEW, HealthImportState.ORIGINAL_ONLY) ->
                        getString(R.string.health_report_batch_ready)
                    job.modelFirst && job.state == HealthImportState.REVIEW ->
                        getString(if (approval == null) R.string.health_report_interrupted else R.string.health_report_batch_waiting)
                    else -> jobState(job)
                }
                val name = job?.name?.takeIf(String::isNotBlank) ?: getString(R.string.health_import_preparing)
                val canContinue = job != null && HealthReportVisionReader.eligible(job) &&
                    (id in batchFailures || job.modelFirst && approval == null)
                val action: (() -> Unit)? = if (job == null || !ready || byReport[id]?.receipt?.pendingConfirmation == true) null else when {
                    job.needsPdfPassword() -> ({ retry(job) })
                    job.state == HealthImportState.TABLE_REVIEW -> ({
                        startActivity(Intent(this@HealthCaptureActivity, HealthTableActivity::class.java)
                            .putExtra("health_table", job.id).putHealthNavigationFixture(names))
                    })
                    job.state == HealthImportState.ORIGINAL_ONLY -> ({ open("original", job.originalId) })
                    canContinue -> ({
                        if (batchRunning.isEmpty() && !confirmingReports) {
                            fun started() {
                                batchFailures.remove(id); batchRunning = id; generation++
                            }
                            if (approval == null || batchFailures[id] == R.string.health_vision_blocked)
                                visionUi.show(id, holdForBatch = true, started = ::started)
                            else {
                                started()
                                visionUi.importSelected(job, approval, holdForBatch = true)
                            }
                        }
                    })
                    job.state == HealthImportState.REVIEW -> ({
                        open(if (job.modelFirst) "report_import" else "review", id)
                        batchFailures[id]?.let { showReportProgress(HealthReportImportScreen(id, name,
                            HealthReportImportStage.COMPRESSING, failure = it)) }
                    })
                    job.state in setOf(HealthImportState.FAILED, HealthImportState.CANCELLED) -> ({ retry(job) })
                    else -> null
                }
                ui.add(this, if (action == null) ui.column().apply {
                    addView(ui.text(name, 15f, bold = true))
                    ui.add(this, ui.text(description, 13f, muted = true), 2)
                    if (ready) showRecognizedFields(this, byReport[id]?.rows.orEmpty())
                } else ui.row(name, if (canContinue)
                    "$description\n${getString(R.string.health_vision_continue)}" else description, action)
                    .apply { tag = "health-batch-file-$id" }, 12)
            }
        }
        if (previous > 0) (body.getChildAt(0) as? ScrollView)?.let { scroll ->
            scroll.post { if (scroll.parent === body) scroll.scrollTo(0, previous) }
        }
        if (ready) confirmReports(key, pending)
    }
    private fun renderReportImport(data: CaptureSnapshot) {
        if (route != "report_import") route = "report_import"
        title.text = getString(R.string.health_report_import_title)
        healthFunctions.visibility = View.INVISIBLE
        renderedKey = ""
        val name = data.original?.name.orEmpty().ifBlank { data.job?.name.orEmpty() }
        val outcome = data.page?.visionImport
        when {
            outcome != null -> {
                reportProgress = null
                val result = content()
                if (outcome.pendingConfirmation) {
                    result.addView(ui.text(name, 18f, bold = true))
                    ui.add(result, ui.text(getString(R.string.health_report_confirm_pending), 14f, muted = true), 8)
                    showRecognizedFields(result, data.confirmations.singleOrNull()?.rows.orEmpty())
                } else reportView.result(result, name, outcome, data.saved, data.deferred, data.page?.vision?.rejected.orEmpty()) {
                    startActivity(Intent(this, HealthCenterActivity::class.java)
                        .putExtra("health_records", true).putHealthNavigationFixture(names))
                }
                val pending = data.confirmations.filter { it.receipt.pendingConfirmation || it.scope.needed }
                if (pending.isNotEmpty()) {
                    ui.add(result, ui.command(R.string.health_report_confirm_title) {
                        confirmReports(selectedId, pending, force = true)
                    }.apply { tag = "health-report-complete-single" }, 12)
                    confirmReports(selectedId, pending)
                }
            }
            reportProgress?.id == selectedId -> Unit
            data.page?.vision != null && legacyReportStarted != selectedId -> {
                legacyReportStarted = selectedId
                visionUi.finishImport(selectedId, name)
            }
            data.job != null && HealthReportVisionReader.eligible(data.job) -> {
                val status = HealthReportImportScreen(selectedId, name, HealthReportImportStage.COMPRESSING,
                    failure = R.string.health_report_interrupted)
                reportView.progress(content(), status) { visionUi.show(status.id) }
            }
            else -> content().addView(ui.text(getString(R.string.health_vision_changed)))
        }
    }
    private fun renderCapture(content: LinearLayout, jobs: List<HealthImportJob>, pendingPhoto: Boolean, batches: Map<String, HealthTableBatch>) {
        if (pendingPhoto) {
            ui.add(content, ui.row(getString(R.string.health_camera_recover)) {
                val token = pendingCamera
                importSource(FileProvider.getUriForFile(this, "$packageName.files", HealthCaptureFiles.file(this, token)), token)
            }, 14)
        }
        if (jobs.isEmpty()) ui.add(content, ui.text(getString(R.string.health_no_import_tasks), 14f, muted = true), 12)
        jobs.forEach { job ->
            val view = HealthImportTaskView(this, ui,
                { value -> worker.execute { HealthImportScheduler.cancel(applicationContext, value.id) } }, ::retry,
                { value -> if (value.state == HealthImportState.TABLE_REVIEW) {
                    startActivity(Intent(this, HealthTableActivity::class.java).putExtra("health_table", value.id).putHealthNavigationFixture(names))
                } else open(if (value.modelFirst) "report_import" else "review", value.id) }, { open("original", it.originalId) }, { value ->
                    startActivity(Intent(this, HealthCameraActivity::class.java).putExtra("capture_batch", value.captureBatch))
                }, ::manualEntry, { value -> visionUi.show(value.id) })
            view.bind(job, jobState(job, batches[job.id])); taskViews[job.id] = view; ui.add(content, view, 12)
        }
        if (jobPages.isNotEmpty()) ui.add(content, ui.command(R.string.health_previous_page) { jobPages.removeAt(jobPages.lastIndex); generation++; refresh() }, 16)
        if (jobs.size == 30) ui.add(content, ui.command(R.string.health_next_page) { jobs.last().let { jobPages += it.createdAt to it.id }; generation++; refresh() }, 16)
    }
    private fun renderOriginal(content: LinearLayout, original: HealthOriginal?, available: Boolean, saved: List<HealthObservation>, next: HealthPageCursor?) {
        if (original == null) { content.addView(ui.text(getString(R.string.health_original_missing))); return }
        content.addView(ui.card().apply {
            addView(ui.text(original.name, 20f, bold = true))
            ui.add(this, ui.text(original.mime, 13f, muted = true), 8)
            addView(ui.text(android.text.format.Formatter.formatShortFileSize(this@HealthCaptureActivity, original.size), 14f))
            ui.add(this, ui.text(getString(R.string.health_original_imported_at, java.text.DateFormat.getDateTimeInstance().format(java.util.Date(original.importedAt))), 12f, muted = true), 8)
            ui.add(this, ui.text(original.sha256, 11f, muted = true).apply { setTextIsSelectable(true) }, 12)
        })
        ui.add(content, ui.row(getString(R.string.health_export_linked_records)) {
            startActivity(Intent(this, HealthRecordExportActivity::class.java).putExtra("health_original", original.id))
        }, 12)
        if (saved.isNotEmpty()) {
            ui.add(content, ui.text(getString(R.string.health_linked_records), 18f, bold = true), 18)
            saved.forEach { record -> ui.add(content, ui.row(getString(record.draft.metric.titleResource()), healthDisplayValue(record.draft)) {
                startActivity(Intent(this, HealthCenterActivity::class.java).putExtra("health_record", record.id))
            }) }
        }
        if (recordPages.isNotEmpty()) ui.add(content, ui.command(R.string.health_previous_page) { recordPages.removeAt(recordPages.lastIndex); generation++; refresh() }, 16)
        if (next != null) ui.add(content, ui.command(R.string.health_next_page) { recordPages += next; generation++; refresh() }, 16)
        if (!available) {
            ui.add(content, ui.text(getString(if (original.reviewOnly) R.string.health_retention_released else R.string.health_original_missing), 14f), 16)
            if (!original.reviewOnly) ui.add(content, ui.row(getString(R.string.health_choose_files)) {
                startActivity(healthCaptureIntent(this, names, HealthCaptureEntry.FILE))
            }, 12)
            return
        }
        ui.add(content, ui.row(getString(R.string.health_open_original)) {
            preview?.dismiss()
            val save: (() -> Unit)? = if (original.reviewOnly) null else ({ export(original) })
            val dialog = if (HealthTableParser.format(original.name, original.mime) != null)
                HealthStructuredOriginalPreview(this, original, names, save)
            else HealthOriginalPreview(this, original, save, names)
            preview = dialog.also { it.show() }
        }.apply { tag = "health-open-original" }, 14)
        if (!original.reviewOnly) {
            if (original.mime.startsWith("image/")) ui.add(content, ui.row(getString(R.string.composer_crop)) { crop(original) })
            original.source.takeIf { it.startsWith("crop:") }?.substringAfter("crop:")?.let { parent ->
                ui.add(content, ui.row(getString(R.string.health_view_uncropped)) { open("original", parent) })
            }
            ui.add(content, ui.row(getString(if (savingOriginal) R.string.health_export_saving else R.string.health_save_original)) {
                export(original)
            }.apply { tag = "health-original-save"; isEnabled = !savingOriginal })
            ui.add(content, ui.row(getString(R.string.health_recognize_again)) {
                importSource(HealthOriginalContentProvider.uri(this, original.id), originalOnly = false)
            })
        }
        ui.add(content, ui.row(getString(R.string.health_remove_original)) { previewOriginalRemoval(original) }
            .apply { tag = "health-original-remove" }, 18)
    }
    private fun previewOriginalRemoval(original: HealthOriginal) {
        if (!active || originalRemovalBusy || originalRemovalDialog?.isShowing == true) return
        val ticket = ++originalRemovalRequest
        val token = generation
        originalRemovalBusy = true
        worker.execute {
            val result = runCatching {
                HealthRecordStore(applicationContext, names.records).use { HealthOriginalRemoval.preview(originals, it, original) }
            }
            main.post {
                originalRemovalBusy = false
                if (!active || !hasWindowFocus() || ticket != originalRemovalRequest || token != generation) return@post
                result.fold({ scope ->
                    val size = android.text.format.Formatter.formatShortFileSize(this, scope.original.size)
                    originalRemovalDialog = AlertDialog.Builder(this).setTitle(R.string.health_remove_original)
                        .setMessage(getString(R.string.health_remove_original_preview, scope.original.name, size, scope.linkedMeasurements))
                        .setNegativeButton(R.string.common_cancel, null)
                        .setPositiveButton(R.string.common_delete) { _, _ -> removeOriginal(scope) }.show()
                }, ::originalRemovalFailure)
            }
        }
    }
    private fun removeOriginal(scope: HealthOriginalRemovalPreview) {
        if (!active || originalRemovalBusy) return
        originalRemovalBusy = true
        worker.execute {
            val result = runCatching {
                val access = HealthAccessScope(HealthAccessPurpose.DELETE_ORIGINAL_BYTES, count = 1,
                    source = HealthAccessSource.ORIGINAL, format = HealthAccessFormat.ORIGINAL)
                HealthPrivacyStore.track(applicationContext, access, names.privacy) {
                    HealthRecordStore(applicationContext, names.records).use { HealthOriginalRemoval.confirm(originals, it, scope) }
                }
            }
            main.post {
                originalRemovalBusy = false
                if (active) result.fold({
                    Toast.makeText(this, R.string.health_original_removed, Toast.LENGTH_SHORT).show()
                    refresh()
                }, ::originalRemovalFailure)
            }
        }
    }
    private fun originalRemovalFailure(failure: Throwable) {
        if (failure is HealthOriginalRemovalChanged) Toast.makeText(this, R.string.health_original_removal_changed, Toast.LENGTH_LONG).show()
        else showFailure("storage")
        refresh()
    }
    private fun renderReview(content: LinearLayout, data: CaptureSnapshot) {
        val job = data.job; val original = data.original; val scanned = data.page
        if (job?.protectedReviewPending() == true) {
            content.addView(ui.text(jobState(job)))
            if (job.needsPdfPassword()) ui.add(content, ui.row(getString(R.string.health_pdf_unlock)) { retry(job) }, 8)
            ui.add(content, ui.row(getString(R.string.health_manual)) { manualEntry() }, 8)
            return
        }
        if (job == null || original == null || scanned == null) { content.addView(ui.text(getString(R.string.health_review_not_ready))); return }
        val displayedPage = if (job.documentPage > 0) job.documentPage else scanned.page
        if (reviewSelectionJob != job.id) { reviewSelection.clear(); reviewSelectionJob = job.id }
        val rows = data.review
        rows.forEach { row ->
            val key = HealthRecordStore.draftKey(row.draft)
            if (key in reviewSelection && reviewSelection[key] != row.selection) reviewSelection.remove(key)
        }
        val updateFooter: () -> Unit = if (rows.any { it.saved == null } || reviewSelection.isNotEmpty())
            reviewFooter(job, original) else ({})
        content.addView(ui.text(getString(scanned.recognition.label(), displayedPage), 14f, muted = true))
        if (data.available && HealthReportVisionReader.eligible(job)) {
            ui.add(content, ui.row(getString(R.string.health_vision_action)) { if (!savingReview) visionUi.show(job.id) }
                .apply { tag = "health-vision-recognize" }, 8)
        }
        ui.add(content, ui.sourceContext(this, data.sourceContext ?: HealthOcrSourceContext()), 8)
        val selected = rows.mapNotNull { it.draft.evidence }.let { candidates ->
            candidates.firstOrNull { it.candidateId == selectedCandidate } ?: candidates.firstOrNull()
        }
        selectedCandidate = selected?.candidateId.orEmpty()
        val source = if (selected != null && data.available)
            reviewSource(content, original, selected, displayedPage) else null
        if (!data.available) ui.add(content, ui.text(getString(if (original.reviewOnly)
            R.string.health_retention_released else R.string.health_original_preview_failed), 14f, muted = true), 8)
        ui.add(content, ui.row(getString(R.string.health_view_original), original.name) { open("original", original.id) }, 8)
        if (scanned.blurry) ui.add(content, ui.text(getString(R.string.health_ocr_quality_warning), 14f), 12)
        if (rows.isEmpty()) ui.add(content, ui.text(getString(R.string.health_no_matched_fields), 15f), 12)
        rows.forEach { row ->
            val draft = row.draft
            val evidence = requireNotNull(draft.evidence)
            val previous = row.saved
            val selection = row.selection
            val located = evidence.hasReviewRegion()
            ui.add(content, ui.card().apply {
                addView(ui.text(getString(draft.metric.titleResource()), 18f, bold = true))
                ui.add(this, ui.line().apply {
                    addView(reviewField(R.string.health_result_label, draft.metric.fields.mapNotNull { draft.values[it]?.takeIf(String::isNotBlank) }.joinToString(" / ")),
                        LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = ui.dp(8) })
                    addView(reviewField(R.string.health_unit, draft.unit.ifBlank { getString(R.string.health_review_unit_unknown) }),
                        LinearLayout.LayoutParams(0, -2, 1f))
                }, 8)
                ui.add(this, ui.text(if (draft.measuredAt > 0) getString(R.string.health_review_recorded_time, formatTime(draft.measuredAt))
                    else getString(R.string.health_ocr_sample_needs_review), 13f, muted = true), 6)
                if (draft.reference.isNotBlank()) ui.add(this, ui.text(
                    "${getString(R.string.health_report_reference)}: ${draft.reference}", 13f, muted = true), 6)
                ui.add(this, ui.text(evidence.rawText, 14f, muted = true), 8)
                if (source != null) ui.add(this, ui.row(getString(if (located) R.string.health_review_focus else R.string.health_view_original),
                    if (located) "" else getString(R.string.health_review_location_unknown)) {
                    selectedCandidate = evidence.candidateId
                    sourceEvidence = evidence
                    source.mark(evidence.boxes)
                    openReviewSource(evidence, displayedPage)
                }.apply { tag = "health-review-mark-${evidence.candidateId}" }, 4)
                ui.add(this, ui.row(getString(when {
                    previous == null -> R.string.health_check_fields
                    row.linked -> R.string.health_review_linked_item
                    else -> R.string.health_review_saved_item
                })) {
                    if (previous != null) startActivity(Intent(this@HealthCaptureActivity, HealthCenterActivity::class.java).putExtra("health_record", previous.id))
                    else editSuggestion(draft, stage = true)
                }.apply { tag = "health-review-edit-${evidence.candidateId}" }, 8)
                row.link?.let { target ->
                    ui.add(this, ui.row(getString(R.string.health_review_view_duplicate)) {
                        startActivity(Intent(this@HealthCaptureActivity, HealthCenterActivity::class.java).putExtra("health_record", target.id))
                    }, 8)
                }
                if (selection != null) ui.add(this, CheckBox(this@HealthCaptureActivity).apply {
                    tag = "health-review-pick-${evidence.candidateId}"
                    text = getString(if (selection.link == null) R.string.health_review_select_item else R.string.health_review_select_link,
                        getString(draft.metric.titleResource()))
                    setTextColor(getColor(R.color.text_primary))
                    isChecked = reviewSelection[selection.key] == selection
                    setOnClickListener {
                        if (savingReview || (isChecked && reviewSelection.size >= HEALTH_OCR_REVIEW_SELECTION_LIMIT)) {
                            isChecked = reviewSelection[selection.key] == selection
                            if (!savingReview) Toast.makeText(this@HealthCaptureActivity, R.string.health_review_limit, Toast.LENGTH_SHORT).show()
                        } else {
                            if (isChecked) reviewSelection[selection.key] = selection else reviewSelection.remove(selection.key)
                            updateFooter()
                        }
                    }
                })
            }, 12)
        }
        ui.add(content, ui.row(getString(R.string.health_unmatched_manual)) {
            val evidence = HealthEvidence(original.id, job.id, "manual", original.sha256, scanned.page,
                scanned.lines.take(15).joinToString("\n") { it.text }.take(8000), scanned.lines.take(15).map { it.box }.filter { it.size == 4 },
                documentPage = job.documentPage, recognition = scanned.recognition)
            chooseManualMetric(evidence)
        }, 14)
        if (scanned.lines.isNotEmpty()) ui.add(content, ui.row(getString(R.string.health_show_raw_text)) {
            rawText(scanned)
        })
        if (candidateOffset > 0) ui.add(content, ui.command(R.string.health_previous_candidates) {
            if (!savingReview) { candidateOffset = (candidateOffset - HEALTH_OCR_REVIEW_PAGE_SIZE).coerceAtLeast(0); generation++; refresh() }
        }, 16)
        if (data.hasMore) ui.add(content, ui.command(R.string.health_more_candidates) {
            if (!savingReview) { candidateOffset += HEALTH_OCR_REVIEW_PAGE_SIZE; generation++; refresh() }
        }, 16)
        if (page > 1) ui.add(content, ui.command(R.string.health_previous_page) { if (!savingReview) { page--; candidateOffset = 0; generation++; refresh() } }, 16)
        availableReviewPages = job.nextPage
        nextReviewPage = ui.command(R.string.health_next_page) {
            if (!savingReview && page < availableReviewPages) { page++; candidateOffset = 0; generation++; refresh() }
        }.apply { visibility = if (page < availableReviewPages) View.VISIBLE else View.GONE }
        ui.add(content, requireNotNull(nextReviewPage), 16)
    }
    private fun formatTime(time: Long): String = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT)
        .format(java.util.Date(time))
    private fun reviewFooter(job: HealthImportJob, original: HealthOriginal): () -> Unit {
        val confirmed = CheckBox(this).apply {
            tag = "health-review-batch-consent"
            setTextColor(getColor(R.color.text_primary))
            isSaveEnabled = false
        }
        val button = ui.command(R.string.health_review_batch_idle) {
            if (confirmed.isChecked) submitReview(job.id, original.id)
        }.apply { tag = "health-review-batch-save"; setPadding(ui.dp(8), ui.dp(8), ui.dp(8), ui.dp(8)) }
        fun updateButton() {
            button.isEnabled = !savingReview && confirmed.isChecked && reviewSelection.isNotEmpty()
            button.alpha = if (button.isEnabled) 1f else .5f
        }
        fun resetConsent() {
            val count = reviewSelection.size
            val linked = reviewSelection.values.count { it.link != null }
            confirmed.isChecked = false
            confirmed.isEnabled = count > 0 && !savingReview
            confirmed.text = when {
                linked > 0 -> getString(R.string.health_review_link_consent, count - linked, linked)
                count > 0 -> getString(R.string.health_review_batch_consent, count)
                else -> getString(R.string.health_review_batch_idle)
            }
            button.text = if (linked > 0) getString(R.string.health_review_save_links) else getString(R.string.health_review_batch_save, count)
            updateButton()
        }
        confirmed.setOnCheckedChangeListener { _, _ -> updateButton() }
        resetConsent()
        body.addView(ui.column().apply {
            setBackgroundColor(getColor(R.color.surface_bg))
            setPadding(ui.dp(16), ui.dp(4), ui.dp(16), ui.dp(10))
            addView(confirmed)
            ui.add(this, button, 4)
        }, LinearLayout.LayoutParams(-1, -2))
        return ::resetConsent
    }
    private fun submitReview(job: String, original: String) {
        if (savingReview || reviewSelection.isEmpty() || selectedId != job || reviewSelectionJob != job) return
        val selected = reviewSelection.values.toList()
        savingReview = true
        body.findViewWithTag<View>("health-review-batch-save")?.apply { isEnabled = false; alpha = .5f }
        body.findViewWithTag<View>("health-review-batch-consent")?.isEnabled = false
        worker.execute {
            val result = runCatching { HealthRecordStore(applicationContext, names.records).use { records ->
                records.saveOcrReviewBatch(job, original, selected).also {
                    if (it is HealthOcrBatchResult.Saved)
                        runCatching { HealthOriginalRetention.releaseAfterReview(originals, records, job) }
                }
            } }
            main.post {
                savingReview = false
                if (isDestroyed) return@post
                val message = when (val outcome = result.getOrNull()) {
                    is HealthOcrBatchResult.Saved -> {
                        selected.forEach { reviewSelection.remove(it.key) }
                        if (outcome.linked > 0) getString(R.string.health_review_batch_linked, outcome.count, outcome.linked)
                        else getString(R.string.health_review_batch_saved, outcome.count)
                    }
                    is HealthOcrBatchResult.Duplicate -> {
                        reviewSelection.remove(outcome.key)
                        getString(R.string.health_review_batch_duplicate)
                    }
                    is HealthOcrBatchResult.Stale -> {
                        reviewSelection.remove(outcome.key)
                        getString(R.string.health_review_batch_stale)
                    }
                    null -> getString(R.string.health_storage_error)
                }
                if (active) {
                    Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                    renderedKey = ""; generation++; refresh()
                }
            }
        }
    }
    private fun reviewField(caption: Int, value: String) = ui.column().apply {
        background = ui.background(stroke = getColor(R.color.separator), radius = 8)
        setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8))
        addView(ui.text(getString(caption), 13f, muted = true))
        ui.add(this, ui.text(value, 15f, bold = true), 3)
    }
    private fun reviewSource(content: LinearLayout, original: HealthOriginal, selected: HealthEvidence, displayedPage: Int): HealthReviewSourceView {
        val image = HealthReviewSourceView(this).apply {
            tag = "health-review-source-inline"
            contentDescription = getString(R.string.health_review_source_image)
            background = ui.background(stroke = getColor(R.color.separator), radius = 8)
            mark(selected.boxes)
        }
        sourceView = image
        sourceEvidence = selected
        val status = ui.text(getString(R.string.health_import_preparing), 13f, muted = true)
        val container = android.widget.FrameLayout(this).apply {
            addView(image, android.widget.FrameLayout.LayoutParams(-1, ui.dp(180)))
            addView(status, android.widget.FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        }
        ui.add(content, container, 8)
        fun openSource() { sourceEvidence?.let { openReviewSource(it, displayedPage) } }
        image.setOnClickListener { openSource() }
        worker.execute {
            val result = runCatching { HealthReviewRaster.load(originals, original, selected.page) }
            val decoded = result.getOrNull()
            main.post {
                if (!active || sourceView !== image) { decoded?.recycle(); return@post }
                sourceBitmap = decoded
                image.bitmap = decoded
                if (decoded != null) status.visibility = View.GONE
                else if (original.mime == "application/pdf" && result.exceptionOrNull() is SecurityException) {
                    status.setText(R.string.health_pdf_unlock)
                    val unlock = View.OnClickListener {
                        pdfPasswords.request(
                            work = { password, signal, _ ->
                                HealthOriginalStore(applicationContext, names.originals, names.originalRoot(applicationContext)).use { store ->
                                    HealthPdfTextReader.openProtected(applicationContext, store, original, password, signal::throwIfCanceled)
                                        .use { it.render(selected.page - 1, 1600, 2_000_000) }
                                }
                            }, discard = Bitmap::recycle
                        ) { unlocked ->
                            val bitmap = unlocked.getOrNull()
                            if (!active || sourceView !== image) { bitmap?.recycle(); return@request }
                            if (bitmap == null) showFailure((unlocked.exceptionOrNull() as? HealthImportFailure)?.code ?: "pdf_unsupported")
                            else {
                                sourceBitmap = bitmap
                                image.bitmap = bitmap
                                status.visibility = View.GONE
                                image.setOnClickListener { openSource() }
                                openSource()
                            }
                        }
                    }
                    status.setOnClickListener(unlock)
                    image.setOnClickListener(unlock)
                } else status.setText(R.string.health_original_preview_failed)
            }
        }
        return image
    }
    private fun openReviewSource(evidence: HealthEvidence, displayedPage: Int) {
        val bitmap = sourceBitmap
        if (bitmap == null) {
            Toast.makeText(this, R.string.health_review_source_not_ready, Toast.LENGTH_SHORT).show()
            return
        }
        sourceDialog?.dismiss()
        sourceDialog = HealthReviewSourceDialog(this, bitmap, evidence, displayedPage).also { it.show() }
    }
    private fun clearReviewSource() {
        sourceDialog?.dismiss(); sourceDialog = null
        sourceView?.bitmap = null; sourceView = null
        sourceEvidence = null
        sourceBitmap?.recycle(); sourceBitmap = null
    }
    private fun rawText(scanned: HealthOcrPage, offset: Int = 0) {
        val text = ui.text(scanned.lines.drop(offset).take(80).joinToString("\n") { it.text }, 14f).apply {
            setTextIsSelectable(true); setPadding(ui.dp(16), ui.dp(16), ui.dp(16), ui.dp(16))
        }
        rawDialog?.dismiss()
        rawDialog = AlertDialog.Builder(this).setTitle(R.string.health_show_raw_text).setView(ScrollView(this).apply { addView(text) })
            .setNegativeButton(R.string.common_close, null).apply {
                if (offset + 80 < scanned.lines.size) setPositiveButton(R.string.health_more_text) { _, _ -> rawText(scanned, offset + 80) }
                if (offset > 0) setNeutralButton(R.string.health_previous_page) { _, _ -> rawText(scanned, (offset - 80).coerceAtLeast(0)) }
            }.show()
    }
    private fun chooseManualMetric(evidence: HealthEvidence) {
        val metrics = HealthMetric.entries
        actionDialog = AlertDialog.Builder(this).setTitle(R.string.health_choose_metric)
            .setItems(metrics.map { getString(it.titleResource()) }.toTypedArray()) { _, index ->
                editSuggestion(HealthDraft(metrics[index], unit = "", measuredAt = 0, evidence = evidence.copy(candidateId = "manual-${metrics[index].name}")))
            }.show()
    }
    private fun editSuggestion(draft: HealthDraft, stage: Boolean = false) {
        if (savingReview) return
        val key = HealthRecordStore.draftKey(draft)
        worker.execute {
            val result = runCatching { HealthRecordStore(applicationContext, names.records).use { store ->
                if (store.draft(key) == null) store.saveDraft(draft)
            } }
            main.post { if (active) result.fold({
                startActivityForResult(Intent(this, HealthCenterActivity::class.java).putExtra("review_draft", key)
                    .putExtra("health_stage_ocr_review", stage).putHealthNavigationFixture(names), OCR_EDITOR)
            }, { showFailure("storage") }) }
        }
    }
    private fun resolveRetention(choice: Boolean? = null): Boolean =
        choice ?: HealthPrivacyStore(applicationContext, names.privacy).use { it.policy().retainImportOriginals }

    private fun withRetention(originalOnly: Boolean = false, ready: (Boolean) -> Unit) {
        if (retentionRequest != null) return
        val request = Any().also { retentionRequest = it }
        val token = generation
        val choice = retentionOverride
        worker.execute {
            val result = runCatching { originalOnly || resolveRetention(choice) }
            main.post {
                if (retentionRequest !== request) return@post
                retentionRequest = null
                if (active && generation == token && !isFinishing) result.fold({ keep ->
                    if (!originalOnly) retentionOverride = null
                    ready(keep)
                }, { showFailure("storage") })
            }
        }
    }

    private fun chooseDirectFile() {
        directPickerRequested = true
        visionUi.chooseFile(::finish, ::choose)
    }
    private fun choose(approval: HealthReportPickerApproval? = null) = withRetention(originalOnly) { keepOriginal ->
        val direct = route == "direct_file"
        pickerApproval = approval
        pendingPickRetention = keepOriginal
        choosingDocument = true
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType("*/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true).apply {
                if (direct) putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/*", "application/pdf",
                    "text/csv", "application/csv", "text/plain", "application/json", "text/json",
                    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
            }, PICK)
    }
    private fun camera() = withRetention { keepOriginal ->
        startActivityForResult(Intent(this, HealthCameraActivity::class.java).putExtra("capture_mode", mode)
            .putExtra(HEALTH_KEEP_ORIGINAL, keepOriginal), NATIVE_CAMERA)
    }
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == CAMERA_PERMISSION) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) camera() else showFailure("camera_permission")
        }
    }
    @Deprecated("Native document and camera result callback")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == OCR_EDITOR) {
            refresh()
        } else if (requestCode == NATIVE_CAMERA) {
            if (intent.getBooleanExtra("health_capture_return_to_record_center", false)) { finish(); return }
            if (resultCode == RESULT_OK) {
                quickReportId = data?.getStringExtra(HEALTH_SINGLE_REPORT_JOB)?.takeIf(HealthProfilePolicy::uuid).orEmpty()
                jobPages.clear(); route = "capture"; generation++; refresh()
            }
        } else if (requestCode == CAMERA) {
            val token = pendingCamera
            if (token.isBlank()) return
            val file = HealthCaptureFiles.file(this, token)
            if (resultCode == RESULT_OK) importSource(FileProvider.getUriForFile(this, "$packageName.files", file), token)
            else {
                worker.execute { file.delete(); getSharedPreferences("health_capture_pending", MODE_PRIVATE).edit().remove("token").apply() }
                pendingCamera = ""
            }
        } else if (requestCode == PICK) {
            choosingDocument = false
            val approval = pickerApproval
            pickerApproval = null
            val retention = pendingPickRetention
            pendingPickRetention = null
            val direct = route == "direct_file"
            if (resultCode == RESULT_OK) {
                val uris = data?.clipData?.let { clip -> (0 until clip.itemCount).map { clip.getItemAt(it).uri } }
                    ?: listOfNotNull(data?.data)
                val picked = uris.distinct()
                if (direct) {
                    val files = picked.filter { it.scheme == "content" }
                    when (files.size) {
                        0 -> finish()
                        1 -> importSource(files.single(), retained = retention, quick = false, direct = true, approval = approval)
                        else -> {
                            route = "file_batch"
                            batchIds = files.map { UUID.randomUUID().toString() }
                            selectedApproval = approval; generation++
                            batchIds.zip(files).forEach { (id, uri) ->
                                importSource(uri, retained = retention, quick = false, approval = approval, batchId = id)
                            }
                            refresh()
                        }
                    }
                } else picked.forEach { importSource(it, retained = retention, quick = picked.size == 1) }
            } else if (direct || originalOnly && route == "capture") finish()
        } else if (requestCode == EXPORT) {
            val scope = pendingOriginalSave ?: return
            pendingOriginalSave = null
            val uri = data?.data?.takeIf { it.scheme == "content" }
            if (resultCode != RESULT_OK) return
            if (uri == null) { showFailure("save_failed"); return }
            savingOriginal = true
            refresh()
            worker.execute {
                val result = runCatching {
                    HealthPrivacyStore.track(applicationContext, HealthAccessScope.originals(1), names.privacy) {
                        HealthOriginalSave.saveVerified(originals, scope,
                            { contentResolver.openOutputStream(uri, "wt") ?: throw HealthImportFailure("save_failed") },
                            { contentResolver.openInputStream(uri) ?: throw HealthImportFailure("save_failed") },
                            { android.provider.DocumentsContract.deleteDocument(contentResolver, uri) })
                    }
                }
                main.post {
                    savingOriginal = false
                    if (active) {
                        result.fold({ Toast.makeText(this, R.string.health_original_saved, Toast.LENGTH_LONG).show() }, {
                            if (it is HealthOriginalSaveChanged)
                                Toast.makeText(this, R.string.health_original_save_changed, Toast.LENGTH_LONG).show()
                            else showFailure("save_failed")
                        })
                        refresh()
                    }
                }
            }
        } else if (requestCode == CROP && resultCode == RESULT_OK) {
            val job = data?.getStringExtra(HEALTH_CROP_RESULT)?.takeIf(HealthProfilePolicy::uuid) ?: return
            if (names.fixture == null) HealthImportScheduler.enqueue(applicationContext, job)
            jobPages.clear(); route = "capture"; generation++; refresh()
        }
    }
    private fun importSource(uri: Uri, cameraToken: String = "", originalOnly: Boolean = this.originalOnly,
        retained: Boolean? = null, quick: Boolean = true, direct: Boolean = false, approval: HealthReportPickerApproval? = null,
        batchId: String? = null) {
        val selectedMode = mode
        val id = batchId ?: cameraToken.ifBlank { UUID.randomUUID().toString() }
        if (direct) {
            selectedId = id
            selectedApproval = approval
            generation++
        }
        worker.execute {
            runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            val result = runCatching {
                val mime = if (approval == null) "" else contentResolver.getType(uri).orEmpty()
                if (originals.job(id) == null) originals.createJob(HealthImportJob(id, uri.toString(), System.currentTimeMillis(), selectedMode, cameraToken,
                    originalOnly = originalOnly, keepOriginal = originalOnly || (retained ?: resolveRetention()),
                    modelFirst = (direct || batchId != null) && mime.startsWith("image/")))
                if (names.fixture == null) HealthImportScheduler.enqueue(applicationContext, id)
                if (cameraToken.isNotBlank()) getSharedPreferences("health_capture_pending", MODE_PRIVATE).edit().remove("token").apply()
            }
            main.post { if (active && !isFinishing) result.fold({
                if (direct || batchId != null) { refresh(); return@fold }
                if (pendingCamera == cameraToken) pendingCamera = ""
                if (quick && selectedMode == "report" && !originalOnly) quickReportId = id
                jobPages.clear(); route = "capture"; generation++; refresh()
            }, {
                if (batchId != null) { batchSourceFailures += id; refresh() }
                else { if (direct) finish(); showFailure("source_permission") }
            }) }
        }
    }
    private fun retry(job: HealthImportJob) {
        if (job.needsPdfPassword()) {
            pdfPasswords.request(work = { password, signal, progress ->
                HealthOriginalStore(applicationContext, names.originals, names.originalRoot(applicationContext)).use { store ->
                    HealthProtectedPdfImport.run(applicationContext, store, job.id, password, { signal.isCanceled }, progress).also {
                        if (it == HealthImportOutcome.COMPLETE && names.fixture == null)
                            runCatching { HealthReminderWork.reportReady(applicationContext, job.id) }
                    }
                }
            }) { result ->
                if (result.isFailure) showFailure("pdf_unsupported")
                refresh()
            }
            return
        }
        worker.execute {
            val queued = originals.updateJob(job.id, restartCancelled = true) {
                if (it.state in setOf(HealthImportState.FAILED, HealthImportState.CANCELLED) && !it.needsPdfPassword())
                    it.copy(state = HealthImportState.QUEUED, error = "") else it
            }
            if (queued?.state == HealthImportState.QUEUED) {
                HealthImportScheduler.enqueue(applicationContext, job.id, queued.captureBatch.isNotBlank() && !queued.captureSubmitted)
            }
        }
    }
    private fun manualEntry() {
        startActivity(Intent(this, HealthCenterActivity::class.java).putExtra("health_manual", true))
    }
    private fun export(original: HealthOriginal) {
        if (!active || original.reviewOnly || savingOriginal || pendingOriginalSave != null ||
            originalSaveDialog?.isShowing == true || route != "original" || selectedId != original.id) return
        val mime = original.mime.ifBlank { "application/octet-stream" }
        val size = android.text.format.Formatter.formatShortFileSize(this, original.size)
        originalSaveDialog = AlertDialog.Builder(this).setTitle(R.string.health_save_original)
            .setMessage(getString(R.string.health_original_save_preview, original.name, mime, size))
            .setNegativeButton(R.string.common_cancel, null)
            .setPositiveButton(R.string.health_original_choose_destination) { _, _ ->
                pendingOriginalSave = HealthOriginalSaveScope(original.id, original.streamId)
                try {
                    startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                        .setType(mime).putExtra(Intent.EXTRA_TITLE, original.name), EXPORT)
                } catch (_: android.content.ActivityNotFoundException) {
                    pendingOriginalSave = null
                    showFailure("save_failed")
                } catch (_: SecurityException) {
                    pendingOriginalSave = null
                    showFailure("save_failed")
                }
            }.show()
    }
    private fun crop(original: HealthOriginal) = withRetention { keepOriginal ->
        val item = ComposerAttachmentItem(original.id, HealthOriginalContentProvider.uri(this, original.id, names.fixture).toString(), original.name, original.mime, original.size, sendOriginal = true)
        startActivityForResult(Intent(this, ComposerAttachmentEditorActivity::class.java)
            .putExtra(ComposerAttachmentEditorActivity.ITEMS, ComposerAttachmentItem.encode(listOf(item)))
            .putExtra("crop_immediately", true).putExtra("health_original_parent", original.id)
            .putExtra(HEALTH_CROP_MODE, mode).putExtra(HEALTH_KEEP_ORIGINAL, keepOriginal), CROP)
    }
    private fun jobState(job: HealthImportJob, table: HealthTableBatch? = null): String = when {
        job.modelRecognized || job.modelFirst && job.state == HealthImportState.REVIEW -> getString(R.string.health_report_view_result)
        job.state == HealthImportState.TABLE_REVIEW && table != null -> healthTableTaskLabel(this, table)
        job.captureBatch.isNotBlank() && !job.captureSubmitted && job.state == HealthImportState.RECOGNIZING -> getString(R.string.health_photo_inspecting)
        job.state == HealthImportState.RECOGNIZING && HealthTableParser.format(job.name, job.mime) != null -> getString(R.string.health_import_preparing)
        else -> when (job.state) {
        HealthImportState.QUEUED -> getString(R.string.health_import_queued)
        HealthImportState.COPYING -> if (job.totalBytes > 0) getString(R.string.health_import_copy_percent, (job.copiedBytes * 100 / job.totalBytes).coerceIn(0, 100))
            else getString(R.string.health_import_copying)
        HealthImportState.RECOGNIZING -> getString(R.string.health_import_recognizing, job.nextPage + 1, job.pageCount.coerceAtLeast(1))
        HealthImportState.PROTECTED_RECOGNIZING -> when {
            job.pageCount == 0 -> getString(R.string.health_pdf_unlocking)
            job.nextPage >= job.pageCount -> getString(R.string.health_import_preparing)
            else -> getString(R.string.health_import_recognizing, job.nextPage + 1, job.pageCount)
        }
        HealthImportState.REVIEW -> getString(R.string.health_import_review_ready, job.nextPage)
        HealthImportState.TABLE_REVIEW -> getString(R.string.health_table_queue_ready)
        HealthImportState.ORIGINAL_ONLY -> getString(when {
            job.originalOnly -> R.string.health_export_original_stored
            !job.keepOriginal -> R.string.health_retention_not_imported
            else -> R.string.health_import_original_only
        })
        HealthImportState.CANCELLED -> getString(R.string.health_import_cancelled)
        HealthImportState.CAPTURE_READY -> getString(R.string.health_photo_arrange)
        HealthImportState.FAILED -> getString(failureText(job.error)).let {
            if (job.error == "pdf_password_interrupted" && job.nextPage > 0 && job.pageCount > 0)
                "$it\n${getString(R.string.health_pdf_saved_progress, job.nextPage, job.pageCount)}"
            else it
        }
        }
    }
    private fun showFailure(code: String) { Toast.makeText(this, failureText(code), Toast.LENGTH_LONG).show() }
    private fun failureText(code: String): Int = when (code) {
        "image_unsupported" -> R.string.health_import_image_unsupported
        "pdf_password" -> R.string.health_import_pdf_password
        "pdf_password_wrong" -> R.string.health_pdf_password_wrong
        "pdf_password_interrupted" -> R.string.health_pdf_password_interrupted
        "pdf_permission" -> R.string.health_pdf_permission
        "pdf_password_memory" -> R.string.health_import_memory_pressure
        "pdf_unsupported" -> R.string.health_import_pdf_unsupported
        "source_permission", "source_unavailable" -> R.string.health_import_source_unavailable
        "camera_permission" -> R.string.health_import_camera_permission
        "camera_unavailable" -> R.string.health_import_camera_unavailable
        "ocr_timeout" -> R.string.health_import_ocr_timeout
        "save_failed" -> R.string.health_import_save_failed
        "storage_full" -> R.string.health_import_storage_full
        "page_complexity" -> R.string.health_import_complexity
        "memory_pressure" -> R.string.health_import_memory_pressure
        "table_size" -> R.string.health_table_size_error
        "table_empty" -> R.string.health_table_empty_error
        "table_headers", "table_columns" -> R.string.health_table_headers_error
        "table_json" -> R.string.health_table_json_error
        "table_csv" -> R.string.health_table_csv_error
        "table_cell" -> R.string.health_table_cell_error
        "table_row" -> R.string.health_table_row_error
        else -> if (code.startsWith("xlsx_")) healthXlsxErrorResource(code) else R.string.health_import_failed
    }
    private data class CaptureSnapshot(val jobs: List<HealthImportJob> = emptyList(),
        val job: HealthImportJob? = null, val original: HealthOriginal? = null, val page: HealthOcrPage? = null, val saved: List<HealthObservation> = emptyList(),
        val review: List<HealthOcrReviewRow> = emptyList(), val hasMore: Boolean = false, val available: Boolean = true, val pendingPhoto: Boolean = false,
        val recordsNext: HealthPageCursor? = null, val tableJobs: Map<String, HealthTableBatch> = emptyMap(),
        val sourceContext: HealthOcrSourceContext? = null, val quickReport: HealthImportJob? = null,
        val deferred: List<Pair<HealthVisionRow, HealthReportDeferred>> = emptyList(),
        val confirmations: List<ReportConfirmation> = emptyList())
    private data class ReportConfirmation(val id: String, val receipt: HealthReportImportOutcome, val scope: HealthReportSupplementScope,
        val rows: List<HealthVisionRow>)
    companion object { private const val PICK = 81; private const val CAMERA = 82; private const val EXPORT = 83; private const val CROP = 84; private const val CAMERA_PERMISSION = 85; private const val NATIVE_CAMERA = 86; private const val OCR_EDITOR = 87 }
}
