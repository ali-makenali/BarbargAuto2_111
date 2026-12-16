package ir.barbarg.auto.data

import org.json.JSONObject
import org.json.JSONArray
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

/** Minimal standards-compliant XLSX codec: one Records worksheet with type/key/data_json columns. */
object ExcelWorkbook {
    data class Record(val type: String, val key: String, val data: JSONObject)

    private val allowedTypes = setOf("vehicle", "driver", "cargo", "route", "sender", "receiver")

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
        val files = mutableMapOf<String, ByteArray>()
        ZipInputStream(input).use { zip ->
            while (true) {
                val item = zip.nextEntry ?: break
                if (item.name == "xl/worksheets/sheet1.xml" || item.name == "xl/sharedStrings.xml") {
                    files[item.name] = zip.readBytes()
                }
            }
        }
        val sheet = files["xl/worksheets/sheet1.xml"] ?: error("برگه Records در فایل Excel پیدا نشد.")
        val factory = DocumentBuilderFactory.newInstance().apply {
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            setFeature("http://xml.org/sax/features/external-general-entities", false)
            setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        }
        val doc = factory.newDocumentBuilder().parse(sheet.inputStream())
        val shared = files["xl/sharedStrings.xml"]?.let { parseSharedStrings(it, factory) } ?: emptyList()
        val rows = doc.getElementsByTagName("row")
        val result = mutableListOf<Record>()
        for (ri in 1 until rows.length) {
            val row = rows.item(ri) as Element
            val cells = row.getElementsByTagName("c")
            val values = mutableMapOf<Int, String>()
            for (ci in 0 until cells.length) {
                val cell = cells.item(ci) as Element
                val ref = cell.getAttribute("r")
                val col = ref.takeWhile { it.isLetter() }.fold(0) { acc, ch -> acc * 26 + (ch.uppercaseChar().code - 64) } - 1
                val type = cell.getAttribute("t")
                val value = when (type) {
                    "inlineStr" -> cell.getElementsByTagName("t").item(0)?.textContent.orEmpty()
                    "s" -> shared.getOrNull(cell.getElementsByTagName("v").item(0)?.textContent?.toIntOrNull() ?: -1).orEmpty()
                    else -> cell.getElementsByTagName("v").item(0)?.textContent.orEmpty()
                }
                if (col >= 0) values[col] = value
            }
            val type = values[0].orEmpty()
            val key = values[1].orEmpty()
            val json = values[2].orEmpty()
            if (type !in allowedTypes || key.isBlank()) continue
            val data = JSONObject(json)
            result.add(Record(type, key, data))
        }
        return result
    }

    private fun parseSharedStrings(bytes: ByteArray, factory: DocumentBuilderFactory): List<String> {
        val doc = factory.newDocumentBuilder().parse(bytes.inputStream())
        val nodes = doc.getElementsByTagName("si")
        return (0 until nodes.length).map { i ->
            val item = nodes.item(i) as Element
            val texts = item.getElementsByTagName("t")
            (0 until texts.length).joinToString("") { texts.item(it).textContent }
        }
    }

    private fun entry(zip: ZipOutputStream, name: String, value: String) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(value.toByteArray(Charsets.UTF_8))
        zip.closeEntry()
    }

    private fun xml(value: String): String = value
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;").replace("'", "&apos;")
}
