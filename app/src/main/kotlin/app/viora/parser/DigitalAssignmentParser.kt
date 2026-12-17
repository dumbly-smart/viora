package app.viora.parser

import app.viora.network.DigitalAssignmentRecord
import app.viora.network.AssignmentUploadLocator
import app.viora.network.resolveAssignmentUploadAction
import org.jsoup.Jsoup
import org.jsoup.nodes.Element

data class DigitalAssignmentSubject(val classId: String, val courseCode: String, val courseTitle: String)

class DigitalAssignmentParser {
    fun parseSubjects(html: String): ParseResult<List<DigitalAssignmentSubject>> {
        val document = Jsoup.parse(html)
        if (VtopDocument.isAuthenticationPage(document)) return ParseResult.AuthenticationRequired
        val subjects = document.select("tr.tableContent").mapNotNull { row ->
            val cells = row.select("td").map(Element::text)
            if (cells.size < 5) return@mapNotNull null
            val classId = cells[1].trim()
            val code = cells[2].trim()
            val title = cells[3].trim()
            if (classId.isBlank() || code.isBlank() || title.isBlank()) null
            else DigitalAssignmentSubject(classId, code, title)
        }.distinctBy(DigitalAssignmentSubject::classId)
        if (subjects.isEmpty() && document.select("table").none { table ->
                val headers = table.select("thead th, thead td, tr.tableHeader td, tr.tableHeader th")
                    .map { normalize(it.text()) }
                "course code" in headers && ("class id" in headers || "class number" in headers)
            }
        ) return ParseResult.InvalidDocument("Digital assignment subject table was not found")
        return ParseResult.Success(subjects)
    }

    fun parseDetails(html: String, subject: DigitalAssignmentSubject): ParseResult<List<DigitalAssignmentRecord>> {
        val document = Jsoup.parse(html)
        if (VtopDocument.isAuthenticationPage(document)) return ParseResult.AuthenticationRequired
        val table = document.select("table.customTable").firstOrNull { candidate ->
            candidate.select("tr.tableHeader td, tr.tableHeader th, thead th, thead td").map { normalize(it.text()) }.let { headers ->
                headers.any { it in setOf("title", "assignment title", "digital assignment") } &&
                    headers.any { it in setOf("due date", "due date & time", "deadline") }
            }
        } ?: return ParseResult.InvalidDocument("Digital assignment detail table was not found")
        val headerRow = table.selectFirst("tr.tableHeader") ?: table.selectFirst("thead tr")
            ?: return ParseResult.InvalidDocument("Digital assignment headers were not found")
        val headers = headerRow.select("td,th").map { normalize(it.text()) }
        val rows = table.select("tr.tableContent").ifEmpty { table.select("tbody tr").filterNot { it == headerRow } }
        return ParseResult.Success(rows.mapNotNull { row -> detailRow(row, headers, subject) }.distinctBy(DigitalAssignmentRecord::id))
    }

    /** Fixture/backward-compatible parser for a table that already includes course codes. */
    fun parse(html: String): ParseResult<List<DigitalAssignmentRecord>> {
        val document = Jsoup.parse(html)
        if (VtopDocument.isAuthenticationPage(document)) return ParseResult.AuthenticationRequired
        val table = document.selectFirst("#DataTable, table.customTable, table.table")
            ?: return ParseResult.InvalidDocument("Digital assignment table was not found")
        val headerRow = table.selectFirst("thead tr") ?: table.selectFirst("tr.tableHeader")
            ?: return ParseResult.InvalidDocument("Digital assignment headers were not found")
        val headers = headerRow.select("th,td").map { normalize(it.text()) }
        val rows = table.select("tbody tr, tr.tableContent").filterNot { it == headerRow }
        val assignments = rows.mapNotNull { row ->
            val cells = row.select("td")
            val values = headers.zip(cells.map(Element::text)).toMap()
            val code = values.find("course code", "course", "subject code")?.trim().orEmpty()
            if (code.isBlank()) return@mapNotNull null
            detailRow(row, headers, DigitalAssignmentSubject(code, code, code))
        }
        return ParseResult.Success(assignments.distinctBy(DigitalAssignmentRecord::id))
    }

    private fun detailRow(row: Element, headers: List<String>, subject: DigitalAssignmentSubject): DigitalAssignmentRecord? {
        val cells = row.select("td")
        if (cells.isEmpty()) return null
        val values = headers.zip(cells.map(Element::text)).toMap()
        val title = values.find("title", "assignment title", "digital assignment")?.trim().orEmpty()
        if (title.isBlank() || title.equals(subject.courseCode, true)) return null
        val dueText = values.find("due date", "due date & time", "deadline")?.trim()
        val due = VtopDateParser.dateTime(dueText) ?: VtopDateParser.dateAndTime(dueText, "11:59 PM")
        val lastUpload = values.find(
            "uploaded file", "last uploaded date", "last updated", "last upload", "last_upload", "uploaded on",
        ).orEmpty().trim().ifBlank { "N/A" }
        val status = if (row.selectFirst("#downloadStudentDA") != null) {
            "Submitted"
        } else {
            values.find("status", "upload status", "submission status").orEmpty().trim()
        }
        val assignmentCode = row.selectFirst("input[name=code]")?.attr("value")
            .orEmpty().ifBlank { row.selectFirst("button[data-editcode]")?.attr("data-editcode").orEmpty() }
        return DigitalAssignmentRecord(
            id = stableId("${subject.classId}-$assignmentCode-$title-${dueText.orEmpty()}"),
            courseCode = subject.courseCode,
            courseTitle = subject.courseTitle,
            title = title,
            dueAt = due,
            lastUpload = lastUpload,
            status = status,
            uploadLocator = uploadLocator(row),
        )
    }

    private fun uploadLocator(row: Element): AssignmentUploadLocator? {
        val document = row.ownerDocument() ?: return null
        val forms = row.select("form").toMutableSet()
        // A row can explicitly own a separate form, or open its own upload dialog.
        // Never borrow a shared modal that only JavaScript can bind to a specific row.
        for (attribute in listOf("form", "data-target", "data-bs-target")) {
            for (trigger in row.select("[$attribute]")) {
                val target = trigger.attr(attribute)
                if (attribute != "form" && !target.startsWith('#')) continue
                val id = target.removePrefix("#").takeIf(String::isNotBlank) ?: continue
                val linked = document.select("[id]").singleOrNull { it.id() == id } ?: continue
                val linkedRow = linked.closest("tr")
                if (linkedRow != null && linkedRow != row) continue
                if (document.select("[form], [data-target], [data-bs-target]").any { other ->
                    other.closest("tr") != row && (other.attr("form") == id ||
                        other.attr("data-target") == "#$id" || other.attr("data-bs-target") == "#$id")
                }) continue
                if (linked.tagName() == "form") forms.add(linked) else forms.addAll(linked.select("form"))
            }
        }
        return forms.mapNotNull { form ->
            val inputs = form.select("input[name]:not([form])").toMutableList()
            if (form.id().isNotEmpty()) {
                val external = document.select("input[name][form]").filter { it.attr("form") == form.id() }
                if (external.any { (it.closest("tr") ?: row) != row }) return@mapNotNull null
                inputs.addAll(external)
            }
            uploadForm(form, inputs.filterNot { it.hasAttr("disabled") || it.closest("fieldset[disabled]") != null })
        }.singleOrNull()
    }

    private fun uploadForm(form: Element, inputs: List<Element>): AssignmentUploadLocator? {
        val action = form.attr("action").trim()
        if (runCatching { resolveAssignmentUploadAction(action) }.isFailure) return null
        if (!form.attr("method").trim().equals("post", ignoreCase = true)) return null
        if (!form.attr("enctype").trim().equals("multipart/form-data", ignoreCase = true)) return null
        val file = inputs.singleOrNull { it.attr("type").equals("file", true) } ?: return null
        val fileField = file.attr("name").trim().takeIf(String::isNotBlank) ?: return null
        val hidden = inputs.filter { it.attr("type").equals("hidden", true) && it.attr("name").isNotBlank() }
        val fields = hidden.associate { it.attr("name") to it.attr("value") }
        if (fields.size != hidden.size || fileField in fields) return null
        val accepted = file.attr("accept").split(',').map(String::trim).filter(String::isNotBlank).toSet()
        val maxBytes = sequenceOf(file.attr("data-max-bytes"), form.attr("data-max-bytes"))
            .mapNotNull(String::toLongOrNull)
            .firstOrNull { it > 0L }
        return AssignmentUploadLocator(action, fields, fileField, accepted, maxBytes)
    }

    private fun Map<String, String>.find(vararg names: String): String? =
        names.firstNotNullOfOrNull { this[normalize(it)] }
    private fun normalize(value: String) = value.trim().lowercase().replace(Regex("[_\\s]+"), " ")
    private fun stableId(value: String) = value.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')
}
