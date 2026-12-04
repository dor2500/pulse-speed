package com.dorp.pulse.engine

import com.dorp.pulse.data.ConnectionMode
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Ignore
import org.junit.Test
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Ignore("Manual live network benchmark runner")
class LiveBenchmarkRunnerTest {

    private data class RunSpec(val source: TestSource, val mode: ConnectionMode)

    @Test
    fun runAllFiftyBenchmarks() = runBlocking {
        val engine = SpeedTestEngine()
        val durationMs = 4_000L
        val specs = buildList {
            for (src in listOf(
                TestSource.CLOUDFLARE,
                TestSource.OOKLA,
                TestSource.FAST,
                TestSource.LIBRESPEED,
                TestSource.MLAB,
            )) {
                repeat(5) { add(RunSpec(src, ConnectionMode.MULTI)) }
                repeat(5) { add(RunSpec(src, ConnectionMode.SINGLE)) }
            }
        }

        val jsonArr = JSONArray()
        val csv = StringBuilder("Timestamp,Date,Source,Mode,Server,ISP,Download_Mbps,Upload_Mbps,Ping_ms,Jitter_ms,Down_Loaded_Ping_ms,Up_Loaded_Ping_ms,Bufferbloat_Grade,Down_Streams,Up_Streams,Status\n")
        val df = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

        for ((idx, spec) in specs.withIndex()) {
            val now = System.currentTimeMillis()
            val single = spec.mode == ConnectionMode.SINGLE
            println("=== [${idx + 1}/${specs.size}] ${spec.source.title} (${spec.mode.name}) ===")
            val obj = JSONObject()
                .put("index", idx + 1)
                .put("timestamp", now)
                .put("date", df.format(Date(now)))
                .put("source", spec.source.title)
                .put("sourceId", spec.source.name)
                .put("mode", spec.mode.name)

            try {
                val prepared = Sources.prepare(spec.source, null, engine)
                val ping = engine.measurePing(prepared.endpoints, count = 6) { _, _ -> }
                val down = engine.measureDownload(prepared.endpoints, durationMs, singleConnection = single) { _, _ -> }
                val up = engine.measureUpload(prepared.endpoints, durationMs, singleConnection = single) { _, _ -> }
                val grade = calculateBufferbloatGrade(ping.pingMs, down.loadedPingMs, up.loadedPingMs)

                obj.put("status", "OK")
                    .put("server", prepared.info.serverLabel)
                    .put("isp", prepared.info.isp)
                    .put("downloadMbps", String.format(Locale.US, "%.2f", down.mbps).toDouble())
                    .put("uploadMbps", String.format(Locale.US, "%.2f", up.mbps).toDouble())
                    .put("pingMs", String.format(Locale.US, "%.1f", ping.pingMs).toDouble())
                    .put("jitterMs", String.format(Locale.US, "%.1f", ping.jitterMs).toDouble())
                    .put("downLoadedPingMs", down.loadedPingMs?.let { String.format(Locale.US, "%.1f", it).toDouble() })
                    .put("upLoadedPingMs", up.loadedPingMs?.let { String.format(Locale.US, "%.1f", it).toDouble() })
                    .put("bufferbloatGrade", grade ?: "")
                    .put("downStreams", down.streams)
                    .put("upStreams", up.streams)

                println("OK [${idx + 1}/50]: ${spec.source.title} (${spec.mode.name}) down=${String.format(Locale.US, "%.2f", down.mbps)} up=${String.format(Locale.US, "%.2f", up.mbps)} ping=${String.format(Locale.US, "%.1f", ping.pingMs)} grade=$grade")

                csv.append(now).append(",")
                    .append("\"").append(df.format(Date(now))).append("\",")
                    .append("\"").append(spec.source.name).append("\",")
                    .append("\"").append(spec.mode.name).append("\",")
                    .append("\"").append(prepared.info.serverLabel.replace("\"", "\"\"")).append("\",")
                    .append("\"").append(prepared.info.isp.replace("\"", "\"\"")).append("\",")
                    .append(String.format(Locale.US, "%.2f", down.mbps)).append(",")
                    .append(String.format(Locale.US, "%.2f", up.mbps)).append(",")
                    .append(String.format(Locale.US, "%.1f", ping.pingMs)).append(",")
                    .append(String.format(Locale.US, "%.1f", ping.jitterMs)).append(",")
                    .append(down.loadedPingMs?.let { String.format(Locale.US, "%.1f", it) } ?: "").append(",")
                    .append(up.loadedPingMs?.let { String.format(Locale.US, "%.1f", it) } ?: "").append(",")
                    .append("\"").append(grade ?: "").append("\",")
                    .append(down.streams).append(",")
                    .append(up.streams).append(",")
                    .append("\"OK\"\n")
            } catch (e: Exception) {
                println("ERROR [${idx + 1}/50] in ${spec.source.title} (${spec.mode.name}): ${e.javaClass.simpleName}: ${e.message}")
                obj.put("status", "ERROR")
                    .put("error", "${e.javaClass.simpleName}: ${e.message}")
            }
            jsonArr.put(obj)
        }

        val outDir = File("../docs/benchmarks").apply { mkdirs() }
        File(outDir, "latest.json").writeText(jsonArr.toString(2))
        File(outDir, "latest.csv").writeText(csv.toString())
        println("Saved 50 benchmarks to ${outDir.absolutePath}")
    }
}
