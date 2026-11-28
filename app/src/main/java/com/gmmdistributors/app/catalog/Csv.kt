package com.gmmdistributors.app.catalog

/**
 * Small RFC 4180 CSV reader (no library, keeps the APK small).
 *
 * Handles what Excel / Google Sheets / LibreOffice actually produce:
 * - UTF-8 with or without a BOM (Excel adds one; Bengali text must stay UTF-8)
 * - quoted fields with commas, double quotes ("") and line breaks inside
 * - CRLF or LF line endings, trailing empty lines, trailing spaces after a closing quote
 *
 * Rows are returned as header-name -> value maps (header names trimmed and lower-cased),
 * so columns can be in any order and new optional columns never break old app versions.
 */
object Csv {

    class CsvError(message: String) : Exception(message)

    /** A parsed sheet: lower-cased header names plus data rows (1-based [lineOf] for error messages). */
    class Table(val header: List<String>, val rows: List<Map<String, String>>, private val lines: List<Int>) {
        fun lineOf(rowIndex: Int): Int = lines.getOrElse(rowIndex) { 0 }
        fun has(column: String): Boolean = column in header
    }

    fun parse(text: String): Table {
        val records = records(text.removePrefix("\uFEFF"))
        if (records.isEmpty()) throw CsvError("The file is empty (no header row).")
        val header = records[0].second.map { it.trim().lowercase() }
        if (header.any { it.isEmpty() }) throw CsvError("The header row has an empty column name.")
        header.groupBy { it }.filter { it.value.size > 1 }.keys.firstOrNull()?.let {
            throw CsvError("Column \"$it\" appears twice in the header row.")
        }
        val rows = ArrayList<Map<String, String>>()
        val lines = ArrayList<Int>()
        for ((line, fields) in records.drop(1)) {
            if (fields.all { it.isBlank() }) continue  // blank line / row of empty cells from a spreadsheet
            if (fields.size > header.size && fields.drop(header.size).any { it.isNotBlank() }) {
                throw CsvError("Line $line has ${fields.size} values but the header has ${header.size} columns (a comma inside text must be in \"quotes\").")
            }
            val row = LinkedHashMap<String, String>(header.size)
            header.forEachIndexed { i, name -> row[name] = fields.getOrElse(i) { "" }.trim() }
            rows.add(row)
            lines.add(line)
        }
        return Table(header, rows, lines)
    }

    /** Splits text into records; each record carries the line number where it starts. */
    private fun records(s: String): List<Pair<Int, List<String>>> {
        val out = ArrayList<Pair<Int, List<String>>>()
        var fields = ArrayList<String>()
        val cur = StringBuilder()
        var i = 0
        var line = 1
        var recordLine = 1
        var quoted = false       // inside "..."
        var afterQuote = false   // a closing quote was seen; only spaces / separator may follow
        val n = s.length
        while (i < n) {
            val c = s[i]
            if (quoted) {
                when {
                    c == '"' && i + 1 < n && s[i + 1] == '"' -> { cur.append('"'); i++ }
                    c == '"' -> { quoted = false; afterQuote = true }
                    else -> { if (c == '\n') line++; cur.append(c) }
                }
            } else {
                when (c) {
                    ',' -> { fields.add(cur.toString()); cur.setLength(0); afterQuote = false }
                    '\r' -> Unit
                    '\n' -> {
                        fields.add(cur.toString()); cur.setLength(0); afterQuote = false
                        out.add(recordLine to fields); fields = ArrayList()
                        line++; recordLine = line
                    }
                    '"' -> {
                        if (cur.isNotBlank() || afterQuote) throw CsvError("Line $line: a quote (\") in the middle of a value. Put the whole value in quotes and write \"\" for a quote inside.")
                        cur.setLength(0); quoted = true
                    }
                    else -> {
                        if (afterQuote && !c.isWhitespace()) throw CsvError("Line $line: text after a closing quote.")
                        if (!afterQuote) cur.append(c)
                    }
                }
            }
            i++
        }
        if (quoted) throw CsvError("Line $recordLine: a quoted value is never closed (missing \").")
        if (cur.isNotEmpty() || fields.isNotEmpty()) { fields.add(cur.toString()); out.add(recordLine to fields) }
        return out
    }

    /** Quotes a value only when needed (used by tests and by the export on the phone, if ever). */
    fun escape(v: String): String =
        if (v.any { it == ',' || it == '"' || it == '\n' || it == '\r' } || v != v.trim()) "\"" + v.replace("\"", "\"\"") + "\"" else v
}
