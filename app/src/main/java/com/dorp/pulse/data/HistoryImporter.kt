package com.dorp.pulse.data

import com.dorp.pulse.engine.TestSource
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

data class ImportParseResult(
    val items: List<TestResult>,
    val formatName: String,
    val skippedRows: Int = 0,
)

/**
 * Parses speed test history from official Speedtest (Ookla) mobile/web CSV exports,
 * Ookla Speedtest CLI (CSV/JSON/JSONL), community speedtest-cli CSV, Pulse CSV/JSON,
 * and generic speed-test CSV/TSV tables.
 */
object HistoryImporter {

    private enum class SpeedUnitScale { MBPS, KBPS, BPS, BYTES_PER_SEC, AUTO }

    fun parse(raw: String): ImportParseResult {
        val cleaned = raw.trimStart('\uFEFF').trim()
        if (cleaned.isEmpty()) return ImportParseResult(emptyList(), "Empty", 0)

        if (cleaned.startsWith("[") || cleaned.startsWith("{")) {
            val jsonResult = parseJson(cleaned)
            if (jsonResult.items.isNotEmpty()) return jsonResult
        }

        return parseDelimited(cleaned)
    }

    private fun parseJson(text: String): ImportParseResult {
        val objects = mutableListOf<JSONObject>()
        var skipped = 0
        runCatching {
            if (text.startsWith("[")) {
                val arr = JSONArray(text)
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i)
                    if (o != null) objects.add(o) else skipped++
                }
            } else {
                // Single JSON object or JSONL (one JSON object per line)
                val single = runCatching { JSONObject(text) }.getOrNull()
                if (single != null && !text.contains("\n{")) {
                    objects.add(single)
                } else {
                    text.lineSequence()
                        .map { it.trim() }
                        .filter { it.startsWith("{") }
                        .forEach { line ->
                            val o = runCatching { JSONObject(line) }.getOrNull()
                            if (o != null) objects.add(o) else skipped++
                        }
                }
            }
        }
        if (objects.isEmpty()) return ImportParseResult(emptyList(), "JSON", skipped)

        val isPulseJson = objects.first().has("t") && objects.first().has("d")
        val formatName = if (isPulseJson) "Pulse JSON" else "Speedtest JSON"
        val usedTimes = HashSet<Long>()
        val results = mutableListOf<TestResult>()

        for ((idx, o) in objects.withIndex()) {
            val parsed = if (isPulseJson) parsePulseJsonObject(o) else parseGenericJsonObject(o, idx)
            if (parsed != null) {
                results.add(ensureUniqueTime(parsed, usedTimes))
            } else {
                skipped++
            }
        }

        return ImportParseResult(
            items = results.sortedByDescending { it.time },
            formatName = formatName,
            skippedRows = skipped,
        )
    }

    private fun parsePulseJsonObject(o: JSONObject): TestResult? {
        val time = o.optLong("t", -1L).takeIf { it > 0 } ?: return null
        val down = o.optDouble("d", Double.NaN).takeIf { !it.isNaN() } ?: return null
        val up = o.optDouble("u", 0.0).takeIf { !it.isNaN() } ?: 0.0
        val ping = o.optDouble("p", 0.0).takeIf { !it.isNaN() } ?: 0.0
        return TestResult(
            time = time,
            downloadMbps = down,
            uploadMbps = up,
            pingMs = ping,
            jitterMs = o.optDouble("j", 0.0).takeIf { !it.isNaN() } ?: 0.0,
            isp = o.optString("isp"),
            server = o.optString("srv"),
            network = parseNetwork(o.optString("net")),
            source = parseSource(o.optString("src"), TestSource.CLOUDFLARE),
            downLoadedPingMs = if (o.has("dlp")) o.optDouble("dlp") else null,
            upLoadedPingMs = if (o.has("ulp")) o.optDouble("ulp") else null,
            bufferbloatGrade = if (o.has("bbg")) o.optString("bbg").takeIf { it.isNotBlank() } else null,
            details = TestDetails.fromJson(o.optJSONObject("x")),
        )
    }

    private fun parseGenericJsonObject(o: JSONObject, index: Int): TestResult? {
        // Ookla Speedtest CLI JSON: {"type":"result","timestamp":"...","ping":{"jitter":...,"latency":...},"download":{"bandwidth":...},"upload":{"bandwidth":...},...}
        val pingObj = o.optJSONObject("ping")
        val downObj = o.optJSONObject("download")
        val upObj = o.optJSONObject("upload")
        val serverObj = o.optJSONObject("server")

        val downMbps = when {
            downObj != null && downObj.has("bandwidth") -> downObj.optDouble("bandwidth", 0.0) * 8.0 / 1_000_000.0
            o.has("downloadMbps") -> o.optDouble("downloadMbps", 0.0)
            o.has("download_mbps") -> o.optDouble("download_mbps", 0.0)
            o.has("download") -> normalizeSpeed(o.optDouble("download", Double.NaN), SpeedUnitScale.AUTO)
            else -> Double.NaN
        }
        if (downMbps.isNaN() || downMbps < 0.0) return null

        val upMbps = when {
            upObj != null && upObj.has("bandwidth") -> upObj.optDouble("bandwidth", 0.0) * 8.0 / 1_000_000.0
            o.has("uploadMbps") -> o.optDouble("uploadMbps", 0.0)
            o.has("upload_mbps") -> o.optDouble("upload_mbps", 0.0)
            o.has("upload") -> normalizeSpeed(o.optDouble("upload", 0.0), SpeedUnitScale.AUTO)
            else -> 0.0
        }.let { if (it.isNaN()) 0.0 else it }

        val pingMs = when {
            pingObj != null -> pingObj.optDouble("latency", 0.0)
            o.has("pingMs") -> o.optDouble("pingMs", 0.0)
            o.has("ping") -> o.optDouble("ping", 0.0)
            o.has("latency") -> o.optDouble("latency", 0.0)
            else -> 0.0
        }.let { if (it.isNaN()) 0.0 else it }

        val jitterMs = when {
            pingObj != null -> pingObj.optDouble("jitter", 0.0)
            o.has("jitterMs") -> o.optDouble("jitterMs", 0.0)
            o.has("jitter") -> o.optDouble("jitter", 0.0)
            else -> 0.0
        }.let { if (it.isNaN()) 0.0 else it }

        val timeStr = o.optString("timestamp").ifBlank { o.optString("date").ifBlank { o.optString("time") } }
        val time = parseTimestamp(timeStr) ?: (System.currentTimeMillis() - index * 1000L)

        val serverName = when {
            serverObj != null -> listOfNotNull(
                serverObj.optString("name").takeIf { it.isNotBlank() },
                serverObj.optString("location").takeIf { it.isNotBlank() },
            ).joinToString(" · ")
            else -> o.optString("server").ifBlank { o.optString("serverName") }
        }

        val isp = o.optString("isp")
        val ifaceObj = o.optJSONObject("interface")
        val netRaw = o.optString("network")
            .ifBlank { o.optString("connType") }
            .ifBlank { ifaceObj?.optString("name").orEmpty() }

        val defaultSource = if (downObj != null && downObj.has("bandwidth")) TestSource.OOKLA else TestSource.CLOUDFLARE
        val source = parseSource(o.optString("source"), defaultSource)

        return TestResult(
            time = time,
            downloadMbps = downMbps,
            uploadMbps = upMbps,
            pingMs = pingMs,
            jitterMs = jitterMs,
            isp = isp,
            server = serverName,
            network = parseNetwork(netRaw),
            source = source,
        )
    }

    private fun parseDelimited(text: String): ImportParseResult {
        val lines = splitCsvRecords(text).filter { it.isNotBlank() }
        if (lines.size < 2) return ImportParseResult(emptyList(), "CSV", lines.size)

        val headerLine = lines.first()
        val delimiter = detectDelimiter(headerLine)
        val headers = parseCsvRow(headerLine, delimiter).map { normalizeHeader(it) }

        val isPulseCsv = headers.contains("downloadmbps") && headers.contains("timestamp") && headers.contains("source")
        val isOoklaCliCsv = (headers.contains("idlelatency") || headers.contains("latency")) && headers.contains("download") && headers.contains("downloadbytes")
        val isSpeedtestCliCsv = headers.contains("serverid") && headers.contains("sponsor") && headers.contains("servername")
        val isOoklaMobileCsv = (headers.contains("conntype") || headers.contains("connectiontype")) &&
            (headers.contains("download") || headers.contains("downloadspeed"))

        val formatName = when {
            isPulseCsv -> "Pulse CSV"
            isOoklaCliCsv -> "Ookla Speedtest CLI CSV"
            isSpeedtestCliCsv -> "speedtest-cli CSV"
            isOoklaMobileCsv -> "Speedtest (Ookla) CSV"
            else -> "CSV / Table"
        }

        val idxTime = findCol(headers, "timestamp", "date", "time", "datetime", "testdate", "createdat")
        val idxDown = findCol(headers, "downloadmbps", "downloadspeed", "download", "downmbps", "down", "dl", "rx")
        val idxUp = findCol(headers, "uploadmbps", "uploadspeed", "upload", "upmbps", "up", "ul", "tx")
        val idxPing = findCol(headers, "pingms", "idlelatency", "ping", "latency", "latencymsec", "rtt")
        val idxJitter = findCol(headers, "jitterms", "idlejitter", "jitter")
        val idxServer = findCol(headers, "server", "servername", "serverlocation", "sponsor", "host")
        val idxIsp = findCol(headers, "isp", "provider", "operator", "carrier")
        val idxNet = findCol(headers, "network", "conntype", "connectiontype", "connection", "type", "interface")
        val idxSource = findCol(headers, "source", "src")
        val idxDlp = findCol(headers, "downloadedpingms")
        val idxUlp = findCol(headers, "uploadedpingms")
        val idxBbg = findCol(headers, "bufferbloatgrade")

        if (idxDown < 0) return ImportParseResult(emptyList(), formatName, lines.size - 1)

        val rawHeaderNames = parseCsvRow(headerLine, delimiter).map { it.lowercase(Locale.US) }
        val downRawHeader = rawHeaderNames.getOrElse(idxDown) { "" }
        val explicitScale = when {
            isOoklaCliCsv -> SpeedUnitScale.BYTES_PER_SEC
            isSpeedtestCliCsv -> SpeedUnitScale.BPS
            downRawHeader.contains("mbps") -> SpeedUnitScale.MBPS
            downRawHeader.contains("kbps") -> SpeedUnitScale.KBPS
            downRawHeader.contains("bps") -> SpeedUnitScale.BPS
            else -> SpeedUnitScale.AUTO
        }

        val parsedRows = lines.drop(1).map { parseCsvRow(it, delimiter) }

        // For AUTO unit detection, inspect the median download value across the file
        val effectiveScale = if (explicitScale == SpeedUnitScale.AUTO) {
            val sampleDownloads = parsedRows.mapNotNull { row ->
                parseNumber(row.getOrNull(idxDown))?.takeIf { it > 0 }
            }.sorted()
            val median = sampleDownloads.getOrNull(sampleDownloads.size / 2) ?: 0.0
            when {
                median > 1_000_000.0 -> SpeedUnitScale.BPS
                median > 15_000.0 -> SpeedUnitScale.KBPS
                else -> SpeedUnitScale.MBPS
            }
        } else {
            explicitScale
        }

        val defaultSource = if (isOoklaCliCsv || isSpeedtestCliCsv || isOoklaMobileCsv) TestSource.OOKLA else TestSource.CLOUDFLARE
        val usedTimes = HashSet<Long>()
        val results = mutableListOf<TestResult>()
        var skipped = 0

        for ((rowIdx, row) in parsedRows.withIndex()) {
            val downRaw = parseNumber(row.getOrNull(idxDown))
            if (downRaw == null || downRaw < 0.0) {
                skipped++
                continue
            }
            val downMbps = normalizeSpeed(downRaw, effectiveScale)
            val upRaw = if (idxUp >= 0) parseNumber(row.getOrNull(idxUp)) ?: 0.0 else 0.0
            val upMbps = normalizeSpeed(upRaw, effectiveScale)
            val pingMs = if (idxPing >= 0) parseNumber(row.getOrNull(idxPing)) ?: 0.0 else 0.0
            val jitterMs = if (idxJitter >= 0) parseNumber(row.getOrNull(idxJitter)) ?: 0.0 else 0.0
            val server = if (idxServer >= 0) row.getOrNull(idxServer)?.trim().orEmpty() else ""
            val isp = if (idxIsp >= 0) row.getOrNull(idxIsp)?.trim().orEmpty() else ""
            val net = if (idxNet >= 0) parseNetwork(row.getOrNull(idxNet).orEmpty()) else NetworkKind.OTHER
            val source = if (idxSource >= 0) parseSource(row.getOrNull(idxSource).orEmpty(), defaultSource) else defaultSource
            val dlp = if (idxDlp >= 0) row.getOrNull(idxDlp)?.trim()?.toDoubleOrNull() else null
            val ulp = if (idxUlp >= 0) row.getOrNull(idxUlp)?.trim()?.toDoubleOrNull() else null
            val bbg = if (idxBbg >= 0) row.getOrNull(idxBbg)?.trim()?.takeIf { it.isNotBlank() } else null

            val timeStr = if (idxTime >= 0) row.getOrNull(idxTime)?.trim().orEmpty() else ""
            val time = parseTimestamp(timeStr) ?: (System.currentTimeMillis() - rowIdx * 1000L)

            results.add(
                ensureUniqueTime(
                    TestResult(
                        time = time,
                        downloadMbps = downMbps,
                        uploadMbps = upMbps,
                        pingMs = pingMs,
                        jitterMs = jitterMs,
                        isp = isp,
                        server = server,
                        network = net,
                        source = source,
                        downLoadedPingMs = dlp,
                        upLoadedPingMs = ulp,
                        bufferbloatGrade = bbg,
                    ),
                    usedTimes,
                )
            )
        }

        return ImportParseResult(
            items = results.sortedByDescending { it.time },
            formatName = formatName,
            skippedRows = skipped,
        )
    }

    private fun parseNumber(raw: String?): Double? {
        val s = raw?.trim() ?: return null
        if (s.isEmpty()) return null
        val cleaned = s.replace(Regex("(?i)\\s*(mbps|kbps|bps|ms|mbit/s)\\s*$"), "")
            .replace(",", "")
            .trim()
        return cleaned.toDoubleOrNull()
    }

    private fun normalizeSpeed(value: Double, scale: SpeedUnitScale): Double = when (scale) {
        SpeedUnitScale.MBPS -> value
        SpeedUnitScale.KBPS -> value / 1000.0
        SpeedUnitScale.BPS -> value / 1_000_000.0
        SpeedUnitScale.BYTES_PER_SEC -> value * 8.0 / 1_000_000.0
        SpeedUnitScale.AUTO -> when {
            value > 1_000_000.0 -> value / 1_000_000.0
            value > 15_000.0 -> value / 1000.0
            else -> value
        }
    }

    private fun ensureUniqueTime(r: TestResult, used: MutableSet<Long>): TestResult {
        var t = r.time
        while (!used.add(t)) t++
        return if (t == r.time) r else r.copy(time = t)
    }

    private fun normalizeHeader(raw: String): String =
        raw.trim().lowercase(Locale.US).replace(Regex("[^a-z0-9]"), "")

    private fun findCol(headers: List<String>, vararg candidates: String): Int {
        for (c in candidates) {
            val idx = headers.indexOf(c)
            if (idx >= 0) return idx
        }
        return -1
    }

    private fun detectDelimiter(headerLine: String): Char {
        val tabs = headerLine.count { it == '\t' }
        val semis = headerLine.count { it == ';' }
        val commas = headerLine.count { it == ',' }
        return when {
            tabs >= commas && tabs >= semis && tabs > 0 -> '\t'
            semis > commas && semis > 0 -> ';'
            else -> ','
        }
    }

    private fun splitCsvRecords(text: String): List<String> {
        val records = mutableListOf<String>()
        val current = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '"') {
                inQuotes = !inQuotes
                current.append(c)
            } else if ((c == '\n' || c == '\r') && !inQuotes) {
                if (c == '\r' && i + 1 < text.length && text[i + 1] == '\n') i++
                records.add(current.toString())
                current.setLength(0)
            } else {
                current.append(c)
            }
            i++
        }
        if (current.isNotEmpty()) records.add(current.toString())
        return records
    }

    private fun parseCsvRow(line: String, delimiter: Char): List<String> {
        val cols = mutableListOf<String>()
        val sb = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < line.length) {
            val c = line[i]
            if (c == '"') {
                if (inQuotes && i + 1 < line.length && line[i + 1] == '"') {
                    sb.append('"')
                    i++
                } else {
                    inQuotes = !inQuotes
                }
            } else if (c == delimiter && !inQuotes) {
                cols.add(sb.toString())
                sb.setLength(0)
            } else {
                sb.append(c)
            }
            i++
        }
        cols.add(sb.toString())
        return cols
    }

    private fun parseNetwork(raw: String): NetworkKind {
        val s = raw.trim().lowercase(Locale.US)
        return when {
            s.contains("wifi") || s.contains("wi-fi") || s.contains("wlan") -> NetworkKind.WIFI
            s.contains("cell") || s.contains("lte") || s.contains("5g") || s.contains("4g") ||
                s.contains("3g") || s.contains("mobile") || s == "nr" -> NetworkKind.CELLULAR
            s.contains("eth") || s.contains("lan") || s.contains("wired") -> NetworkKind.ETHERNET
            s.contains("vpn") -> NetworkKind.VPN
            else -> NetworkKind.OTHER
        }
    }

    private fun parseSource(raw: String, fallback: TestSource): TestSource {
        val s = raw.trim().uppercase(Locale.US)
        return TestSource.entries.firstOrNull { it.name == s || it.title.uppercase(Locale.US) == s } ?: fallback
    }

    private val DATE_FORMATS = listOf(
        "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'" to true,
        "yyyy-MM-dd'T'HH:mm:ss'Z'" to true,
        "yyyy-MM-dd'T'HH:mm:ssXXX" to false,
        "yyyy-MM-dd'T'HH:mm:ss.SSSXXX" to false,
        "yyyy-MM-dd HH:mm:ss" to false,
        "yyyy-MM-dd HH:mm" to false,
        "yyyy/MM/dd HH:mm:ss" to false,
        "MM/dd/yyyy HH:mm:ss" to false,
        "dd/MM/yyyy HH:mm:ss" to false,
        "MM/dd/yyyy h:mm:ss a" to false,
        "MM/dd/yyyy h:mm a" to false,
        "MMM d, yyyy h:mm a" to false,
        "yyyy-MM-dd" to false,
    )

    internal fun parseTimestamp(raw: String): Long? {
        val s = raw.trim()
        if (s.isEmpty()) return null

        s.toLongOrNull()?.let { num ->
            return if (num < 10_000_000_000L) num * 1000L else num
        }

        // Normalize fractional seconds longer than 3 digits (e.g. .123456Z -> .123Z)
        val normalized = s.replace(Regex("\\.(\\d{3})\\d+"), ".$1")
        for ((pattern, utc) in DATE_FORMATS) {
            val df = SimpleDateFormat(pattern, Locale.US).apply {
                isLenient = false
                if (utc) timeZone = TimeZone.getTimeZone("UTC")
            }
            val parsed = runCatching { df.parse(normalized)?.time }.getOrNull()
            if (parsed != null) return parsed
        }
        return null
    }
}
