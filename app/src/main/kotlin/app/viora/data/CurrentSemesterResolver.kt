package app.viora.data

import app.viora.domain.AcademicDayKind
import app.viora.domain.ExamCalendarDate
import app.viora.domain.ExamWindow
import app.viora.domain.SemesterSelection
import app.viora.domain.confirmedInstructionStart
import app.viora.domain.finalExamDates
import app.viora.domain.kind
import app.viora.domain.programFatCompletionMillis
import app.viora.domain.semesterInstructionStart
import app.viora.network.AuthenticationException
import app.viora.network.SemesterOption
import app.viora.network.TimetableSnapshot
import app.viora.network.TimetableUnavailableException
import app.viora.network.VtopGateway
import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

private val regularTerm = Regex("""(fall|monsoon|winter)(?:semester|sem)?(\d{4})(?:\d{2}|\d{4})""")

// VTOP does not guarantee chronological dropdown order. Sort the matching
// regular terms only; leave unfamiliar programs in their original positions.
private fun rolloverOrder(options: List<SemesterOption>): List<SemesterOption> {
    val terms = options.mapIndexedNotNull { index, option ->
        val name = option.name.lowercase().filter(Char::isLetterOrDigit)
        val (term, year) = regularTerm.matchEntire(name)?.destructured ?: return@mapIndexedNotNull null
        index to (year.toInt() * 2 + if (term == "winter") 1 else 0)
    }
    val ordered = options.toMutableList()
    val newest = terms.sortedByDescending { it.second }
    terms.forEachIndexed { position, (index, _) -> ordered[index] = options[newest[position].first] }
    return ordered
}

/** VTOP can list next-term registration before the current term's FAT ends. */
class CurrentSemesterResolver(
    private val gateway: VtopGateway,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    suspend fun resolve(
        options: List<SemesterOption>,
        cachedIds: Set<String>,
        savedId: String?,
        explicitlySelectedId: String? = null,
        cachedCalendar: List<ExamCalendarDate> = emptyList(),
        cachedExams: List<ExamWindow> = emptyList(),
        persistTimetable: (suspend (SemesterOption, TimetableSnapshot) -> Unit)? = null,
    ): SemesterSelection {
        val ordered = rolloverOrder(options)
        val ids = ordered.map { it.id }
        if (explicitlySelectedId in ids) return SemesterSelection(explicitlySelectedId, false)
        val zone = ZoneId.of("Asia/Kolkata")
        val now = clock()
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val savedIndex = ids.indexOf(savedId)
        if (savedIndex == 0 || options.isEmpty()) return SemesterSelection(ids.firstOrNull(), false)

        if (savedIndex > 0 && savedId != null) {
            val calendar = calendar(savedId) ?: cachedCalendar
            val exams = exams(savedId, zone) ?: cachedExams
            val lastFatDay = finalExamDates(exams, calendar, zone)?.second
            if (lastFatDay != null && today <= lastFatDay) return SemesterSelection(savedId, false)
            val programEnded = programFatCompletionMillis(exams, calendar, zone)?.let { now >= it } == true

            for (option in ordered.take(savedIndex)) {
                val candidate = calendar(option.id).orEmpty()
                val candidateEnd = programFatCompletionMillis(emptyList(), candidate, zone)
                if (candidateEnd != null && now >= candidateEnd) continue

                // With no official finish, require affirmative evidence of
                // the next term's start. A dropdown entry alone isn't enough.
                if (!programEnded) {
                    val begins = semesterInstructionStart(candidate) ?: confirmedInstructionStart(option.name)
                    if (begins == null || begins > today.plusDays(1)) continue
                }
                val grid = try {
                    gateway.timetable(option.id)
                } catch (_: TimetableUnavailableException) {
                    continue
                }
                if (grid.courses.isEmpty() || grid.slots.isEmpty()) continue
                persistTimetable?.invoke(option, grid)
                return SemesterSelection(option.id, true, timetablePrefetched = persistTimetable != null)
            }
            return SemesterSelection(savedId, false)
        }

        // On first setup use the latest term that has started, while
        // giving an ongoing FAT in the immediately preceding term priority.
        var active: String? = null
        var fallback: String? = null
        for (option in ordered) {
            val calendar = calendar(option.id).orEmpty()
            val begins = instructionDate(calendar, option.name)
            if (begins != null && begins > today) continue
            if (fallback == null) fallback = option.id
            val personalExams = if (finalExamDates(emptyList(), calendar, zone) == null) exams(option.id, zone).orEmpty()
                else emptyList()
            val final = finalExamDates(personalExams, calendar, zone)
            // Once a newer term has begun, old FAT rows with no closing
            // marker are not evidence that exams are still in progress.
            if (final != null && today in final.first..final.second) {
                active = option.id
                break
            }
            if (active != null) break
            if (begins != null && (final == null || today < final.first)) active = option.id
        }
        val selected = active ?: fallback ?: ids.first()
        return SemesterSelection(selected, active != null && cachedIds.isNotEmpty() && selected !in cachedIds)
    }

    private fun instructionDate(calendar: List<ExamCalendarDate>, semesterName: String): LocalDate? =
        semesterInstructionStart(calendar)
            ?: confirmedInstructionStart(semesterName)
            ?: calendar.filter { it.kind() == AcademicDayKind.INSTRUCTIONAL }.minOfOrNull { it.date }

    private suspend fun calendar(id: String): List<ExamCalendarDate>? = try {
        gateway.academicCalendar(id).map { ExamCalendarDate(it.date, it.title, it.dayType) }.takeIf { it.isNotEmpty() }
    } catch (error: IOException) {
        if (error is AuthenticationException) throw error
        null
    }

    private suspend fun exams(id: String, zone: ZoneId): List<ExamWindow>? = try {
        gateway.exams(id).map {
            ExamWindow(it.startsAt.atZone(zone).toInstant().toEpochMilli(),
                it.endsAt?.atZone(zone)?.toInstant()?.toEpochMilli(), it.examType)
        }.takeIf { it.isNotEmpty() }
    } catch (error: IOException) {
        if (error is AuthenticationException) throw error
        null
    }
}

internal suspend fun resolveCurrentSemester(
    graph: app.viora.VioraGraph,
    options: List<SemesterOption>,
): SemesterSelection {
    val dao = graph.database.academicDao()
    val saved = graph.settings.getString(app.viora.VioraGraph.KEY_SEMESTER_ID, null)
    val manual = graph.settings.getString(app.viora.VioraGraph.KEY_MANUAL_SEMESTER_ID, null)
    return CurrentSemesterResolver(graph.gateway).resolve(
        options, dao.semesterSnapshot().map { it.id }.toSet(), saved, manual,
        cachedCalendar = saved?.let { dao.calendarSnapshot(it) }.orEmpty().map {
            ExamCalendarDate(LocalDate.ofEpochDay(it.dateEpochDay), it.title, it.dayType)
        },
        cachedExams = saved?.let { dao.examSnapshot(it) }.orEmpty().map {
            ExamWindow(it.startsEpochMillis, it.endsEpochMillis, it.examType)
        },
        persistTimetable = { term, snapshot ->
            graph.timetable.refresh(term.id, term.name, snapshot).getOrThrow()
        },
    )
}
