package app.viora.data

import app.viora.domain.AcademicDayKind
import app.viora.domain.ExamCalendarDate
import app.viora.domain.ExamWindow
import app.viora.domain.SemesterSelection
import app.viora.domain.confirmedInstructionStart
import app.viora.domain.finalExamDates
import app.viora.domain.kind
import app.viora.domain.lastDatedProgramFatDay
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
        regularTermOrder(option.name)?.let { index to it }
    }
    val ordered = options.toMutableList()
    val newest = terms.sortedByDescending { it.second }
    terms.forEachIndexed { position, (index, _) -> ordered[index] = options[newest[position].first] }
    return ordered
}

private fun regularTermOrder(name: String?): Int? {
    val normalized = name.orEmpty().lowercase().filter(Char::isLetterOrDigit)
    val (term, year) = regularTerm.matchEntire(normalized)?.destructured ?: return null
    return year.toInt() * 2 + if (term == "winter") 1 else 0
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
        savedSemesterName: String? = null,
        persistTimetable: (suspend (SemesterOption, TimetableSnapshot) -> Unit)? = null,
    ): SemesterSelection {
        val ordered = rolloverOrder(options)
        val ids = ordered.map { it.id }
        if (explicitlySelectedId in ids) return SemesterSelection(explicitlySelectedId, false)
        val zone = ZoneId.of("Asia/Kolkata")
        val now = clock()
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val savedIndex = ids.indexOf(savedId)
        if (savedId != null) {
            val missing = savedIndex < 0
            val retained = SemesterSelection(savedId, false, savedSemesterUnavailable = missing)
            if (savedIndex == 0 || (missing && explicitlySelectedId == savedId)) return retained

            val savedOrder = regularTermOrder(ordered.getOrNull(savedIndex)?.name ?: savedSemesterName)
            val candidates = when {
                // An old summer or special program can appear first. Never infer
                // that it follows a regular semester just from its position.
                savedOrder != null -> ordered.filter { (regularTermOrder(it.name) ?: Int.MIN_VALUE) > savedOrder }
                missing -> return retained
                else -> ordered.take(savedIndex)
            }
            if (candidates.isEmpty()) return retained

            val calendar = if (missing) cachedCalendar else calendar(savedId) ?: cachedCalendar
            // VTOP can return just administrative entries for the old term.
            // A fresh end date supersedes the cache; absent evidence does not.
            if (finalExamDates(emptyList(), cachedCalendar, zone)?.second?.let { today <= it } == true &&
                programFatCompletionMillis(emptyList(), calendar, zone) == null &&
                lastDatedProgramFatDay(calendar) == null
            ) return retained
            val exams = if (missing) cachedExams else exams(savedId, zone) ?: cachedExams
            val lastFatDay = finalExamDates(exams, calendar, zone)?.second
            if (lastFatDay != null && today <= lastFatDay) return retained
            val programEnded = programFatCompletionMillis(exams, calendar, zone)?.let { now >= it } == true ||
                lastDatedProgramFatDay(calendar)?.let { today > it } == true
            if (missing && !programEnded) return retained

            for (option in candidates) {
                val candidate = calendar(option.id).orEmpty()
                val candidateFatDay = finalExamDates(emptyList(), candidate, zone)?.second
                if (candidateFatDay != null && today > candidateFatDay &&
                    (programFatCompletionMillis(emptyList(), candidate, zone) != null ||
                        lastDatedProgramFatDay(candidate) != null)
                ) continue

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
            return retained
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
        val selected = active ?: fallback ?: ids.firstOrNull()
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
    val cached = dao.semesterSnapshot()
    return CurrentSemesterResolver(graph.gateway).resolve(
        options, cached.map { it.id }.toSet(), saved, manual,
        cachedCalendar = saved?.let { dao.calendarSnapshot(it) }.orEmpty().map {
            ExamCalendarDate(LocalDate.ofEpochDay(it.dateEpochDay), it.title, it.dayType)
        },
        cachedExams = saved?.let { dao.examSnapshot(it) }.orEmpty().map {
            ExamWindow(it.startsEpochMillis, it.endsEpochMillis, it.examType)
        },
        savedSemesterName = graph.settings.getString(app.viora.VioraGraph.KEY_SEMESTER_NAME, null)
            ?: cached.firstOrNull { it.id == saved }?.name,
        persistTimetable = { term, snapshot ->
            graph.timetable.refresh(term.id, term.name, snapshot).getOrThrow()
        },
    )
}
