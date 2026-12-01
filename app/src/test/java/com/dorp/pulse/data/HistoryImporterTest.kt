package com.dorp.pulse.data

import com.dorp.pulse.engine.TestSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryImporterTest {

    @Test
    fun parsesPulseCsv() {
        val csv = """
            Timestamp,Date,Source,Server,ISP,Network,Download_Mbps,Upload_Mbps,Ping_ms,Jitter_ms,Down_Loaded_Ping_ms,Up_Loaded_Ping_ms,Bufferbloat_Grade
            1731000000000,"2024-11-07 18:20:00","CLOUDFLARE","Tel Aviv","Bezeq","WIFI",912.50,104.20,8.5,1.2,14.0,18.0,"A"
        """.trimIndent()

        val res = HistoryImporter.parse(csv)
        assertEquals("Pulse CSV", res.formatName)
        assertEquals(1, res.items.size)
        val item = res.items.first()
        assertEquals(1731000000000L, item.time)
        assertEquals(912.50, item.downloadMbps, 0.01)
        assertEquals(104.20, item.uploadMbps, 0.01)
        assertEquals(8.5, item.pingMs, 0.01)
        assertEquals(1.2, item.jitterMs, 0.01)
        assertEquals("Tel Aviv", item.server)
        assertEquals("Bezeq", item.isp)
        assertEquals(NetworkKind.WIFI, item.network)
        assertEquals(TestSource.CLOUDFLARE, item.source)
        assertEquals("A", item.bufferbloatGrade)
    }

    @Test
    fun parsesOoklaMobileCsvWithKbps() {
        val csv = """
            Date,ConnType,Lat,Lon,Download,Upload,Latency,ServerName,InternalIp,ExternalIp
            "2026-11-15 14:22:10",Wifi,32.08,34.78,512000,102400,7,"Partner - Tel Aviv",192.168.1.5,1.2.3.4
            "2026-11-14 09:10:00",Lte,32.08,34.78,84500,21300,24,"Cellcom - Haifa",10.0.0.2,5.6.7.8
        """.trimIndent()

        val res = HistoryImporter.parse(csv)
        assertEquals("Speedtest (Ookla) CSV", res.formatName)
        assertEquals(2, res.items.size)
        assertEquals(512.0, res.items[0].downloadMbps, 0.01)
        assertEquals(102.4, res.items[0].uploadMbps, 0.01)
        assertEquals(NetworkKind.WIFI, res.items[0].network)
        assertEquals(TestSource.OOKLA, res.items[0].source)
        assertEquals("Partner - Tel Aviv", res.items[0].server)

        assertEquals(84.5, res.items[1].downloadMbps, 0.01)
        assertEquals(NetworkKind.CELLULAR, res.items[1].network)
    }

    @Test
    fun parsesOoklaCliCsvBytesPerSec() {
        val csv = """
            "server name","server id","idle latency","idle jitter","packet loss","download","upload","download bytes","upload bytes","share url"
            "Bezeq - Tel Aviv","1234","6.5","0.8","0","62500000","12500000","750000000","150000000","https://www.speedtest.net/result/c/abc"
        """.trimIndent()

        val res = HistoryImporter.parse(csv)
        assertEquals("Ookla Speedtest CLI CSV", res.formatName)
        assertEquals(1, res.items.size)
        val item = res.items.first()
        assertEquals(500.0, item.downloadMbps, 0.01)
        assertEquals(100.0, item.uploadMbps, 0.01)
        assertEquals(6.5, item.pingMs, 0.01)
        assertEquals(0.8, item.jitterMs, 0.01)
        assertEquals(TestSource.OOKLA, item.source)
    }

    @Test
    fun parsesOoklaCliJsonl() {
        val jsonl = """
            {"type":"result","timestamp":"2026-11-15T12:00:00Z","ping":{"jitter":1.1,"latency":9.4},"download":{"bandwidth":100000000},"upload":{"bandwidth":25000000},"isp":"Partner","interface":{"name":"eth0"},"server":{"name":"Partner","location":"Tel Aviv"}}
            {"type":"result","timestamp":"2026-11-14T12:00:00Z","ping":{"jitter":2.0,"latency":11.0},"download":{"bandwidth":50000000},"upload":{"bandwidth":10000000},"isp":"Partner","interface":{"name":"wlan0"},"server":{"name":"Bezeq","location":"Haifa"}}
        """.trimIndent()

        val res = HistoryImporter.parse(jsonl)
        assertEquals(2, res.items.size)
        assertEquals(800.0, res.items[0].downloadMbps, 0.01)
        assertEquals(200.0, res.items[0].uploadMbps, 0.01)
        assertEquals(NetworkKind.ETHERNET, res.items[0].network)
        assertEquals("Partner · Tel Aviv", res.items[0].server)
        assertEquals(NetworkKind.WIFI, res.items[1].network)
    }

    @Test
    fun parsesSpeedtestCliCsvBps() {
        val csv = """
            Server ID,Sponsor,Server Name,Timestamp,Distance,Ping,Download,Upload,Share,IP Address
            4567,Bezeq,Tel Aviv,2026-11-10T10:15:30.123456Z,12.4,9.2,350000000,75000000,,1.2.3.4
        """.trimIndent()

        val res = HistoryImporter.parse(csv)
        assertEquals("speedtest-cli CSV", res.formatName)
        assertEquals(1, res.items.size)
        assertEquals(350.0, res.items.first().downloadMbps, 0.01)
        assertEquals(75.0, res.items.first().uploadMbps, 0.01)
        assertTrue(res.items.first().time > 1700000000000L)
    }
}
