package app.viora

import android.content.SharedPreferences
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import app.viora.assignment.UploadFormUnavailable
import app.viora.assignment.UploadNotConfirmed
import app.viora.domain.isAssignmentSubmitted
import app.viora.auth.SessionResolution
import app.viora.database.SlotWithCourse
import app.viora.database.SyncResourceEntity
import app.viora.database.AcademicCalendarEntity
import app.viora.database.ClassMessageEntity
import app.viora.database.CourseMaterialEntity
import app.viora.database.AcademicChangeEntity
import app.viora.database.SemesterEntity
import app.viora.database.ImportedCalendarEventEntity
import app.viora.calendar.CalendarExportProjector
import app.viora.data.MaterialDownloadState
import app.viora.data.materialMessage
import app.viora.domain.AttendanceCalculator
import app.viora.network.AuthenticationException
import app.viora.network.SemesterOption
import app.viora.network.CalendarGroup
import app.viora.network.SessionState
import app.viora.sync.SyncRecovery
import app.viora.sync.syncRecovery
import app.viora.sync.RECOVERY_DELAY_MINUTES
import app.viora.sync.VioraSyncScheduler
import app.viora.sync.SyncDiagnosticsSnapshot
import app.viora.widget.NextClassWidgetProvider
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import java.net.UnknownHostException
import java.net.SocketTimeoutException
import java.time.LocalDate
import java.time.ZoneId

data class VioraUiState(
    val configured: Boolean = false,
    val reauthRequired: Boolean = false,
    val username: String = "",
    val password: String = "",
    val rememberLogin: Boolean = true,
    val loading: Boolean = false,
    val syncMessage: String? = null,
    val error: String? = null,
    val uploadingAssignmentId: String? = null,
    val assignmentReview: AssignmentReview? = null,
    val confirmedAssignmentId: String? = null,
    val captchaImageDataUri: String? = null,
    val captchaAnswer: String = "",
    val semesters: List<SemesterOption> = emptyList(),
    val activeSemester: SemesterOption? = null,
    val slots: List<SlotWithCourse> = emptyList(),
    val attendance: List<AttendanceUi> = emptyList(),
    val assignments: List<AssignmentUi> = emptyList(),
    val exams: List<ExamUi> = emptyList(),
    val marks: List<MarkUi> = emptyList(),
    val grades: List<GradeUi> = emptyList(),
    val gpa: Double? = null,
    val cgpa: Double? = null,
    val registeredCredits: Double? = null,
    val earnedCredits: Double? = null,
    val syncResources: List<SyncResourceEntity> = emptyList(),
    val calendar: List<AcademicCalendarEntity> = emptyList(),
    val messages: List<ClassMessageEntity> = emptyList(),
    val materials: List<CourseMaterialEntity> = emptyList(),
    val deadlineNotifications: Boolean = true,
    val examNotifications: Boolean = true,
    val interactiveVerification: Boolean = false,
    val attendanceTarget: Int = 75,
    val plannedMissedBlocks: Int = 0,
    val searchQuery: String = "",
    val quietHours: Boolean = true,
    val recentChanges: List<AcademicChangeEntity> = emptyList(),
    val downloads: Map<String, MaterialDownloadState> = emptyMap(),
    val downloadStorageBytes: Long = 0,
    val syncHours: Int = 6,
    val cachedSemesters: List<SemesterEntity> = emptyList(),
    val rolloverDetected: Boolean = false,
    val syncDiagnostics: SyncDiagnosticsSnapshot? = null,
    val classCheckIns: Map<String, ClassCheckIn> = emptyMap(),
    val importedCalendarEvents: List<ImportedCalendarEventEntity> = emptyList(),
    val calendarInterchangeMessage: String? = null,
    val calendarGroupId: String? = null,
    val calendarGroupsBySemester: Map<String, List<CalendarGroup>> = emptyMap(),
)
enum class ClassCheckIn { ATTENDED, MISSED }
data class MarkUi(
    val id: String,
    val courseCode: String,
    val courseTitle: String,
    val courseType: String,
    val title: String,
    val maxMarks: Double?,
    val weightagePercent: Double?,
    val status: String,
    val scoredMark: Double?,
    val weightageMark: Double?,
)
data class GradeUi(val courseCode: String, val courseTitle: String, val credits: Double?, val total: Double?, val grade: String)

data class AttendanceUi(
    val id: String,
    val courseCode: String,
    val courseTitle: String,
    val courseType: String,
    val faculty: String,
    val attended: Int,
    val sourceHeld: Int,
    val held: Int,
    val percentage: Double,
    val skippable: Int,
    val recovery: Int,
    val blockSize: Int,
    val skippableBlocks: Int,
    val recoveryBlocks: Int,
)

data class AssignmentReview(val assignment: AssignmentUi, val fileName: String)

data class AssignmentUi(
    val id: String,
    val courseCode: String,
    val title: String,
    val dueEpochMillis: Long?,
    val status: String,
    val lastUpload: String = "",
    val courseTitle: String = "",
)

data class ExamUi(
    val id: String,
    val courseCode: String,
    val courseTitle: String,
    val examType: String,
    val startsEpochMillis: Long,
    val endsEpochMillis: Long?,
    val venue: String,
    val seatNumber: String,
)

class VioraAppViewModel(
    private val graph: VioraGraph,
    private val scheduler: VioraSyncScheduler,
) : ViewModel() {
    private val mutableState = MutableStateFlow(
        VioraUiState(configured = graph.settings.getBoolean(VioraGraph.KEY_CONFIGURED, false), deadlineNotifications = graph.settings.getBoolean("notify_deadlines", true), examNotifications = graph.settings.getBoolean("notify_exams", true), attendanceTarget = ATTENDANCE_TARGET, quietHours = graph.settings.getBoolean("quiet_hours", true), downloadStorageBytes = graph.materialManager.storageBytes(), syncHours = graph.settings.getInt("sync_hours", 6), classCheckIns = loadClassCheckIns()),
    )
    val state: StateFlow<VioraUiState> = mutableState.asStateFlow()
    private var foregroundSyncJob: Job? = null
    private var signingOut = false
    private var timetableObservation: Job? = null
    private var attendanceObservation: Job? = null
    private var assignmentObservation: Job? = null
    private var uploadTarget: Pair<String, AssignmentUi>? = null
    private var uploadUri: Uri? = null
    private var uploadJob: Job? = null
    private var examObservation: Job? = null
    private var resultsObservation: Job? = null
    private var extrasObservation: Job? = null

    private val recoveryListener = SharedPreferences.OnSharedPreferenceChangeListener { settings, key ->
        val current = state.value
        if (current.configured && !signingOut) {
            when (key) {
                VioraSyncScheduler.ACTION_KEY -> {
                    scheduler.pendingNotice()?.let(::requireSignIn)
                    if (settings.getString(key, null) == SyncRecovery.NONE.name &&
                        (current.error == RETRY_NOTICE || current.error == MISSING_SEMESTER_NOTICE)
                    ) {
                        mutableState.update { it.copy(error = null, syncMessage = null) }
                    }
                }
                // A worker can finish persisting a new timetable before it updates the active ID.
                VioraGraph.KEY_SEMESTER_ID -> if (!current.loading &&
                    settings.getString(key, null) != current.activeSemester?.id
                ) observeSavedSemester()
            }
        }
    }

    override fun onCleared() {
        graph.settings.unregisterOnSharedPreferenceChangeListener(recoveryListener)
        super.onCleared()
    }

    init {
        graph.settings.registerOnSharedPreferenceChangeListener(recoveryListener)
        graph.settings.edit().putInt("attendance_target", ATTENDANCE_TARGET).apply()
        mutableState.update { it.copy(calendarGroupId = graph.settings.getString(VioraGraph.KEY_CALENDAR_GROUP, null)) }
        viewModelScope.launch {
            graph.gateway.calendarGroups.collect { groups ->
                mutableState.update { it.copy(calendarGroupsBySemester = groups) }
            }
        }
        viewModelScope.launch {
            graph.materialManager.organizeLegacyDownloads()
            mutableState.update { it.copy(downloadStorageBytes = graph.materialManager.storageBytes()) }
        }
        viewModelScope.launch { graph.database.academicDao().observeSyncResources().collect { resources -> mutableState.update { it.copy(syncResources = resources) } } }
        viewModelScope.launch { graph.database.academicDao().observeChanges().collect { changes -> mutableState.update { it.copy(recentChanges = changes) } } }
        viewModelScope.launch { graph.materialManager.states.collect { downloads -> mutableState.update { it.copy(downloads = downloads, downloadStorageBytes = graph.materialManager.storageBytes()) } } }
        viewModelScope.launch {
            graph.database.academicDao().observeSemesters().collect { semesters ->
                mutableState.update { it.copy(cachedSemesters = semesters) }
                val savedId = graph.settings.getString(VioraGraph.KEY_SEMESTER_ID, null)
                val current = state.value
                if (current.configured && !current.loading && !signingOut &&
                    savedId != current.activeSemester?.id && semesters.any { it.id == savedId && it.active }
                ) {
                    observeSavedSemester()
                }
            }
        }
        viewModelScope.launch {
            graph.database.academicDao().observeImportedCalendarEvents()
                .catch { mutableState.update { state -> state.copy(error = "Could not read imported calendar events") } }
                .collect { rows -> mutableState.update { it.copy(importedCalendarEvents = rows) } }
        }
        refreshDiagnostics()
        if (state.value.configured) {
            observeSavedSemester()
            scheduler.pendingNotice()?.let(::requireSignIn) ?: restoreSessionAndLoad()
        }
    }

    fun updateUsername(value: String) = mutableState.update { it.copy(username = value, error = null, captchaImageDataUri = null, captchaAnswer = "") }
    fun updatePassword(value: String) = mutableState.update { it.copy(password = value, error = null, captchaImageDataUri = null, captchaAnswer = "") }
    fun updateRememberLogin(value: Boolean) = mutableState.update { it.copy(rememberLogin = value) }
    fun updateCaptchaAnswer(value: String) = mutableState.update { it.copy(captchaAnswer = value, error = null) }

    fun signIn() {
        val snapshot = state.value
        if (snapshot.loading) return
        if (snapshot.username.isBlank() || snapshot.password.isBlank()) {
            mutableState.update { it.copy(error = "Enter your VTOP username and password") }
            return
        }
        mutableState.update { it.copy(loading = true, error = null, captchaImageDataUri = null, captchaAnswer = "") }
        viewModelScope.launch {
            val password = snapshot.password.toCharArray()
            try {
                when (val result = graph.gateway.login(snapshot.username.trim(), password)) {
                    SessionState.Active -> {
                        if (snapshot.rememberLogin) graph.credentials.save(snapshot.username.trim(), password)
                        else graph.credentials.clear()
                        graph.settings.edit().remove(VioraSyncScheduler.ACTION_KEY).putBoolean(VioraGraph.KEY_CONFIGURED, true).commit()
                        mutableState.update {
                            it.copy(configured = true, reauthRequired = false, password = "", loading = false)
                        }
                        loadSemestersAndRefresh()
                    }
                    is SessionState.CaptchaRequired -> mutableState.update {
                        it.copy(loading = false, captchaImageDataUri = result.imageDataUri, captchaAnswer = "", error = null)
                    }
                    SessionState.VerificationRequired -> {
                        mutableState.update {
                            it.copy(loading = false, error = "VTOP requires reCAPTCHA or an account action that Viora cannot complete automatically")
                        }
                    }
                    SessionState.Missing -> {
                        graph.credentials.clear()
                        mutableState.update {
                            it.copy(loading = false, error = "VTOP rejected the sign-in details. Check the username and password, then try again.")
                        }
                    }
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val message = when (error) {
                    is UnknownHostException -> "VTOP could not be reached. Check your connection."
                    is SocketTimeoutException -> "VTOP took too long to respond. Try again."
                    is javax.net.ssl.SSLException -> "VTOP certificate verification failed. Check your phone's date and network."
                    is app.viora.network.VtopHttpException -> "VTOP returned HTTP ${error.statusCode}. Retry to start a fresh sign-in session."
                    else -> "Could not connect to VTOP. Retry to start a fresh sign-in session."
                }
                mutableState.update { it.copy(loading = false, captchaImageDataUri = null, captchaAnswer = "", error = message) }
            } finally {
                password.fill('\u0000')
            }
        }
    }

    fun submitCaptcha() {
        val snapshot = state.value
        if (snapshot.loading) return
        if (snapshot.captchaImageDataUri == null || snapshot.captchaAnswer.length != 6) {
            mutableState.update { it.copy(error = "Enter the six-character CAPTCHA") }
            return
        }
        mutableState.update { it.copy(loading = true, error = null) }
        viewModelScope.launch {
            val password = snapshot.password.toCharArray()
            try {
                when (val result = graph.gateway.submitCaptcha(snapshot.username.trim(), password, snapshot.captchaAnswer)) {
                    SessionState.Active -> {
                        if (snapshot.rememberLogin) graph.credentials.save(snapshot.username.trim(), password)
                        else graph.credentials.clear()
                        graph.settings.edit().remove(VioraSyncScheduler.ACTION_KEY).putBoolean(VioraGraph.KEY_CONFIGURED, true).commit()
                        mutableState.update {
                            it.copy(configured = true, reauthRequired = false, password = "", loading = false, captchaImageDataUri = null, captchaAnswer = "")
                        }
                        loadSemestersAndRefresh()
                    }
                    is SessionState.CaptchaRequired -> mutableState.update {
                        it.copy(loading = false, captchaImageDataUri = result.imageDataUri, captchaAnswer = "", error = "That CAPTCHA was not accepted. Try the new one.")
                    }
                    SessionState.VerificationRequired -> mutableState.update {
                        it.copy(loading = false, captchaImageDataUri = null, captchaAnswer = "", error = "VTOP requires reCAPTCHA or an account action that Viora cannot complete automatically")
                    }
                    SessionState.Missing -> {
                        graph.credentials.clear()
                        mutableState.update {
                            it.copy(loading = false, captchaImageDataUri = null, captchaAnswer = "", error = "VTOP rejected the sign-in details. Check the username and password, then try again.")
                        }
                    }
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val message = when (error) {
                    is UnknownHostException -> "VTOP could not be reached. Check your connection."
                    is SocketTimeoutException -> "VTOP took too long to respond. Try again."
                    is javax.net.ssl.SSLException -> "VTOP certificate verification failed. Check your phone's date and network."
                    is app.viora.network.VtopHttpException -> "VTOP returned HTTP ${error.statusCode}. Retry to start a fresh sign-in session."
                    else -> "Could not connect to VTOP. Retry to start a fresh sign-in session."
                }
                mutableState.update { it.copy(loading = false, captchaImageDataUri = null, captchaAnswer = "", error = message) }
            } finally {
                password.fill('\u0000')
            }
        }
    }

    fun refresh() {
        if (state.value.loading || signingOut) return
        scheduler.pendingNotice()?.let { requireSignIn(it); return }
        val manualId = graph.settings.getString(VioraGraph.KEY_MANUAL_SEMESTER_ID, null)
        if (manualId == null || state.value.semesters.none { it.id == manualId }) {
            restoreSessionAndLoad()
            return
        }
        val semester = state.value.activeSemester
        mutableState.update { it.copy(loading = true, syncMessage = "Syncing with VTOP", error = null) }
        foregroundSyncJob = viewModelScope.launch {
            if (semester == null) loadSemestersAndRefresh() else refreshSemester(semester)
        }
    }

    fun beginReauthentication() {
        if (uploadJob?.isActive == true) return
        cancelAssignmentUpload()
        scheduler.cancelRecovery()
        foregroundSyncJob?.cancel()
        mutableState.update { it.copy(configured = false, loading = false, password = "", error = null, captchaImageDataUri = null, captchaAnswer = "") }
    }
    fun logout() {
        if (signingOut) return
        signingOut = true
        scheduler.cancelRecovery()
        cancelAssignmentUpload()
        uploadJob?.cancel()
        foregroundSyncJob?.cancel()
        viewModelScope.launch {
            try {
                foregroundSyncJob?.join()
                uploadJob?.join()
                graph.materialManager.clearDownloads()
                graph.account.eraseVioraAccount()
                mutableState.value = VioraUiState()
            } finally { signingOut = false }
        }
    }
    fun setDeadlineNotifications(enabled: Boolean) {
        graph.settings.edit().putBoolean("notify_deadlines", enabled).apply()
        mutableState.update { it.copy(deadlineNotifications = enabled) }
        state.value.activeSemester?.let { semester -> viewModelScope.launch { graph.reminders.schedule(semester.id) } }
    }
    fun setExamNotifications(enabled: Boolean) {
        graph.settings.edit().putBoolean("notify_exams", enabled).apply()
        mutableState.update { it.copy(examNotifications = enabled) }
        state.value.activeSemester?.let { semester -> viewModelScope.launch { graph.reminders.schedule(semester.id) } }
    }
    fun setAttendanceTarget(target: Int) { mutableState.update { state -> state.copy(attendanceTarget = ATTENDANCE_TARGET, attendance = state.attendance.reproject(ATTENDANCE_TARGET, state.plannedMissedBlocks)) } }
    fun setPlannedMissedBlocks(blocks: Int) = mutableState.update { state -> state.copy(plannedMissedBlocks = blocks.coerceIn(0, 10), attendance = state.attendance.reproject(state.attendanceTarget, blocks.coerceIn(0, 10))) }
    fun setSearchQuery(query: String) = mutableState.update { it.copy(searchQuery = query.take(80)) }
    fun setQuietHours(enabled: Boolean) {
        graph.settings.edit().putBoolean("quiet_hours", enabled).apply()
        mutableState.update { it.copy(quietHours = enabled) }
        state.value.activeSemester?.let { semester -> viewModelScope.launch { graph.reminders.schedule(semester.id) } }
    }
    fun beginAssignmentUpload(assignment: AssignmentUi): Boolean {
        val semester = state.value.activeSemester ?: return false
        if (signingOut || uploadJob?.isActive == true || uploadTarget != null) return false
        uploadTarget = semester.id to assignment
        mutableState.update { it.copy(confirmedAssignmentId = null, error = null) }
        return true
    }

    fun cancelAssignmentUpload() {
        uploadTarget = null
        uploadUri = null
        mutableState.update { it.copy(assignmentReview = null) }
    }

    fun reviewAssignmentFile(uri: Uri?) {
        val target = uploadTarget ?: return
        if (uri == null) return cancelAssignmentUpload()
        viewModelScope.launch {
            val name = graph.assignmentUploads.reviewName(uri)
            if (uploadTarget !== target) return@launch
            uploadUri = uri
            mutableState.update { it.copy(assignmentReview = AssignmentReview(target.second, name)) }
        }
    }

    fun confirmAssignmentUpload() {
        val (semesterId, assignment) = uploadTarget ?: return
        val uri = uploadUri ?: return
        val review = state.value.assignmentReview ?: return
        cancelAssignmentUpload() // Consume this decision exactly once.
        if (signingOut || uploadJob?.isActive == true) return
        if (state.value.activeSemester?.id != semesterId || assignment !in state.value.assignments ||
            assignment.dueEpochMillis == null || assignment.dueEpochMillis <= System.currentTimeMillis()
        ) {
            mutableState.update { it.copy(error = "This assessment changed or closed. Review it again before submitting.") }
            return
        }
        mutableState.update { it.copy(uploadingAssignmentId = assignment.id, error = null) }
        uploadJob = viewModelScope.launch {
            val result = runCatching {
                if (state.value.reauthRequired || graph.sessions.ensureActive() != SessionResolution.Ready) {
                    throw AuthenticationException()
                }
                check(!signingOut && state.value.activeSemester?.id == semesterId)
                graph.assignmentUploads.upload(
                    semesterId, assignment.id, uri, review.fileName,
                    assignment.lastUpload.takeIf { isAssignmentSubmitted(assignment.status, it) },
                ).getOrThrow()
            }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
            if (signingOut) return@launch
            val message = when (result.exceptionOrNull()) {
                null -> null
                is AuthenticationException -> "VTOP is not ready. Sync or finish verification before submitting."
                is UploadFormUnavailable -> "VTOP has no matching open upload form. Check this assessment on VTOP."
                is UploadNotConfirmed -> "VTOP did not confirm this upload. Check the submission on VTOP before trying again."
                is IllegalArgumentException -> "Check the file type, size (up to 10 MiB or VTOP’s lower limit), and that the file is not empty."
                else -> "Could not prepare the upload. Check the file and your connection."
            }
            mutableState.update {
                it.copy(
                    uploadingAssignmentId = null,
                    confirmedAssignmentId = assignment.id.takeIf { result.isSuccess },
                    error = message,
                )
            }
            if (result.isSuccess) graph.reminders.schedule(semesterId)
        }
    }
    fun setSyncHours(hours: Int) { val safe = hours.coerceIn(1, 24); graph.settings.edit().putInt("sync_hours", safe).apply(); scheduler.schedule(safe.toLong()); mutableState.update { it.copy(syncHours = safe) }; refreshDiagnostics() }
    fun refreshDiagnostics() { viewModelScope.launch { mutableState.update { it.copy(syncDiagnostics = graph.syncDiagnostics.snapshot()) } } }
    fun markClass(key: String, mark: ClassCheckIn?) {
        require(key.startsWith(CLASS_CHECK_IN_PREFIX)) { "Invalid class check-in key" }
        val updated = state.value.classCheckIns.toMutableMap()
        if (mark == null) updated.remove(key) else updated[key] = mark
        graph.settings.edit().apply {
            if (mark == null) remove(key) else putString(key, mark.name)
        }.apply()
        mutableState.update { it.copy(classCheckIns = updated) }
    }
    fun clearDownloads() { viewModelScope.launch { graph.materialManager.clearDownloads(); mutableState.update { it.copy(downloadStorageBytes = 0, downloads = emptyMap(), syncMessage = "Downloaded materials cleared") } } }
    fun clearAcademicCache() { viewModelScope.launch { withContext(Dispatchers.IO) { graph.database.clearAllTables() }; mutableState.update { it.copy(slots = emptyList(), attendance = emptyList(), assignments = emptyList(), exams = emptyList(), marks = emptyList(), grades = emptyList(), calendar = emptyList(), messages = emptyList(), materials = emptyList(), recentChanges = emptyList(), syncMessage = "Academic cache cleared") } } }
    fun completeInteractiveVerification(cookieHeader: String) {
        mutableState.update { it.copy(loading = true, error = null) }
        viewModelScope.launch {
            when (runCatching { graph.gateway.importInteractiveSession(cookieHeader) }.getOrNull()) {
                SessionState.Active -> {
                    graph.settings.edit().remove(VioraSyncScheduler.ACTION_KEY).putBoolean(VioraGraph.KEY_CONFIGURED, true).commit()
                    mutableState.update { it.copy(configured = true, reauthRequired = false, interactiveVerification = false, loading = false, password = "") }
                    loadSemestersAndRefresh()
                }
                else -> mutableState.update { it.copy(loading = false, error = "Verification did not create a VTOP session yet") }
            }
        }
    }
    fun cancelInteractiveVerification() = mutableState.update { it.copy(interactiveVerification = false, loading = false) }
    fun interactiveVerificationError(message: String) = mutableState.update { it.copy(loading = false, error = message) }
    fun openMaterial(material: CourseMaterialEntity, share: Boolean = false) {
        mutableState.update { it.copy(loading = true, error = null) }
        viewModelScope.launch {
            graph.materialManager.open(material, courseName(material), share)
                .onFailure { reportMaterialFailure(it) }
            mutableState.update { it.copy(loading = false) }
        }
    }
    fun downloadMaterial(material: CourseMaterialEntity) {
        mutableState.update { it.copy(error = null) }
        viewModelScope.launch {
            graph.materialManager.download(material, courseName(material)).onFailure { reportMaterialFailure(it) }
        }
    }
    fun downloadMaterials(materials: List<CourseMaterialEntity>) {
        mutableState.update { it.copy(error = null) }
        viewModelScope.launch {
            var failureCount = 0
            var firstFailure: Throwable? = null
            for (material in materials) {
                val failure = graph.materialManager.download(material, courseName(material)).exceptionOrNull() ?: continue
                if (failure is AuthenticationException) {
                    reportMaterialFailure(failure)
                    return@launch
                }
                failureCount++
                if (firstFailure == null) firstFailure = failure
            }
            firstFailure?.let { reportMaterialFailure(it, failureCount.takeIf { count -> count > 1 }) }
        }
    }
    private fun reportMaterialFailure(failure: Throwable, failures: Int? = null) {
        val verificationRequired = (failure as? AuthenticationException)?.verificationRequired == true
        if (verificationRequired) scheduler.applyRecovery(SyncRecovery.VERIFY)
        val message = failure.materialMessage()
        mutableState.update {
            it.copy(
                error = failures?.let { count -> "$count downloads failed. $message" } ?: message,
                reauthRequired = it.reauthRequired || verificationRequired,
            )
        }
    }
    private fun courseName(material: CourseMaterialEntity): String {
        val snapshot = state.value
        return listOfNotNull(
            snapshot.attendance.firstOrNull { app.viora.domain.sameCourseCode(it.courseCode, material.courseCode) }?.courseTitle,
            snapshot.slots.firstOrNull { app.viora.domain.sameCourseCode(it.code, material.courseCode) }?.title,
            snapshot.grades.firstOrNull { app.viora.domain.sameCourseCode(it.courseCode, material.courseCode) }?.courseTitle,
        ).firstOrNull { title ->
            title.isNotBlank() && !title.filter(Char::isLetterOrDigit)
                .equals(material.courseCode.filter(Char::isLetterOrDigit), true)
        }?.substringBefore(" - ")?.trim().orEmpty().ifBlank { material.courseCode.ifBlank { "Course" } }
    }
    fun shareTimetableQr() {
        val snapshot = state.value
        mutableState.update { it.copy(loading = true, error = null) }
        viewModelScope.launch {
            graph.timetableQr.share(snapshot.activeSemester?.name ?: "Viora", snapshot.slots)
                .onFailure { error -> mutableState.update { it.copy(error = error.message ?: "Could not create timetable QR") } }
            mutableState.update { it.copy(loading = false) }
        }
    }

    fun exportCalendarIcs(uri: Uri) {
        val snapshot = state.value
        mutableState.update { it.copy(loading = true, calendarInterchangeMessage = null, error = null) }
        viewModelScope.launch {
            runCatching { graph.calendarInterchange.writeTo(uri, calendarName(snapshot), calendarEvents(snapshot)) }
                .onSuccess { count -> mutableState.update { it.copy(loading = false, calendarInterchangeMessage = "Exported $count calendar events") } }
                .onFailure { failure -> mutableState.update { it.copy(loading = false, error = failure.safeCalendarMessage("Could not export the calendar")) } }
        }
    }

    fun importCalendarIcs(uri: Uri) {
        mutableState.update { it.copy(loading = true, calendarInterchangeMessage = null, error = null) }
        viewModelScope.launch {
            runCatching { graph.calendarInterchange.importFrom(uri) }
                .onSuccess { summary ->
                    val skipped = if (summary.skipped == 0) "" else "; skipped ${summary.skipped} unsupported event(s)"
                    mutableState.update { it.copy(loading = false, calendarInterchangeMessage = "Imported ${summary.imported} event(s)$skipped") }
                }
                .onFailure { failure -> mutableState.update { it.copy(loading = false, error = failure.safeCalendarMessage("Could not import that ICS calendar")) } }
        }
    }

    fun shareCalendarIcs() {
        val snapshot = state.value
        mutableState.update { it.copy(loading = true, calendarInterchangeMessage = null, error = null) }
        viewModelScope.launch {
            runCatching { graph.calendarInterchange.share(calendarName(snapshot), calendarEvents(snapshot)) }
                .onSuccess { count -> mutableState.update { it.copy(loading = false, calendarInterchangeMessage = "Prepared $count events to share") } }
                .onFailure { failure -> mutableState.update { it.copy(loading = false, error = failure.safeCalendarMessage("Could not share the calendar")) } }
        }
    }

    fun exportToDeviceCalendar() {
        val snapshot = state.value
        mutableState.update { it.copy(loading = true, calendarInterchangeMessage = null, error = null) }
        viewModelScope.launch {
            runCatching { graph.calendarInterchange.exportToDevice(calendarEvents(snapshot)) }
                .onSuccess { count -> mutableState.update { it.copy(loading = false, calendarInterchangeMessage = "Updated Viora timetable with $count events") } }
                .onFailure { failure -> mutableState.update { it.copy(loading = false, error = failure.safeCalendarMessage("Could not update the device calendar")) } }
        }
    }

    fun calendarPermissionDenied() = mutableState.update {
        it.copy(loading = false, error = "Calendar permission was denied; Viora data was not changed")
    }

    private fun calendarEvents(snapshot: VioraUiState) = CalendarExportProjector.project(
        semesterId = snapshot.activeSemester?.id ?: "active",
        fromDate = LocalDate.now(ZoneId.of("Asia/Kolkata")),
        slots = snapshot.slots,
        calendar = snapshot.calendar,
        exams = snapshot.exams,
        assignments = snapshot.assignments,
        semesterName = snapshot.activeSemester?.name,
    )

    private fun calendarName(snapshot: VioraUiState): String =
        listOf("Viora", snapshot.activeSemester?.name).filterNotNull().joinToString(" · ")

    fun selectCalendarGroup(id: String?) {
        if (signingOut || state.value.loading || state.value.calendarGroupId == id) return
        graph.settings.edit().putString(VioraGraph.KEY_CALENDAR_GROUP, id).apply()
        mutableState.update { it.copy(calendarGroupId = id) }
        refresh()
    }

    fun selectSemester(semester: SemesterOption?) {
        if (semester == null) {
            graph.settings.edit().remove(VioraGraph.KEY_MANUAL_SEMESTER_ID).apply()
            refresh()
            return
        }
        graph.settings.edit().putString(VioraGraph.KEY_MANUAL_SEMESTER_ID, semester.id).apply()
        saveSemester(semester)
        mutableState.update { it.copy(activeSemester = semester, slots = emptyList(), exams = emptyList(), calendar = emptyList()) }
        observeTimetable(semester.id)
        observeAttendance(semester.id)
        observeAssignments(semester.id)
        observeExams(semester.id)
        observeResults(semester.id)
        observeExtras(semester.id)
        refresh()
    }

    private fun restoreSessionAndLoad() {
        if (signingOut || state.value.loading) return
        mutableState.update { it.copy(loading = true, syncMessage = "Restoring your local session") }
        foregroundSyncJob = viewModelScope.launch {
            when (graph.sessions.ensureActive()) {
                SessionResolution.Ready -> { mutableState.update { it.copy(reauthRequired = false) }; loadSemestersAndRefresh() }
                SessionResolution.SignInRequired -> recoverSync(SyncRecovery.SIGN_IN)
                SessionResolution.VerificationRequired -> recoverSync(SyncRecovery.VERIFY)
                SessionResolution.RecoveryPending, SessionResolution.Unavailable -> recoverSync(SyncRecovery.RETRY)
            }
        }
    }

    /**
     * Connect the UI to Room before making any VTOP request. This keeps the last
     * successful snapshot visible while session restoration and refresh run.
     */
    private fun observeSavedSemester(): SemesterOption? {
        val semester = savedSemesterOption(
            graph.settings.getString(VioraGraph.KEY_SEMESTER_ID, null),
            graph.settings.getString(VioraGraph.KEY_SEMESTER_NAME, null),
        ) ?: return null
        mutableState.update { current ->
            val snapshot = if (current.activeSemester?.id == semester.id) current else {
                current.copy(slots = emptyList(), exams = emptyList(), calendar = emptyList())
            }
            snapshot.copy(
                activeSemester = semester,
                semesters = if (snapshot.semesters.any { it.id == semester.id }) snapshot.semesters
                    else listOf(semester) + snapshot.semesters,
            )
        }
        observeTimetable(semester.id)
        observeAttendance(semester.id)
        observeAssignments(semester.id)
        observeExams(semester.id)
        observeResults(semester.id)
        observeExtras(semester.id)
        return semester
    }

    private suspend fun loadSemestersAndRefresh() {
        runCatching {
            val options = graph.gateway.semesters()
            options to app.viora.data.resolveCurrentSemester(graph, options)
        }
            .onSuccess { (options, decision) ->
                if (decision.savedSemesterUnavailable) {
                    observeSavedSemester()
                    scheduler.applyRecovery(SyncRecovery.RETRY)
                    mutableState.update { it.copy(
                        semesters = options,
                        loading = false,
                        rolloverDetected = false,
                        syncMessage = "Showing cached data",
                        error = MISSING_SEMESTER_NOTICE,
                    ) }
                    return@onSuccess
                }
                val rollover = decision.rolloverDetected
                val selected = options.firstOrNull { it.id == decision.selectedId }
                if (selected == null) {
                    mutableState.update { it.copy(loading = false, error = "No semester is available on VTOP") }
                    return@onSuccess
                }
                saveSemester(selected)
                mutableState.update {
                    val snapshot = if (it.activeSemester?.id != selected.id) {
                        it.copy(slots = emptyList(), exams = emptyList(), calendar = emptyList())
                    } else it
                    snapshot.copy(semesters = options, activeSemester = selected, loading = false, rolloverDetected = rollover, syncMessage = if (rollover) "New semester detected; previous data was archived" else null)
                }
                observeTimetable(selected.id)
                observeAttendance(selected.id)
                observeAssignments(selected.id)
                observeExams(selected.id)
                observeResults(selected.id)
                observeExtras(selected.id)
                scheduler.schedule()
                refreshSemester(selected, decision.timetablePrefetched)
            }
            .onFailure { failure ->
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                val recovery = syncRecovery(SessionResolution.Ready, listOf(Result.failure(failure)))
                if (recovery == SyncRecovery.NONE) useCachedSemesterAfterDiscoveryFailure() else recoverSync(recovery)
            }
    }

    private fun useCachedSemesterAfterDiscoveryFailure() {
        val savedId = graph.settings.getString(VioraGraph.KEY_SEMESTER_ID, null)
        val savedName = graph.settings.getString(VioraGraph.KEY_SEMESTER_NAME, null)
        if (savedId == null) {
            mutableState.update {
                it.copy(
                    loading = false,
                    password = "",
                    error = "Signed in, but VTOP did not return a semester list. Try again in a moment.",
                )
            }
            return
        }

        val semester = SemesterOption(savedId, savedName ?: savedId)
        observeTimetable(savedId)
        observeAttendance(savedId)
        observeAssignments(savedId)
        observeExams(savedId)
        observeResults(savedId)
        observeExtras(savedId)
        mutableState.update {
            it.copy(
                configured = true,
                reauthRequired = false,
                activeSemester = semester,
                loading = false,
                password = "",
                syncMessage = "Using your cached semester",
                error = "Could not refresh the semester list. Tap Sync to retry.",
            )
        }
    }

    private suspend fun refreshSemester(semester: SemesterOption, timetablePrefetched: Boolean = false) {
        val profile = graph.syncDiagnostics.start("foreground")
        var diagnosticOutcome = "failure"
        try {
            var skipTimetable = timetablePrefetched
            val refresh = graph.sessions.refreshResources {
                academicResources(semester, skipTimetable).also { skipTimetable = false }
            }
            val action = syncRecovery(refresh.resolution, refresh.resources)
            when (refresh.resolution) {
                SessionResolution.Ready -> {
                    scheduler.applyRecovery(action)
                    graph.notifications.publishUpcoming(semester.id)
                    graph.reminders.schedule(semester.id)
                    val failed = refresh.resources.count(Result<*>::isFailure)
                    diagnosticOutcome = if (failed == 0) "success" else "partial ($failed)"
                    if (scheduler.pendingNotice() == null) {
                        mutableState.update { it.copy(loading = false, reauthRequired = false,
                            syncMessage = if (failed == 0) "Academics updated" else "Updated with $failed partial failure(s)", error = null) }
                    }
                }
                else -> {
                    diagnosticOutcome = refresh.resolution.toString()
                    recoverSync(action)
                }
            }
        } finally {
            graph.syncDiagnostics.finish(profile, diagnosticOutcome)
            NextClassWidgetProvider.updateAll(graph.context)
            refreshDiagnostics()
        }
    }

    private suspend fun academicResources(semester: SemesterOption, skipTimetable: Boolean): List<Result<Unit>> = listOf(
        graph.exams.refresh(semester.id),
        if (skipTimetable) Result.success(Unit) else graph.timetable.refresh(semester.id, semester.name),
        graph.attendance.refresh(semester.id),
        graph.assignments.refresh(semester.id),
        graph.results.refresh(semester.id),
        graph.extras.refresh(semester.id, graph.database.academicDao().courses(semester.id).map { it.code to it.faculty }),
    )

    private fun recoverSync(action: SyncRecovery) {
        if (!state.value.configured || signingOut) return
        scheduler.applyRecovery(action)
        // The settings listener surfaces manual actions, including those found by background sync.
        if (scheduler.pendingNotice() != null) return
        mutableState.update { it.copy(loading = false, reauthRequired = false,
            syncMessage = "Showing cached data",
            error = RETRY_NOTICE) }
    }

    private fun observeTimetable(semesterId: String) {
        timetableObservation?.cancel()
        timetableObservation = viewModelScope.launch {
            graph.timetable.observe(semesterId)
                .catch { mutableState.update { state -> state.copy(error = "Could not read the local timetable") } }
                .collect { slots -> mutableState.update { it.copy(slots = slots) } }
        }
    }

    private fun observeAttendance(semesterId: String) {
        attendanceObservation?.cancel()
        attendanceObservation = viewModelScope.launch {
            graph.attendance.observe(semesterId)
                .catch { mutableState.update { state -> state.copy(error = "Could not read cached attendance") } }
                .collect { records ->
                    val projections = records.map { record ->
                        val blockSize = if (record.courseType.contains("lab", true)) 2 else 1
                        val projectedHeld = record.held + state.value.plannedMissedBlocks * blockSize
                        val projection = AttendanceCalculator.calculate(record.attended, projectedHeld, ATTENDANCE_TARGET, blockSize)
                        AttendanceUi(
                            record.id,
                            record.courseCode,
                            record.courseTitle,
                            record.courseType,
                            record.faculty,
                            record.attended,
                            record.held,
                            projectedHeld,
                            projection.percentage,
                            projection.skippableClasses,
                            projection.classesToRecover,
                            blockSize,
                            projection.skippableBlocks,
                            projection.blocksToRecover,
                        )
                    }
                    mutableState.update { it.copy(attendance = projections) }
                }
        }
    }

    private fun observeAssignments(semesterId: String) {
        assignmentObservation?.cancel()
        assignmentObservation = viewModelScope.launch {
            graph.assignments.observe(semesterId)
                .catch { mutableState.update { state -> state.copy(error = "Could not read cached assignments") } }
                .collect { records ->
                    mutableState.update { state ->
                        state.copy(
                            assignments = records.map {
                                AssignmentUi(it.id, it.courseCode, it.title, it.dueEpochMillis, it.status, it.lastUpload, it.courseTitle)
                            },
                        )
                    }
                }
        }
    }

    private fun observeExams(semesterId: String) {
        examObservation?.cancel()
        examObservation = viewModelScope.launch {
            graph.exams.observe(semesterId)
                .catch { mutableState.update { state -> state.copy(error = "Could not read cached exams") } }
                .collect { records ->
                    mutableState.update { state ->
                        state.copy(
                            exams = records.map {
                                ExamUi(
                                    it.id, it.courseCode, it.courseTitle, it.examType,
                                    it.startsEpochMillis, it.endsEpochMillis, it.venue, it.seatNumber,
                                )
                            },
                        )
                    }
                }
        }
    }

    private fun observeResults(semesterId: String) {
        resultsObservation?.cancel()
        resultsObservation = viewModelScope.launch {
            launch { graph.results.observeMarks(semesterId).collect { rows -> mutableState.update { state -> state.copy(marks = rows.map { MarkUi(it.id, it.courseCode, it.courseTitle, it.courseType, it.title, it.maxMarks, it.weightagePercent, it.status, it.scoredMark, it.weightageMark) }) } } }
            launch { graph.results.observeGrades(semesterId).collect { rows -> mutableState.update { state -> state.copy(grades = rows.map { GradeUi(it.courseCode, it.courseTitle, it.credits, it.total, it.grade) }) } } }
            launch { graph.results.observeSummary().collect { summary -> mutableState.update { it.copy(gpa = summary?.gpa, cgpa = summary?.cgpa, registeredCredits = summary?.registeredCredits, earnedCredits = summary?.earnedCredits) } } }
        }
    }
    private fun observeExtras(semesterId: String) {
        extrasObservation?.cancel(); extrasObservation = viewModelScope.launch {
            launch { graph.extras.observeCalendar(semesterId).collect { rows -> mutableState.update { it.copy(calendar = rows) } } }
            launch { graph.extras.observeMessages().collect { rows -> mutableState.update { it.copy(messages = rows) } } }
            launch { graph.extras.observeMaterials(semesterId).collect { rows -> mutableState.update { it.copy(materials = rows) } } }
        }
    }

    private fun requireSignIn(message: String) {
        val savedId = graph.settings.getString(VioraGraph.KEY_SEMESTER_ID, null)
        val savedName = graph.settings.getString(VioraGraph.KEY_SEMESTER_NAME, null)
        if (savedId != null) {
            val semester = SemesterOption(savedId, savedName ?: savedId)
            observeTimetable(savedId)
            observeAttendance(savedId)
            observeAssignments(savedId)
            observeExams(savedId)
            observeResults(savedId)
            observeExtras(savedId)
            mutableState.update {
                it.copy(
                    configured = true,
                    reauthRequired = true,
                    activeSemester = semester,
                    loading = false,
                    password = "",
                    syncMessage = null,
                    error = message,
                )
            }
        } else {
            val configured = graph.settings.getBoolean(VioraGraph.KEY_CONFIGURED, false)
            mutableState.update {
                it.copy(configured = configured, reauthRequired = configured, loading = false, password = "", syncMessage = null, error = message)
            }
        }
    }

    private fun saveSemester(semester: SemesterOption) {
        graph.settings.edit()
            .putString(VioraGraph.KEY_SEMESTER_ID, semester.id)
            .putString(VioraGraph.KEY_SEMESTER_NAME, semester.name)
            .commit()
    }

    private fun loadClassCheckIns(): Map<String, ClassCheckIn> = graph.settings.all.mapNotNull { (key, value) ->
        if (!key.startsWith(CLASS_CHECK_IN_PREFIX)) return@mapNotNull null
        val mark = runCatching { ClassCheckIn.valueOf(value as String) }.getOrNull() ?: return@mapNotNull null
        key to mark
    }.toMap()

    class Factory(
        private val graph: VioraGraph,
        private val scheduler: VioraSyncScheduler,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            VioraAppViewModel(graph, scheduler) as T
    }

    companion object {
        private const val MISSING_SEMESTER_NOTICE =
            "VTOP isn't listing your saved semester. Showing your cached timetable while Viora checks again."
        private const val RETRY_NOTICE =
            "VTOP is unavailable. Viora will retry once in about $RECOVERY_DELAY_MINUTES minutes when connected."
        const val CLASS_CHECK_IN_PREFIX = "class_check_in:"
        const val ATTENDANCE_TARGET = 75
    }
}

internal fun savedSemesterOption(id: String?, name: String?): SemesterOption? =
    id?.takeIf(String::isNotBlank)?.let { SemesterOption(it, name?.takeIf(String::isNotBlank) ?: it) }

private fun List<AttendanceUi>.reproject(target: Int, missedBlocks: Int): List<AttendanceUi> = map { item ->
    val held = item.sourceHeld + missedBlocks * item.blockSize
    val projection = AttendanceCalculator.calculate(item.attended, held, target, item.blockSize)
    item.copy(held = held, percentage = projection.percentage, skippable = projection.skippableClasses, recovery = projection.classesToRecover, skippableBlocks = projection.skippableBlocks, recoveryBlocks = projection.blocksToRecover)
}

private fun Throwable.safeCalendarMessage(fallback: String): String = message
    ?.takeIf { value ->
        listOf("Calendar", "calendar", "No cached academic events", "VEVENT", "VCALENDAR").any(value::contains)
    }
    ?.take(180)
    ?: fallback
