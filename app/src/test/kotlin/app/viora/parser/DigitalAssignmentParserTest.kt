package app.viora.parser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDateTime

class DigitalAssignmentParserTest {
    @Test fun `parses VTOP subject list then assignment detail rows`() {
        val parser = DigitalAssignmentParser()
        val subjectsHtml = """
            <table><tbody><tr class="tableContent"><td>1</td><td>CLASS-1</td><td>CSE3001</td><td>Operating Systems</td><td>Theory</td></tr></tbody></table>
        """.trimIndent()
        val subject = (parser.parseSubjects(subjectsHtml) as ParseResult.Success).value.single()
        val detailsHtml = """
            <table class="customTable">
              <tr class="tableHeader"><td>Sl.No.</td><td>Title</td><td>Description</td><td>Start Date</td><td>Due Date</td><td>QP</td><td>Last Updated</td><td>Upload</td><td>Status</td></tr>
              <tr class="tableContent"><td>1</td><td>DA One</td><td>Processes</td><td>01-Aug-2026</td><td>20-Aug-2026</td><td>No</td><td>File Not Uploaded</td><td><input name="code" value="EDIT-1" /></td><td>Pending</td></tr>
            </table>
        """.trimIndent()

        val assignment = (parser.parseDetails(detailsHtml, subject) as ParseResult.Success).value.single()

        assertEquals("CSE3001", assignment.courseCode)
        assertEquals("Operating Systems", assignment.courseTitle)
        assertEquals("DA One", assignment.title)
        assertEquals(LocalDateTime.of(2026, 8, 20, 23, 59), assignment.dueAt)
        assertEquals("File Not Uploaded", assignment.lastUpload)
    }

    @Test fun `parses assignment deadline and upload state`() {
        val html = """
            <div id="MenuBlock"></div><table class="customTable">
              <thead><tr><th>Course Code</th><th>Title</th><th>Due Date</th><th>Last Upload</th><th>Status</th></tr></thead>
              <tbody><tr><td>CSE1001</td><td>DA 1</td><td>09-Aug-2026 11:59 PM</td><td>Not uploaded</td><td>Open</td></tr></tbody>
            </table>
        """.trimIndent()
        val result = DigitalAssignmentParser().parse(html) as ParseResult.Success
        val assignment = result.value.single()
        assertEquals(LocalDateTime.of(2026, 8, 9, 23, 59), assignment.dueAt)
        assertEquals("Not uploaded", assignment.lastUpload)
    }

    @Test fun `keeps assignment when VTOP omits due time`() {
        val html = """
            <table class="customTable"><thead><tr><th>Course Code</th><th>Title</th><th>Due Date</th></tr></thead>
            <tbody><tr><td>MAT1001</td><td>Practice</td><td>--</td></tr></tbody></table>
        """.trimIndent()
        val result = DigitalAssignmentParser().parse(html) as ParseResult.Success
        assertNull(result.value.single().dueAt)
    }

    @Test fun `parses submitted aliases and relative upload form contract`() {
        val html = """
            <table class="customTable">
              <thead><tr><th>Course Code</th><th>Title</th><th>Due Date</th><th>Uploaded File</th><th>Last Uploaded Date</th><th>Submission Status</th><th>Upload</th></tr></thead>
              <tbody><tr>
                <td>CSE2001</td><td>DA 2</td><td>12-Sep-2026 11:59 PM</td><td>solution.pdf</td><td>05-Sep-2026 08:15 PM</td><td>Upload Successful</td>
                <td><form action="/vtop/examinations/upload-assignment" method="post" enctype="multipart/form-data">
                  <input type="hidden" name="_csrf" value="synthetic-token" />
                  <input type="hidden" name="assignmentCode" value="DA-2" />
                  <input type="file" name="assignmentFile" accept="application/pdf,.pdf" data-max-bytes="2097152" />
                </form></td>
              </tr></tbody>
            </table>
        """.trimIndent()

        val assignment = (DigitalAssignmentParser().parse(html) as ParseResult.Success).value.single()

        assertEquals("solution.pdf", assignment.lastUpload)
        assertEquals("Upload Successful", assignment.status)
        val locator = assertNotNull(assignment.uploadLocator).let { assignment.uploadLocator!! }
        assertEquals("/vtop/examinations/upload-assignment", locator.requestPath)
        assertEquals(mapOf("_csrf" to "synthetic-token", "assignmentCode" to "DA-2"), locator.fields)
        assertEquals("assignmentFile", locator.fileField)
        assertEquals(setOf("application/pdf", ".pdf"), locator.acceptedMimeTypes)
        assertEquals(2_097_152L, locator.maxBytes)
    }

    @Test fun `rejects absolute upload form actions`() {
        val html = """
            <table class="customTable"><thead><tr><th>Course Code</th><th>Title</th><th>Due Date</th><th>Upload</th></tr></thead>
            <tbody><tr><td>CSE2001</td><td>DA 3</td><td>13-Sep-2026</td><td>
              <form action="https://files.example/upload"><input type="file" name="file" /></form>
            </td></tr></tbody></table>
        """.trimIndent()

        val assignment = (DigitalAssignmentParser().parse(html) as ParseResult.Success).value.single()

        assertNull(assignment.uploadLocator)
    }

    private fun uploadFixture() = requireNotNull(javaClass.getResource("/fixtures/assignments_upload.html")).readText()
    private fun parsed(html: String) = (DigitalAssignmentParser().parseDetails(
        html, DigitalAssignmentSubject("CLASS", "SYN101", "Synthetic Course"),
    ) as ParseResult.Success).value

    @Test fun `finds the file form instead of the first unrelated row action`() {
        val form = requireNotNull(parsed(uploadFixture())[0].uploadLocator)
        assertEquals(mapOf("code" to "lab"), form.fields)
        assertEquals("solution", form.fileField)
        assertEquals(setOf(".pdf"), form.acceptedMimeTypes)
    }

    @Test fun `resolves explicit form ownership without borrowing fields from other rows`() {
        val form = requireNotNull(parsed(uploadFixture())[1].uploadLocator)
        assertEquals(mapOf("code" to "theory", "_csrf" to "synthetic-token"), form.fields)
        assertEquals("attachment", form.fileField)
        assertEquals(4096L, form.maxBytes)
    }

    @Test fun `accepts a unique row linked modal but never a shared modal`() {
        val html = uploadFixture()
        assertEquals("reading", parsed(html)[2].uploadLocator?.fields?.get("code"))
        val shared = html.replace("name=\"attachment\"", "name=\"attachment\" data-bs-target=\"#reading-upload\"")
        assertNull(parsed(shared)[2].uploadLocator)
    }

    @Test fun `does not offer disabled cross-origin or ambiguous form controls`() {
        val html = uploadFixture()
        assertNull(parsed(html.replace("type=\"file\"", "type=\"file\" disabled"))[0].uploadLocator)
        assertNull(parsed(html.replace("examinations/upload", "https://elsewhere.example/upload"))[0].uploadLocator)
        assertNull(parsed(html.replace("</form>", "<input type=\"file\" name=\"other\"></form>"))[0].uploadLocator)
    }

    @Test fun `recognizes th header aliases and rejects authentication responses`() {
        val html = uploadFixture().replace("<thead><tr>", "<thead><tr class=\"tableHeader\">")
            .replace(">Title<", ">Assignment Title<").replace(">Due Date<", ">Due Date &amp; Time<")
        assertEquals(3, parsed(html).size)
        val result = DigitalAssignmentParser().parseDetails("<input type=password>$html", DigitalAssignmentSubject("CLASS", "SYN101", "Synthetic"))
        assertEquals(ParseResult.AuthenticationRequired, result)
    }

    @Test fun `distinguishes an empty assignment subject table from a broken response`() {
        val parser = DigitalAssignmentParser()
        val empty = "<table><thead><tr><th>Class ID</th><th>Course Code</th></tr></thead><tbody></tbody></table>"
        assertEquals(0, (parser.parseSubjects(empty) as ParseResult.Success).value.size)
        assertEquals(true, parser.parseSubjects("<p>Temporary error</p>") is ParseResult.InvalidDocument)
    }
}
