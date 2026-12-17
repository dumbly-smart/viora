package app.viora.data

import app.viora.database.AcademicDao
import app.viora.database.AcademicCalendarEntity
import app.viora.database.SyncResourceEntity
import app.viora.network.AcademicCalendarRecord
import app.viora.network.AuthenticationException
import app.viora.network.ClassMessageRecord
import app.viora.network.CourseMaterialRecord
import app.viora.network.VtopGateway
import app.viora.network.VtopHttpException
import java.lang.reflect.Proxy
import java.net.SocketTimeoutException
import java.time.LocalDate
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class AcademicExtrasRepositoryTest {
    @Test fun `calendar outage preserves cache and type while successful messages persist`() = runTest {
        val outage = SocketTimeoutException("synthetic timeout")
        val requests = mutableListOf<String>()
        val gateway = SyntheticGateway(
            calendar = { requests += "academicCalendar"; throw outage },
            messages = {
                requests += "classMessages"
                listOf(ClassMessageRecord("new-message", "TEST1001", "Synthetic", "", "New", "Message", null))
            },
        )
        val dao = RecordingDao()

        val result = AcademicExtrasRepository(dao.proxy, gateway).refresh("TEST", emptyList())

        assertSame(outage, result.exceptionOrNull())
        assertEquals(listOf("academicCalendar", "classMessages"), requests)
        assertEquals(listOf("replaceMessages"), dao.replacements)
        assertEquals("ERROR", dao.status)
    }

    @Test fun `material verification is surfaced despite a previous success and stops further requests`() = runTest {
        val challenge = AuthenticationException(verificationRequired = true)
        val materialRequests = mutableListOf<String>()
        val gateway = SyntheticGateway(
            calendar = { throw VtopHttpException(503) },
            materials = { code ->
                materialRequests += code
                if (code == "TEST1002") throw challenge
                listOf(CourseMaterialRecord("sample", code, "Synthetic", "file.pdf", "synthetic", null))
            },
        )
        val dao = RecordingDao()

        val result = AcademicExtrasRepository(dao.proxy, gateway).refresh("TEST", (1..3).map { "TEST100$it" to "" })

        assertSame(challenge, result.exceptionOrNull())
        assertEquals(listOf("TEST1001", "TEST1002"), materialRequests)
        assertEquals(listOf("replaceMessages", "replaceMaterials:TEST1001"), dao.replacements)
        assertEquals("ERROR", dao.status)
    }

    @Test fun `materials outage remains classifiable without replacing cached files`() = runTest {
        val outage = VtopHttpException(503)
        val gateway = SyntheticGateway(materials = { throw outage })
        val dao = RecordingDao()

        val result = AcademicExtrasRepository(dao.proxy, gateway).refresh("TEST", listOf("TEST1001" to ""))

        assertSame(outage, result.exceptionOrNull())
        assertEquals(listOf("replaceCalendar", "replaceMessages"), dao.replacements)
        assertEquals("ERROR", dao.status)
    }

    @Test fun `administrative calendar response retains prior FAT rows until a fresh exam schedule arrives`() = runTest {
        val today = LocalDate.of(2026, 12, 2)
        val end = AcademicCalendarEntity("TEST", "end", today.plusDays(1).toEpochDay(), "FAT examinations conclude", "Exam day", 1L)
        val old = end.copy(id = "old", title = "Old message", dayType = "Notice")
        val dao = RecordingDao()
        dao.calendar = listOf(end, old)
        val admin = AcademicCalendarRecord("admin", today, "Registration", "Non-Instructional day")
        var response = listOf(admin)
        val gateway = SyntheticGateway(calendar = { response })
        val repository = AcademicExtrasRepository(dao.proxy, gateway)
        repository.refresh("TEST", emptyList()).getOrThrow()
        assertEquals(setOf("admin", "end"), dao.calendar.map { it.id }.toSet())
        assertEquals(end, dao.calendar.single { it.id == "end" })

        response = listOf(AcademicCalendarRecord("correction", today, "FAT examinations conclude", "Exam day"))
        repository.refresh("TEST", emptyList()).getOrThrow()
        assertEquals(listOf("correction"), dao.calendar.map { it.id })
    }

    private class SyntheticGateway(
        private val calendar: () -> List<AcademicCalendarRecord> = { emptyList() },
        private val messages: () -> List<ClassMessageRecord> = { emptyList() },
        private val materials: (String) -> List<CourseMaterialRecord> = { emptyList() },
    ) : VtopGateway by proxy<VtopGateway>({ method, _ -> error("Unexpected gateway call: $method") }) {
        override suspend fun academicCalendar(semesterId: String) = calendar()
        override suspend fun classMessages() = messages()
        override suspend fun courseMaterials(semesterId: String, courseCode: String, courseTitle: String, faculty: String) = materials(courseCode)
    }

    private class RecordingDao {
        var calendar = emptyList<AcademicCalendarEntity>()
        var status: String? = null
        val replacements = mutableListOf<String>()
        val proxy = proxy<AcademicDao> { method, args ->
            when (method) {
                "upsertSyncResource" -> { status = (args[0] as SyncResourceEntity).status; Unit }
                "calendarSnapshot" -> calendar.filter { it.semesterId == args[0] }
                "replaceCalendar" -> {
                    replacements += method
                    calendar = (args[1] as List<*>).filterIsInstance<AcademicCalendarEntity>()
                    Unit
                }
                "replaceMessages" -> { replacements += method; Unit }
                "replaceMaterials" -> { replacements += "$method:${args[1]}"; Unit }
                "messageSnapshot", "attendanceSnapshot" -> emptyList<Nothing>()
                "insertChanges" -> Unit
                else -> error("Unexpected DAO call: $method")
            }
        }
    }

    companion object {
        private inline fun <reified T> proxy(crossinline invoke: (String, Array<out Any?>) -> Any?): T =
            Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, args ->
                invoke(method.name, args.orEmpty())
            } as T
    }
}
