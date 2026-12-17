package app.viora.data

import app.viora.domain.ExamCalendarDate
import app.viora.model.ClassSlot
import app.viora.model.ClassType
import app.viora.model.Course
import app.viora.network.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.lang.reflect.Proxy
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

class CurrentSemesterResolverTest {
    private val fall = SemesterOption("2026-ODD", "Fall Semester 2026-27")
    private val winter = SemesterOption("2026-EVEN", "Winter Semester 2026-27")

    private val published = TimetableSnapshot(
        listOf(Course("course", "TEST", "Synthetic course", "")),
        listOf(ClassSlot("slot", "course", DayOfWeek.MONDAY, LocalTime.of(9, 0), LocalTime.of(9, 50), "", ClassType.THEORY)),
    )

    private fun resolverOn(
        today: LocalDate,
        calendars: Map<String, List<AcademicCalendarRecord>> = emptyMap(),
        grid: (String) -> TimetableSnapshot = { published },
    ): CurrentSemesterResolver {
        val unused = Proxy.newProxyInstance(VtopGateway::class.java.classLoader, arrayOf(VtopGateway::class.java)) { _, _, _ ->
            error("Unexpected gateway call")
        } as VtopGateway
        val gateway = object : VtopGateway by unused {
            override suspend fun timetable(semesterId: String) = grid(semesterId)
            override suspend fun exams(semesterId: String): List<ExamRecord> = emptyList()
            override suspend fun academicCalendar(semesterId: String) = calendars[semesterId].orEmpty()
        }
        return CurrentSemesterResolver(gateway) {
            today.atStartOfDay(ZoneId.of("Asia/Kolkata")).toInstant().toEpochMilli()
        }
    }

    @Test fun `saved fall rolls forward when VTOP lists winter second`() = runTest {
        val resolver = resolverOn(LocalDate.of(2026, 12, 17))
        val options = listOf(fall, winter)
        val result = resolver.resolve(options, setOf(fall.id, winter.id), fall.id)
        assertEquals(winter.id, result.selectedId)
        assertTrue(result.rolloverDetected)
        assertFalse(resolver.resolve(options, setOf(fall.id, winter.id), winter.id).rolloverDetected)
        assertEquals(fall.id, resolver.resolve(options, setOf(fall.id), fall.id, fall.id).selectedId)
    }

    @Test fun `fall remains active during its confirmed program FAT even with winter listed second`() = runTest {
        val today = LocalDate.of(2026, 12, 2)
        val closing = AcademicCalendarRecord("fat", today, "FAT examinations conclude", "Exam day")
        val resolver = resolverOn(today, mapOf(fall.id to listOf(closing)))
        assertEquals(fall.id, resolver.resolve(listOf(fall, winter), setOf(fall.id), fall.id).selectedId)
    }

    @Test fun `winter from a previous academic year cannot replace fall`() = runTest {
        val previous = winter.copy(id = "old", name = "Winter Semester 2025-26")
        val resolver = resolverOn(LocalDate.of(2026, 12, 17))
        assertEquals(fall.id, resolver.resolve(listOf(fall, previous), setOf(fall.id), fall.id).selectedId)
    }

    @Test fun `first setup uses the confirmed winter start with no winter calendar`() = runTest {
        val options = listOf(fall, winter)
        val before = resolverOn(LocalDate.of(2026, 11, 30))
        assertEquals(fall.id, before.resolve(options, emptySet(), null).selectedId)
        val start = resolverOn(LocalDate.of(2026, 12, 2))
        assertEquals(winter.id, start.resolve(options, emptySet(), null).selectedId)
    }

    @Test fun `a historical FAT without an end marker cannot override a started winter on first setup`() = runTest {
        val today = LocalDate.of(2026, 12, 17)
        val oldFat = AcademicCalendarRecord("fat", today.minusWeeks(3), "FAT examinations commence", "Exam day")
        val resolver = resolverOn(today, mapOf(fall.id to listOf(oldFat)))
        assertEquals(winter.id, resolver.resolve(listOf(winter, fall), emptySet(), null).selectedId)
        val ongoing = resolverOn(today, mapOf(fall.id to listOf(oldFat.copy(date = today))))
        assertEquals(fall.id, ongoing.resolve(listOf(winter, fall), emptySet(), null).selectedId)
    }

    @Test fun `first setup respects a later calendar start for the selected program`() = runTest {
        val today = LocalDate.of(2026, 12, 2)
        val start = AcademicCalendarRecord("start", today.plusWeeks(1), "Commencement of classes", "Instructional Day")
        val resolver = resolverOn(today, mapOf(winter.id to listOf(start)))
        assertEquals(fall.id, resolver.resolve(listOf(fall, winter), emptySet(), null).selectedId)
    }

    @Test fun `a published winter grid is available after fall FAT before instruction begins`() = runTest {
        val start = LocalDate.of(2026, 12, 9)
        val calendars = mapOf(
            fall.id to listOf(AcademicCalendarRecord("fat", start.minusWeeks(2), "FAT examinations conclude", "Exam day")),
            winter.id to listOf(AcademicCalendarRecord("start", start, "Commencement of classes", "Instructional Day")),
        )
        val options = listOf(fall, winter)
        suspend fun select(daysBefore: Long) = resolverOn(start.minusDays(daysBefore), calendars)
            .resolve(options, setOf(fall.id), fall.id).selectedId
        assertEquals(winter.id, select(2))
        assertEquals(winter.id, select(1))
        assertEquals(winter.id, select(0))
    }

    @Test fun `a cache multiple terms behind skips an already completed fall`() = runTest {
        val previous = SemesterOption("past", "Winter Semester 2025-26")
        val calendars = mapOf(fall.id to listOf(
            AcademicCalendarRecord("start", LocalDate.of(2026, 7, 1), "Commencement of classes", "Instructional Day"),
            AcademicCalendarRecord("end", LocalDate.of(2026, 11, 28), "FAT examinations conclude", "Exam day"),
        ))
        val resolver = resolverOn(LocalDate.of(2026, 12, 17), calendars)
        val result = resolver.resolve(listOf(fall, winter, previous), setOf(previous.id), previous.id)
        assertEquals(winter.id, result.selectedId)
        assertTrue(result.rolloverDetected)
    }

    @Test fun `nonstandard course and campus labels are not treated as regular winter`() = runTest {
        val resolver = resolverOn(LocalDate.of(2026, 12, 17))
        val other = winter.copy(name = "Winter Semester 2026-27 - special campus")
        assertEquals(fall.id, resolver.resolve(listOf(fall, other), setOf(fall.id), fall.id).selectedId)
    }

    @Test fun `short Winter Sem labels keep the user's VTOP identifier`() = runTest {
        val parsed = app.viora.parser.SemesterParser().parse(
            """<select name="semesterSubId">
                <option value="old">Fall Semester 2026-27</option>
                <option value="actual-id">WINTER SEM 2026–27</option>
            </select>""",
        ) as app.viora.parser.ParseResult.Success
        val resolver = resolverOn(LocalDate.of(2026, 12, 17))
        assertEquals("actual-id", resolver.resolve(parsed.value, setOf("old"), "old").selectedId)
    }

    @Test fun `winter to fall switches only after the last FAT day and a personal grid`() = runTest {
        val last = LocalDate.of(2027, 5, 8)
        val next = SemesterOption("next-fall", "Fall Semester 2027-28")
        val options = listOf(winter, next)
        val calendars = mapOf(winter.id to listOf(
            AcademicCalendarRecord("end", last, "FAT examinations conclude at 1:00 PM", "Exam day"),
        ))
        val reads = mutableListOf<String>()
        suspend fun select(date: LocalDate, snapshot: TimetableSnapshot) = resolverOn(date, calendars) {
            reads += it
            snapshot
        }.resolve(options, setOf(winter.id), winter.id)
        assertEquals(winter.id, select(last, published).selectedId)
        assertTrue(reads.isEmpty())
        val after = last.plusDays(1)
        assertEquals(winter.id, select(after, published.copy(slots = emptyList())).selectedId)
        assertEquals(winter.id, select(after, published.copy(courses = emptyList())).selectedId)
        assertEquals(next.id, select(after, published).selectedId)
        assertEquals(listOf(next.id, next.id, next.id), reads)
    }

    @Test fun `validated candidate is persisted once before auto selection`() = runTest {
        val events = mutableListOf<String>()
        val resolver = resolverOn(LocalDate.of(2026, 12, 17)) { events += "read:$it"; published }
        val result = resolver.resolve(listOf(fall, winter), setOf(fall.id), fall.id) { term, grid ->
            assertSame(published, grid)
            events += "save:${term.id}"
        }
        assertEquals(listOf("read:${winter.id}", "save:${winter.id}"), events)
        assertTrue(result.timetablePrefetched)
        assertEquals(winter.id, result.selectedId)
    }

    @Test fun `a failed winter grid read never replaces the saved semester`() = runTest {
        val options = listOf(fall, winter)
        val today = LocalDate.of(2026, 12, 17)
        val failed = resolverOn(today) { throw IOException("Synthetic VTOP failure") }
        val failure = runCatching { failed.resolve(options, setOf(fall.id), fall.id) }.exceptionOrNull()
        assertTrue(failure is IOException)
        val unpublished = resolverOn(today) { throw TimetableUnavailableException("No grid") }
        assertEquals(fall.id, unpublished.resolve(options, setOf(fall.id), fall.id).selectedId)
        val expired = resolverOn(today) { throw AuthenticationException() }
        val error = runCatching { expired.resolve(options, setOf(fall.id), fall.id) }.exceptionOrNull()
        assertTrue(error is AuthenticationException)
    }

    @Test fun `missing closing marker cannot bypass a remaining FAT date`() = runTest {
        val today = LocalDate.of(2026, 12, 17)
        val upcoming = AcademicCalendarRecord("fat", today.plusDays(1), "Final examination", "Exam day")
        val resolver = resolverOn(today, mapOf(fall.id to listOf(upcoming))) { error("FAT still active") }
        assertEquals(fall.id, resolver.resolve(listOf(fall, winter), setOf(fall.id), fall.id).selectedId)
    }

    @Test fun `an absent saved semester cannot fall through to onboarding while FAT is still running`() = runTest {
        val today = LocalDate.of(2026, 12, 17)
        val cachedCalendar = listOf(ExamCalendarDate(today, "FAT examinations conclude", "Exam day"))
        val resolver = resolverOn(today) { error("Do not read a new grid during FAT") }
        assertEquals(fall.id, resolver.resolve(listOf(winter), setOf(fall.id), fall.id,
            cachedCalendar = cachedCalendar, savedSemesterName = fall.name).selectedId)
    }

    @Test fun `an absent saved term is not replaced by an unpublished next grid`() = runTest {
        val today = LocalDate.of(2026, 12, 17)
        val cachedCalendar = listOf(ExamCalendarDate(today.minusDays(1), "FAT examinations conclude", "Exam day"))
        val reads = mutableListOf<String>()
        val resolver = resolverOn(today) { reads += it; TimetableSnapshot(emptyList(), emptyList()) }
        val result = resolver.resolve(listOf(winter), setOf(fall.id), fall.id,
            cachedCalendar = cachedCalendar, savedSemesterName = fall.name) { _, _ -> error("Do not save an empty timetable") }
        assertEquals(fall.id, result.selectedId)
        assertTrue(result.savedSemesterUnavailable)
        assertEquals(listOf(winter.id), reads)
    }

    @Test fun `a missing old ID switches only to a newer validated grid after cached FAT ends`() = runTest {
        val today = LocalDate.of(2026, 12, 17)
        val calendar = listOf(ExamCalendarDate(today.minusDays(1), "FAT examinations conclude", "Exam day"))
        val reads = mutableListOf<String>()
        val resolver = resolverOn(today) { reads += it; published }
        val previous = winter.copy(id = "earlier", name = "Winter Semester 2025-26")
        val retained = resolver.resolve(listOf(previous, winter), setOf(fall.id), fall.id, savedSemesterName = fall.name)
        assertEquals(fall.id, retained.selectedId)
        assertTrue(retained.savedSemesterUnavailable)
        val explicit = resolver.resolve(listOf(previous, winter), setOf(fall.id), fall.id, explicitlySelectedId = fall.id,
            cachedCalendar = calendar, savedSemesterName = fall.name)
        assertEquals(fall.id, explicit.selectedId)
        assertTrue(explicit.savedSemesterUnavailable)
        assertTrue(reads.isEmpty())
        val synced = resolver.resolve(listOf(previous, winter), setOf(fall.id), fall.id,
            cachedCalendar = calendar, savedSemesterName = fall.name) { term, _ ->
            assertEquals(winter.id, term.id)
        }
        assertEquals(winter.id, synced.selectedId)
        assertFalse(synced.savedSemesterUnavailable)
        assertTrue(synced.timetablePrefetched)
        assertEquals(listOf(winter.id), reads)
    }

    @Test fun `dated program FAT rows without closing words allow the next published term`() = runTest {
        val today = LocalDate.of(2026, 11, 29)
        val calendars = mapOf(fall.id to listOf(
            AcademicCalendarRecord("first", today.minusDays(10), "FAT examinations commence", "Exam day"),
            AcademicCalendarRecord("last", today.minusDays(1), "Final examination", "Exam day"),
        ))
        val resolver = resolverOn(today, calendars)
        assertEquals(winter.id, resolver.resolve(listOf(fall, winter), setOf(fall.id), fall.id).selectedId)
        val startsOnly = calendars.getValue(fall.id).map { it.copy(title = "FAT examinations commence") }
        val ambiguous = resolverOn(today, mapOf(fall.id to startsOnly)) { error("Missing FAT finish evidence") }
        assertEquals(fall.id, ambiguous.resolve(listOf(fall, winter), setOf(fall.id), fall.id).selectedId)
    }

    @Test fun `selects a term starting tomorrow when the saved calendar has no FAT closing marker`() = runTest {
        val unused = Proxy.newProxyInstance(VtopGateway::class.java.classLoader, arrayOf(VtopGateway::class.java)) { _, _, _ ->
            error("Unexpected gateway call")
        } as VtopGateway
        val today = LocalDate.of(2026, 12, 1)
        val gateway = object : VtopGateway by unused {
            override suspend fun timetable(semesterId: String) = published
            override suspend fun exams(semesterId: String): List<ExamRecord> = emptyList()
            override suspend fun academicCalendar(semesterId: String): List<AcademicCalendarRecord> =
                if (semesterId == "winter") listOf(AcademicCalendarRecord("start", today.plusDays(1), "Commencement of classes", "Instructional Day"))
                else listOf(AcademicCalendarRecord("other", today.minusDays(1), "Last instructional day", "Instructional Day"))
        }
        val options = listOf(SemesterOption("winter", "Winter Semester 2026-27"), SemesterOption("fall", "Fall Semester 2026-27"))
        val result = CurrentSemesterResolver(gateway) {
            today.atStartOfDay(ZoneId.of("Asia/Kolkata")).toInstant().toEpochMilli()
        }.resolve(options, setOf("fall"), "fall")

        assertEquals("winter", result.selectedId)
        assertTrue(result.rolloverDetected)
    }

    @Test fun `explicit historical selection remains selected without automatic discovery`() = runTest {
        val gateway = Proxy.newProxyInstance(VtopGateway::class.java.classLoader, arrayOf(VtopGateway::class.java)) { _, _, _ ->
            error("Explicit selection must not probe other semesters")
        } as VtopGateway
        val result = CurrentSemesterResolver(gateway).resolve(
            listOf(SemesterOption("current", "Current term"), SemesterOption("past", "Past term")), setOf("past"), "past", "past")
        assertEquals("past", result.selectedId)
        assertFalse(result.rolloverDetected)
    }

    @Test fun `failed exam discovery preserves saved term instead of rolling into future registration`() = runTest {
        val unused = Proxy.newProxyInstance(VtopGateway::class.java.classLoader, arrayOf(VtopGateway::class.java)) { _, _, _ ->
            error("Unexpected gateway call")
        } as VtopGateway
        val gateway = object : VtopGateway by unused {
            override suspend fun timetable(semesterId: String) = published
            override suspend fun exams(semesterId: String): List<ExamRecord> = throw IOException("Synthetic network failure")
            override suspend fun academicCalendar(semesterId: String): List<AcademicCalendarRecord> = throw IOException("Synthetic network failure")
        }
        val result = CurrentSemesterResolver(gateway).resolve(
            listOf(SemesterOption("future", "Future term"), SemesterOption("current", "Current term")), setOf("current"), "current")
        assertEquals("current", result.selectedId)
        assertFalse(result.rolloverDetected)
    }

    @Test fun `moves after program FAT even when next term instruction starts later`() = runTest {
        val unused = Proxy.newProxyInstance(VtopGateway::class.java.classLoader, arrayOf(VtopGateway::class.java)) { _, _, _ ->
            error("Unexpected gateway call")
        } as VtopGateway
        val finalDay = LocalDate.of(2026, 11, 20)
        var nextStart = finalDay.plusDays(10)
        val gateway = object : VtopGateway by unused {
            override suspend fun timetable(semesterId: String) = published
            override suspend fun exams(semesterId: String): List<ExamRecord> = emptyList()
            override suspend fun academicCalendar(semesterId: String): List<AcademicCalendarRecord> =
                if (semesterId == "current") listOf(AcademicCalendarRecord("fat", finalDay, "FAT examinations conclude", "Exam day"))
                else listOf(AcademicCalendarRecord("start", nextStart, "Commencement of classes", "Instructional Day"))
        }
        val options = listOf(SemesterOption("next", "Next term"), SemesterOption("current", "Current term"))
        suspend fun resolve(date: LocalDate) = CurrentSemesterResolver(gateway) {
            date.atStartOfDay(ZoneId.of("Asia/Kolkata")).toInstant().toEpochMilli()
        }.resolve(options, setOf("current", "next"), "current")

        assertEquals("current", resolve(finalDay).selectedId)
        assertEquals("next", resolve(finalDay.plusDays(1)).selectedId)
        assertEquals("next", resolve(nextStart).selectedId)
        assertTrue(resolve(nextStart).rolloverDetected)

        nextStart = finalDay
        assertEquals("current", resolve(finalDay).selectedId)
        assertEquals("next", resolve(finalDay.plusDays(1)).selectedId)
    }

    @Test fun `personal FAT ending early does not start the next semester`() = runTest {
        val unused = Proxy.newProxyInstance(VtopGateway::class.java.classLoader, arrayOf(VtopGateway::class.java)) { _, _, _ ->
            error("Unexpected gateway call")
        } as VtopGateway
        val personalDay = LocalDate.of(2026, 11, 17)
        val programDay = personalDay.plusDays(3)
        var finalNote = "FAT examinations conclude at 6:30 PM"
        val gateway = object : VtopGateway by unused {
            override suspend fun timetable(semesterId: String) = published
            override suspend fun exams(semesterId: String) = listOf(
                ExamRecord("fat", "CSE1001", "Synthetic Course", "FAT", personalDay.atTime(9, 0), personalDay.atTime(12, 0), "", "")
            )
            override suspend fun academicCalendar(semesterId: String) = when (semesterId) {
                "current" -> listOf(AcademicCalendarRecord("fat-last", programDay, finalNote, "Exam day"))
                else -> emptyList()
            }
        }
        val options = listOf(SemesterOption("next", "Next term"), SemesterOption("current", "Current term"))
        suspend fun resolve(date: LocalDate, hour: Int, minute: Int = 0) = CurrentSemesterResolver(gateway) {
            date.atTime(hour, minute).atZone(ZoneId.of("Asia/Kolkata")).toInstant().toEpochMilli()
        }.resolve(options, setOf("current"), "current").selectedId

        assertEquals("current", resolve(personalDay, 13))
        assertEquals("current", resolve(programDay, 18, 29))
        assertEquals("current", resolve(programDay, 23, 59))
        assertEquals("next", resolve(programDay.plusDays(1), 0))
        for (note in listOf("FAT examinations commence", "Final examination")) {
            finalNote = note
            assertEquals("current", resolve(programDay.plusDays(1), 12))
        }
    }

    @Test fun `first setup uses FAT exam records when calendar is missing`() = runTest {
        val unused = Proxy.newProxyInstance(VtopGateway::class.java.classLoader, arrayOf(VtopGateway::class.java)) { _, _, _ ->
            error("Unexpected gateway call")
        } as VtopGateway
        val today = LocalDate.of(2026, 11, 19)
        val gateway = object : VtopGateway by unused {
            override suspend fun timetable(semesterId: String) = published
            override suspend fun exams(semesterId: String): List<ExamRecord> =
                if (semesterId == "current") listOf(
                    ExamRecord("fat", "CSE1001", "Synthetic Course", "FAT", today.atTime(9, 0), today.atTime(12, 0), "", "")
                ) else emptyList()

            override suspend fun academicCalendar(semesterId: String): List<AcademicCalendarRecord> =
                if (semesterId == "next") listOf(
                    AcademicCalendarRecord("start", today.plusDays(7), "Commencement of classes", "Instructional Day")
                ) else throw IOException("Synthetic missing calendar")
        }
        val options = listOf(SemesterOption("next", "Next term"), SemesterOption("current", "Current term"))
        val result = CurrentSemesterResolver(gateway) {
            today.atStartOfDay(ZoneId.of("Asia/Kolkata")).toInstant().toEpochMilli()
        }.resolve(options, emptySet(), null)

        assertEquals("current", result.selectedId)
    }

    @Test fun `a partial calendar cannot erase a cached upcoming FAT but a revised official finish can`() = runTest {
        val today = LocalDate.of(2026, 12, 2)
        val cached = listOf(ExamCalendarDate(today.plusDays(1), "FAT examinations conclude", "Exam day"))
        val admin = AcademicCalendarRecord("admin", today.minusDays(2), "Registration", "Non-Instructional day")
        val corrected = AcademicCalendarRecord("end", today.minusDays(1), "FAT examinations conclude", "Exam day")
        suspend fun select(rows: List<AcademicCalendarRecord>) =
            resolverOn(today, mapOf(fall.id to rows)).resolve(
                listOf(fall, winter), setOf(fall.id), fall.id, cachedCalendar = cached,
            ).selectedId
        assertEquals(fall.id, select(listOf(admin)))
        assertEquals(winter.id, select(listOf(admin, corrected)))
    }

    @Test fun `a historical summer entry first cannot displace a regular Fall to Winter transition`() = runTest {
        val today = LocalDate.of(2026, 12, 2)
        val summer = SemesterOption("summer", "Summer Semester 2025-26")
        val cached = listOf(ExamCalendarDate(today.minusDays(1), "FAT examinations conclude", "Exam day"))
        val reads = mutableListOf<String>()
        val resolver = resolverOn(today) { reads += it; published }
        suspend fun select(options: List<SemesterOption>) =
            resolver.resolve(options, setOf(fall.id), fall.id, cachedCalendar = cached).selectedId
        assertEquals(fall.id, select(listOf(summer, fall)))
        assertEquals(winter.id, select(listOf(summer, fall, winter)))
        assertEquals(listOf(winter.id), reads)
    }
}
