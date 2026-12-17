package app.viora.data

import app.viora.database.*
import app.viora.network.AuthenticationException
import app.viora.network.VtopGateway
import app.viora.domain.AcademicDayKind
import app.viora.domain.ExamCalendarDate
import app.viora.domain.finalExamDates
import app.viora.domain.kind
import app.viora.domain.sameCourseCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import java.io.IOException
import java.time.LocalDate
import java.time.ZoneId

class AcademicExtrasRepository(private val dao: AcademicDao, private val gateway: VtopGateway, private val clock: () -> Long = System::currentTimeMillis) {
    fun observeCalendar(semesterId: String): Flow<List<AcademicCalendarEntity>> = dao.observeCalendar(semesterId)
    fun observeMessages(): Flow<List<ClassMessageEntity>> = dao.observeMessages()
    fun observeMaterials(semesterId: String): Flow<List<CourseMaterialEntity>> = dao.observeMaterials(semesterId)
    suspend fun refresh(semesterId: String, courses: List<Pair<String, String>>): Result<Unit> {
        val now = clock(); dao.upsertSyncResource(SyncResourceEntity(RESOURCE, "SYNCING", now, null, null))
        return runCatching {
            val resourceFailures = mutableListOf<Throwable>()
            runCatching { gateway.academicCalendar(semesterId) }
                .onSuccess { records ->
                    val fresh = records.map {
                        AcademicCalendarEntity(semesterId, it.id, it.date.toEpochDay(), it.title, it.dayType, now)
                    }
                    // VTOP sometimes returns only notices after registration.
                    // Retain this term's FAT evidence, not stale calendar entries.
                    val rows = if (fresh.none { it.asCalendarDay().kind() in teachingOrExamDays }) {
                        val savedFat = dao.calendarSnapshot(semesterId).filter {
                            finalExamDates(emptyList(), listOf(it.asCalendarDay()), ZONE) != null
                        }
                        (fresh + savedFat).distinctBy { it.id }
                    } else fresh
                    dao.replaceCalendar(semesterId, rows)
                }
                .onFailure { resourceFailures += it.continuableFailure() }
            runCatching { gateway.classMessages() }
                .onSuccess { records ->
                    val previousMessages = dao.messageSnapshot().map { it.id }.toSet()
                    val messages = records.map { ClassMessageEntity(it.id, it.courseCode, it.courseTitle, it.faculty, it.subject, it.body, it.postedAt?.atZone(ZONE)?.toInstant()?.toEpochMilli(), now) }
                    dao.insertChanges(messages.filterNot { it.id in previousMessages }.map { AcademicChangeEntity("message:${it.id}", "messages", "New class message", it.subject.ifBlank { it.body.take(100) }, now) })
                    dao.replaceMessages(messages)
                }
                .onFailure { resourceFailures += it.continuableFailure() }
            val materialFailures = mutableListOf<Throwable>()
            var materialSuccesses = 0
            val attendance = dao.attendanceSnapshot(semesterId)
            courses.distinctBy { it.first }.forEach { (code, _) ->
                val title = attendance.firstOrNull { sameCourseCode(it.courseCode, code) }?.courseTitle.orEmpty()
                val attempt = runCatching { gateway.courseMaterials(semesterId, code, title, "") }
                if (attempt.isSuccess) materialSuccesses++ else attempt.exceptionOrNull()?.let { materialFailures += it.continuableFailure() }
                attempt.getOrNull()?.let { fetched ->
                    val materials = fetched.distinctBy { it.id }
                    val rows = materials.map { CourseMaterialEntity(semesterId, it.id, code, it.title, it.fileName, it.downloadPath, it.postedAt?.atZone(ZONE)?.toInstant()?.toEpochMilli(), now) }
                    dao.replaceMaterials(semesterId, code, rows)
                }
            }
            // Keep partial material success, without hiding an expired session.
            resourceFailures += if (materialSuccesses == 0) materialFailures
                else materialFailures.filterIsInstance<AuthenticationException>()
            if (resourceFailures.isNotEmpty()) {
                throw resourceFailures.filterIsInstance<AuthenticationException>().firstOrNull()
                    ?: resourceFailures.filterIsInstance<IOException>().firstOrNull()
                    ?: resourceFailures.first()
            }
            dao.upsertSyncResource(SyncResourceEntity(RESOURCE, "FRESH", now, now, null))
        }.onFailure { error ->
            if (error is CancellationException) throw error
            dao.upsertSyncResource(SyncResourceEntity(RESOURCE, "ERROR", now, null, "Calendar and course updates could not be refreshed"))
        }
    }

    private fun AcademicCalendarEntity.asCalendarDay() =
        ExamCalendarDate(LocalDate.ofEpochDay(dateEpochDay), title, dayType)

    private fun Throwable.continuableFailure(): Throwable = apply {
        // Verification requires the user; do not keep fetching optional pages.
        if (this is CancellationException || this is AuthenticationException && verificationRequired) throw this
    }

    companion object {
        const val RESOURCE = "academic-extras"
        private val ZONE = ZoneId.of("Asia/Kolkata")
        private val teachingOrExamDays = setOf(AcademicDayKind.INSTRUCTIONAL, AcademicDayKind.EXAM)
    }
}
