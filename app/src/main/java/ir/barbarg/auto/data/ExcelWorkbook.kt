package ir.barbarg.auto.data

import org.json.JSONObject
import java.io.InputStream
import java.io.OutputStream
import java.io.StringReader
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element
import org.w3c.dom.Document
import org.xml.sax.InputSource

/** XLSX codec for the app's Records worksheet (record_type, record_key, data_json). */
object ExcelWorkbook {
    data class Record(val type: String, val key: String, val data: JSONObject)

    private val allowedTypes = setOf("vehicle", "driver", "cargo", "route", "sender", "receiver")
    private const val MAX_ENTRY_BYTES = 16 * 1024 * 1024
    private const val MAX_ARCHIVE_BYTES = 64 * 1024 * 1024

    fun write(output: OutputStream, records: List<Record>) {
        val rows = mutableListOf(listOf("record_type", "record_key", "data_json"))
        records.filter { it.type in allowedTypes }.forEach {
            rows.add(listOf(it.type, it.key, it.data.toString()))
        }
        ZipOutputStream(output).use { zip ->
            entry(zip, "[Content_Types].xml", """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/><Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/></Types>""")
            entry(zip, "_rels/.rels", """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/></Relationships>""")
            entry(zip, "xl/workbook.xml", """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets><sheet name="Records" sheetId="1" r:id="rId1"/></sheets></workbook>""")
            entry(zip, "xl/_rels/workbook.xml.rels", """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/></Relationships>""")
            val sheet = buildString {
                append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?><worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData>""")
                rows.forEachIndexed { rowIndex, row ->
                    append("<row r=\"").append(rowIndex + 1).append("\">")
                    row.forEachIndexed { colIndex, value ->
                        val col = ('A'.code + colIndex).toChar()
                        append("<c r=\"").append(col).append(rowIndex + 1).append("\" t=\"inlineStr\"><is><t xml:space=\"preserve\">")
                        append(xml(value))
                        append("</t></is></c>")
                    }
                    append("</row>")
                }
                append("</sheetData></worksheet>")
            }
            entry(zip, "xl/worksheets/sheet1.xml", sheet)
            zip.finish()
        }
    }

    fun read(input: InputStream): List<Record> {
        val files = readArchive(input)
        val factory = secureFactory()
        val sheetPath = resolveFirstWorksheet(files, factory)
        val sheetBytes = files[sheetPath] ?: error("محتوای برگه اول فایل Excel پیدا نشد.")
        val shared = files["xl/sharedStrings.xml"]?.let { parseSharedStrings(it, factory) } ?: emptyList()
        val doc = parseXml(sheetBytes, factory)
        val rows = doc.getElementsByTagName("row")
        if (rows.length == 0) error("فایل Excel فاقد ردیف‌های اطلاعاتی است.")

        val parsedRows = mutableListOf<Map<Int, String>>()
        for (ri in 0 until rows.length) {
            val row = rows.item(ri) as? Element ?: continue
            val cells = row.getElementsByTagName("c")
            val values = mutableMapOf<Int, String>()
            for (ci in 0 until cells.length) {
                val cell = cells.item(ci) as? Element ?: continue
                val col = columnIndex(cell.getAttribute("r"))
                if (col < 0) continue
                val valueNode = cell.getElementsByTagName("v").item(0)
                val value = when (cell.getAttribute("t")) {
                    "inlineStr" -> cell.getElementsByTagName("t").let { nodes ->
                        (0 until nodes.length).joinToString("") { nodes.item(it).textContent.orEmpty() }
                    }
                    "s" -> shared.getOrNull(valueNode?.textContent?.toIntOrNull() ?: -1).orEmpty()
                    "str" -> valueNode?.textContent.orEmpty()
                    else -> valueNode?.textContent.orEmpty()
                }
                values[col] = value
            }
            if (values.isNotEmpty()) parsedRows.add(values)
        }
        if (parsedRows.isEmpty()) error("هیچ ردیفی در برگه Excel پیدا نشد.")

        val header = parsedRows.first()
        val headerColumns = header.entries.associate { normalizeHeader(it.value) to it.key }
        val hasExpectedHeaders = listOf("record_type", "record_key", "data_json").all { it in headerColumns }
        val typeCol = if (hasExpectedHeaders) headerColumns.getValue("record_type") else 0
        val keyCol = if (hasExpectedHeaders) headerColumns.getValue("record_key") else 1
        val jsonCol = if (hasExpectedHeaders) headerColumns.getValue("data_json") else 2
        val dataRows = if (hasExpectedHeaders) parsedRows.drop(1) else parsedRows.drop(1)

        val result = mutableListOf<Record>()
        dataRows.forEachIndexed { index, values ->
            val type = values[typeCol].orEmpty().trim()
            val key = values[keyCol].orEmpty().trim()
            val json = values[jsonCol].orEmpty().trim()
            if (type.isBlank() && key.isBlank() && json.isBlank()) return@forEachIndexed
            if (type !in allowedTypes) error("نوع رکورد در ردیف ${index + 2} معتبر نیست: ${type.ifBlank { "خالی" }}")
            if (key.isBlank()) error("کلید رکورد در ردیف ${index + 2} خالی است.")
            if (json.isBlank()) error("اطلاعات JSON در ردیف ${index + 2} خالی است.")
            val data = try { JSONObject(json) } catch (e: Exception) {
                error("ساختار اطلاعات ردیف ${index + 2} معتبر نیست: ${e.message ?: "JSON نامعتبر"}")
            }
            result.add(Record(type, key, data))
        }
        if (result.isEmpty()) error("هیچ رکورد معتبری برای ورود در برگه Excel پیدا نشد.")
        return result
    }

    private fun readArchive(input: InputStream): Map<String, ByteArray> {
        val files = mutableMapOf<String, ByteArray>()
        var total = 0L
        ZipInputStream(input).use { zip ->
            while (true) {
                val item = zip.nextEntry ?: break
                if (item.isDirectory) continue
                val name = item.name.replace('\\', '/').removePrefix("/")
                if (name.startsWith("../") || name.contains("/../")) error("مسیر نامعتبر در فایل Excel.")
                if (name in setOf("xl/workbook.xml", "xl/_rels/workbook.xml.rels", "xl/sharedStrings.xml") ||
                    (name.startsWith("xl/worksheets/") && name.endsWith(".xml"))) {
                    val bytes = zip.readBytes()
                    if (bytes.size > MAX_ENTRY_BYTES) error("یکی از بخش‌های فایل Excel بیش از حد بزرگ است.")
                    total += bytes.size
                    if (total > MAX_ARCHIVE_BYTES) error("حجم محتوای فایل Excel بیش از حد مجاز است.")
                    files[name] = bytes
                } else {
                    // Drain unneeded ZIP entries so the next entry can be read.
                    zip.closeEntry()
                }
            }
        }
        return files
    }

    private fun resolveFirstWorksheet(files: Map<String, ByteArray>, factory: DocumentBuilderFactory): String {
        val workbook = files["xl/workbook.xml"]
        val relationships = files["xl/_rels/workbook.xml.rels"]
        if (workbook != null && relationships != null) {
            val workbookDoc = parseXml(workbook, factory)
            val sheet = workbookDoc.getElementsByTagName("sheet").item(0) as? Element
            val relationshipId = sheet?.getAttribute("r:id").orEmpty()
            val relDoc = parseXml(relationships, factory)
            val rels = relDoc.getElementsByTagName("Relationship")
            for (i in 0 until rels.length) {
                val rel = rels.item(i) as? Element ?: continue
                if (rel.getAttribute("Id") != relationshipId) continue
                val target = rel.getAttribute("Target").replace('\\', '/')
                val resolved = if (target.startsWith("/")) target.removePrefix("/")
                    else normalizeZipPath("xl/$target")
                if (resolved in files) return resolved
            }
        }
        // Compatibility with files produced by older versions of this app.
        if ("xl/worksheets/sheet1.xml" in files) return "xl/worksheets/sheet1.xml"
        error("برگه اطلاعاتی فایل Excel از مسیر استاندارد پیدا نشد.")
    }

    private fun normalizeZipPath(path: String): String {
        val parts = mutableListOf<String>()
        path.split('/').forEach { part ->
            when (part) {
                "", "." -> Unit
                ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.lastIndex)
                else -> parts.add(part)
            }
        }
        return parts.joinToString("/")
    }

    private fun secureFactory(): DocumentBuilderFactory {
        val factory = DocumentBuilderFactory.newInstance()
        // Android XML providers do not all implement the same optional SAX features.
        // Apply each protection independently so one unsupported feature does not abort import.
        setFeatureSafely(factory, "http://apache.org/xml/features/disallow-doctype-decl", true)
        setFeatureSafely(factory, "http://xml.org/sax/features/external-general-entities", false)
        setFeatureSafely(factory, "http://xml.org/sax/features/external-parameter-entities", false)
        setFeatureSafely(factory, "http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
        try {
            factory.isExpandEntityReferences = false
        } catch (_: Exception) {
            // Entity resolution is also blocked in parseXml below.
        }
        try {
            factory.isXIncludeAware = false
        } catch (_: Exception) {
            // Not supported by every Android XML provider.
        }
        return factory
    }

    private fun setFeatureSafely(factory: DocumentBuilderFactory, name: String, value: Boolean) {
        try {
            factory.setFeature(name, value)
        } catch (_: Exception) {
            // The explicit DOCTYPE check and entity resolver below provide the fallback.
        }
    }

    private fun parseXml(bytes: ByteArray, factory: DocumentBuilderFactory): Document {
        // XLSX package XML is UTF-8 in normal exports. Removing NUL bytes also detects
        // a DOCTYPE token in UTF-16 encoded XML before handing it to the platform parser.
        val xmlProbe = bytes.toString(Charsets.ISO_8859_1)
            .filter { it != '\u0000' }
        if (xmlProbe.contains("<!DOCTYPE", ignoreCase = true)) {
            error("فایل Excel شامل تعریف XML غیرمجاز است.")
        }
        val builder = factory.newDocumentBuilder()
        builder.setEntityResolver { _, _ -> InputSource(StringReader("")) }
        return builder.parse(bytes.inputStream())
    }

    private fun parseSharedStrings(bytes: ByteArray, factory: DocumentBuilderFactory): List<String> {
        val doc = parseXml(bytes, factory)
        val nodes = doc.getElementsByTagName("si")
        return (0 until nodes.length).map { i ->
            val item = nodes.item(i) as Element
            val texts = item.getElementsByTagName("t")
            (0 until texts.length).joinToString("") { texts.item(it).textContent }
        }
    }

    private fun columnIndex(reference: String): Int {
        val letters = reference.takeWhile { it.isLetter() }
        if (letters.isEmpty()) return -1
        return letters.fold(0) { acc, ch -> acc * 26 + (ch.uppercaseChar().code - 64) } - 1
    }

    private fun normalizeHeader(value: String): String =
        value.removePrefix("\uFEFF").trim().lowercase()

    private fun entry(zip: ZipOutputStream, name: String, value: String) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(value.toByteArray(Charsets.UTF_8))
        zip.closeEntry()
    }

    private fun xml(value: String): String = value
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;").replace("'", "&apos;")
}
