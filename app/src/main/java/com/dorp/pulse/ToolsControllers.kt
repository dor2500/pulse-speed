package com.dorp.pulse

import android.app.Application
import android.content.Context
import com.dorp.pulse.engine.AccessPoint
import com.dorp.pulse.engine.DnsAnswer
import com.dorp.pulse.engine.DnsBenchmark
import com.dorp.pulse.engine.DnsClient
import com.dorp.pulse.engine.DnsType
import com.dorp.pulse.engine.Hop
import com.dorp.pulse.engine.NetInfo
import com.dorp.pulse.engine.NetInfoReader
import com.dorp.pulse.engine.OpenPort
import com.dorp.pulse.engine.PortScanner
import com.dorp.pulse.engine.PublicIp
import com.dorp.pulse.engine.Resolver
import com.dorp.pulse.engine.ResolverScore
import com.dorp.pulse.engine.Traceroute
import com.dorp.pulse.engine.WakeOnLan
import com.dorp.pulse.engine.Whois
import com.dorp.pulse.engine.WhoisInfo
import com.dorp.pulse.engine.WifiScanner
import com.dorp.pulse.engine.currentSubnet
import com.dorp.pulse.engine.ipString
import com.dorp.pulse.engine.localTargets
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/** Base for the one-shot tools: one job at a time, cancelled by stop() or by starting again. */
abstract class ToolController<S>(initial: S, protected val scope: CoroutineScope) {
    protected val _state = MutableStateFlow(initial)
    val state: StateFlow<S> = _state.asStateFlow()
    protected var job: Job? = null
    protected var runId = 0

    protected fun launchJob(block: suspend (id: Int) -> Unit) {
        job?.cancel()
        val id = ++runId
        job = scope.launch {
            try { block(id) } catch (e: CancellationException) { throw e } catch (e: Exception) { android.util.Log.w("PulseTools", "tool failed", e); onError(id, e) } finally { onFinished(id) }
        }
    }
    protected open fun onError(id: Int, e: Exception) {}
    protected open fun onFinished(id: Int) {}
    open fun stop() { runId++; job?.cancel(); job = null; onFinished(runId) }
}

// ---------------------------------------------------------------- Traceroute

data class TraceState(val host: String = "google.com", val running: Boolean = false, val hops: List<Hop> = emptyList(), val error: Boolean = false)

class TraceController(scope: CoroutineScope) : ToolController<TraceState>(TraceState(), scope) {
    fun setHost(h: String) = _state.update { it.copy(host = h) }
    fun start() {
        val host = _state.value.host.trim().ifEmpty { return }
        _state.update { it.copy(running = true, hops = emptyList(), error = false) }
        launchJob { id -> Traceroute.run(host).collect { hop -> if (id == runId) _state.update { it.copy(hops = it.hops + hop) } } }
    }
    override fun onError(id: Int, e: Exception) { if (id == runId) _state.update { it.copy(error = true) } }
    override fun onFinished(id: Int) { if (id == runId) _state.update { it.copy(running = false) } }
}

// ---------------------------------------------------------------- DNS lookup

data class DnsLookupState(
    val name: String = "example.com",
    val type: DnsType = DnsType.A,
    /** "system" = the network's own resolver, otherwise an IP. */
    val server: String = "system",
    val customServer: String = "",
    val loading: Boolean = false,
    val answer: DnsAnswer? = null,
    val error: String? = null,
)

class DnsLookupController(private val app: Application, scope: CoroutineScope) : ToolController<DnsLookupState>(DnsLookupState(), scope) {
    fun setName(v: String) = _state.update { it.copy(name = v) }
    fun setType(v: DnsType) = _state.update { it.copy(type = v) }
    fun setServer(v: String) = _state.update { it.copy(server = v) }
    fun setCustom(v: String) = _state.update { it.copy(customServer = v) }

    fun lookup() {
        val s = _state.value
        val server = when (s.server) {
            "system" -> localTargets(app).dns.firstOrNull { ':' !in it } ?: localTargets(app).dns.firstOrNull() ?: "1.1.1.1"
            "custom" -> s.customServer.trim().ifEmpty { return }
            else -> s.server
        }
        var name = s.name.trim().removePrefix("https://").removePrefix("http://").substringBefore('/').ifEmpty { return }
        if (s.type == DnsType.PTR) name = DnsClient.reverseName(name) ?: name
        _state.update { it.copy(loading = true, error = null, answer = null) }
        launchJob { id ->
            val a = DnsClient.query(server, name, s.type)
            if (id == runId) _state.update { it.copy(answer = a) }
        }
    }
    override fun onError(id: Int, e: Exception) { if (id == runId) _state.update { it.copy(error = e.message ?: "error") } }
    override fun onFinished(id: Int) { if (id == runId) _state.update { it.copy(loading = false) } }
}

// ---------------------------------------------------------------- DNS benchmark

data class DnsBenchState(val running: Boolean = false, val done: Int = 0, val total: Int = 0, val scores: List<ResolverScore> = emptyList())

class DnsBenchController(private val app: Application, scope: CoroutineScope) : ToolController<DnsBenchState>(DnsBenchState(), scope) {
    fun start() {
        val network = localTargets(app).dns.filter { ':' !in it }.distinct().map { Resolver("Network DNS", it) }
        val list = (network + DnsBenchmark.PUBLIC).distinctBy { it.ip }
        _state.value = DnsBenchState(running = true, total = list.size)
        launchJob { id ->
            coroutineScope { list.map { r ->
                async {
                    val s = DnsBenchmark.score(r)
                    if (id == runId) _state.update { st ->
                        st.copy(done = st.done + 1, scores = (st.scores + s).sortedWith(compareBy({ it.medianMs == null }, { it.medianMs ?: 0.0 })))
                    }
                }
            }.awaitAll() }
        }
    }
    override fun onFinished(id: Int) { if (id == runId) _state.update { it.copy(running = false) } }
}

// ---------------------------------------------------------------- Port scanner

enum class PortPreset { COMMON, WELL_KNOWN, CUSTOM }

data class PortScanState(
    val host: String = "",
    val preset: PortPreset = PortPreset.COMMON,
    val custom: String = "1-1024",
    val running: Boolean = false,
    val done: Int = 0,
    val total: Int = 0,
    val open: List<OpenPort> = emptyList(),
    val error: Boolean = false,
    val finished: Boolean = false,
)

class PortScanController(private val app: Application, scope: CoroutineScope) : ToolController<PortScanState>(PortScanState(), scope) {
    init { _state.update { it.copy(host = localTargets(app).gateway ?: "") } }
    fun setHost(v: String) = _state.update { it.copy(host = v) }
    fun setPreset(v: PortPreset) = _state.update { it.copy(preset = v) }
    fun setCustom(v: String) = _state.update { it.copy(custom = v) }

    fun start() {
        val s = _state.value
        val host = s.host.trim().ifEmpty { return }
        val ports = when (s.preset) {
            PortPreset.COMMON -> PortScanner.COMMON
            PortPreset.WELL_KNOWN -> (1..1024).toList()
            PortPreset.CUSTOM -> PortScanner.parse(s.custom) ?: run { _state.update { it.copy(error = true) }; return }
        }
        _state.update { it.copy(running = true, done = 0, total = ports.size, open = emptyList(), error = false, finished = false) }
        launchJob { id ->
            PortScanner.scan(host, ports).collect { e ->
                if (id != runId) return@collect
                when (e) {
                    is PortScanner.Event.Progress -> _state.update { it.copy(done = e.done) }
                    is PortScanner.Event.Open -> _state.update { it.copy(open = (it.open + e.port).sortedBy { p -> p.port }) }
                }
            }
            if (id == runId) _state.update { it.copy(finished = true) }
        }
    }
    override fun onError(id: Int, e: Exception) { if (id == runId) _state.update { it.copy(error = true) } }
    override fun onFinished(id: Int) { if (id == runId) _state.update { it.copy(running = false) } }
}

// ---------------------------------------------------------------- Network info

data class NetInfoState(val info: NetInfo? = null, val public: PublicIp? = null, val loadingPublic: Boolean = false)

class NetInfoController(private val app: Application, scope: CoroutineScope) : ToolController<NetInfoState>(NetInfoState(), scope) {
    fun refresh() {
        _state.update { it.copy(info = NetInfoReader.read(app), loadingPublic = true) }
        launchJob { id ->
            val p = NetInfoReader.publicIp()
            if (id == runId) _state.update { it.copy(public = p) }
        }
    }
    override fun onFinished(id: Int) { if (id == runId) _state.update { it.copy(loadingPublic = false) } }
}

// ---------------------------------------------------------------- Wi-Fi analyzer

data class WifiState(
    val hasPermission: Boolean = false,
    val wifiOn: Boolean = true,
    val locationOn: Boolean = true,
    val scanning: Boolean = false,
    val aps: List<AccessPoint> = emptyList(),
    val band: String = "2.4 GHz",
)

class WifiController(app: Application, scope: CoroutineScope) : ToolController<WifiState>(WifiState(), scope) {
    val scanner = WifiScanner(app)
    private var unregister: (() -> Unit)? = null

    fun setBand(b: String) = _state.update { it.copy(band = b) }

    fun refresh() {
        val perm = scanner.hasPermission()
        _state.update { it.copy(hasPermission = perm, wifiOn = scanner.wifiEnabled, locationOn = scanner.locationOn, aps = scanner.results()) }
        if (!perm || !scanner.wifiEnabled || !scanner.locationOn) return
        unregister?.invoke()
        _state.update { it.copy(scanning = true) }
        unregister = scanner.startScan {
            _state.update { it.copy(aps = scanner.results(), scanning = false) }
        }
        // If Android throttled the scan, no broadcast arrives; settle on the cached results.
        launchJob { id -> delay(8000); if (id == runId) _state.update { it.copy(scanning = false, aps = scanner.results()) } }
    }

    override fun stop() { super.stop(); unregister?.invoke(); unregister = null }
}

// ---------------------------------------------------------------- Wake-on-LAN

data class WolDevice(val name: String, val mac: String, val broadcast: String)

data class WolState(
    val devices: List<WolDevice> = emptyList(),
    val name: String = "",
    val mac: String = "",
    val broadcast: String = "",
    /** Last result: true sent, false failed, null nothing yet. */
    val sent: Pair<String, Boolean>? = null,
)

class WolController(private val app: Application, scope: CoroutineScope) : ToolController<WolState>(WolState(), scope) {
    private val prefs = app.getSharedPreferences("wol", Context.MODE_PRIVATE)

    init { _state.update { it.copy(devices = load(), broadcast = defaultBroadcast()) } }

    fun setName(v: String) = _state.update { it.copy(name = v) }
    fun setMac(v: String) = _state.update { it.copy(mac = v) }
    fun setBroadcast(v: String) = _state.update { it.copy(broadcast = v) }

    private fun defaultBroadcast(): String = currentSubnet(app)?.let { ipString(it.base + it.size - 1) } ?: "255.255.255.255"

    fun saveAndWake() {
        val s = _state.value
        val mac = WakeOnLan.normalizeMac(s.mac) ?: run { _state.update { it.copy(sent = s.mac to false) }; return }
        val dev = WolDevice(s.name.trim().ifEmpty { mac }, mac, s.broadcast.trim().ifEmpty { defaultBroadcast() })
        val list = listOf(dev) + s.devices.filterNot { it.mac == mac }
        _state.update { it.copy(devices = list, name = "", mac = "") }
        persist(list)
        wake(dev)
    }

    fun wake(d: WolDevice) = launchJob { id ->
        val ok = runCatching { WakeOnLan.send(d.mac, d.broadcast) }.isSuccess
        if (id == runId) _state.update { it.copy(sent = d.name to ok) }
    }

    fun remove(d: WolDevice) {
        val list = _state.value.devices - d
        _state.update { it.copy(devices = list) }
        persist(list)
    }

    private fun persist(list: List<WolDevice>) {
        val arr = JSONArray()
        list.forEach { arr.put(JSONObject().put("n", it.name).put("m", it.mac).put("b", it.broadcast)) }
        prefs.edit().putString("devices", arr.toString()).apply()
    }

    private fun load(): List<WolDevice> = runCatching {
        val arr = JSONArray(prefs.getString("devices", "[]"))
        List(arr.length()) { i -> arr.getJSONObject(i).let { WolDevice(it.getString("n"), it.getString("m"), it.getString("b")) } }
    }.getOrDefault(emptyList())
}

// ---------------------------------------------------------------- Whois

data class WhoisState(val query: String = "", val loading: Boolean = false, val info: WhoisInfo? = null, val error: Boolean = false)

class WhoisController(scope: CoroutineScope) : ToolController<WhoisState>(WhoisState(), scope) {
    fun setQuery(v: String) = _state.update { it.copy(query = v) }
    fun lookup(q: String? = null) {
        val query = (q ?: _state.value.query).trim().ifEmpty { return }
        _state.update { it.copy(query = query, loading = true, error = false, info = null) }
        launchJob { id ->
            val info = Whois.lookup(query)
            if (id == runId) _state.update { it.copy(info = info) }
        }
    }
    override fun onError(id: Int, e: Exception) { if (id == runId) _state.update { it.copy(error = true) } }
    override fun onFinished(id: Int) { if (id == runId) _state.update { it.copy(loading = false) } }
}

// ---------------------------------------------------------------- Service status (outages)

enum class StatusLevel { CHECKING, OK, ISSUES, DOWN }

data class ServiceState(
    val live: com.dorp.pulse.engine.LiveCheck? = null,
    val official: com.dorp.pulse.engine.OfficialStatus? = null,
    /** Pulse users' reports in the last hour; null when reports are unavailable. */
    val reports: Long? = null,
) {
    val level: StatusLevel get() {
        val l = live ?: return StatusLevel.CHECKING
        val r = reports ?: 0
        return when {
            !l.reachable || official?.level == com.dorp.pulse.engine.OfficialLevel.MAJOR || r >= 5 -> StatusLevel.DOWN
            official?.level == com.dorp.pulse.engine.OfficialLevel.MINOR || r >= 2 || (l.ms ?: 0.0) > 3000 -> StatusLevel.ISSUES
            else -> StatusLevel.OK
        }
    }
}

data class StatusUiState(
    val query: String = "",
    val services: Map<String, ServiceState> = emptyMap(),
    val refreshing: Boolean = false,
    val reportsAvailable: Boolean = false,
    val checkedAt: Long? = null,
    val open: String? = null,
    /** Report times for the open service over 24 h; null while loading or unavailable. */
    val history: List<Long>? = null,
    val reporting: Boolean = false,
    val reported: Set<String> = emptySet(),
    val reportFailed: Boolean = false,
)

class StatusController(private val cloud: com.dorp.pulse.data.CloudSync, scope: CoroutineScope) :
    ToolController<StatusUiState>(StatusUiState(reportsAvailable = cloud.reportsAvailable), scope) {

    fun setQuery(v: String) = _state.update { it.copy(query = v) }

    fun refresh() {
        if (_state.value.refreshing) return
        _state.update { it.copy(refreshing = true) }
        launchJob { id ->
            val gate = kotlinx.coroutines.sync.Semaphore(8)
            val since = System.currentTimeMillis() - 3_600_000
            coroutineScope {
                com.dorp.pulse.engine.Services.ALL.map { s ->
                    async {
                        gate.acquire()
                        try {
                            val live = com.dorp.pulse.engine.Services.check(s)
                            val off = com.dorp.pulse.engine.Services.official(s)
                            val rep = cloud.reportCount(s.id, since)
                            if (id == runId) _state.update { st -> st.copy(services = st.services + (s.id to ServiceState(live, off, rep))) }
                        } finally { gate.release() }
                    }
                }.awaitAll()
            }
            if (id == runId) _state.update { it.copy(checkedAt = System.currentTimeMillis()) }
        }
    }
    override fun onFinished(id: Int) { if (id == runId) _state.update { it.copy(refreshing = false) } }

    fun open(serviceId: String?) {
        _state.update { it.copy(open = serviceId, history = null, reportFailed = false) }
        if (serviceId == null) return
        scope.launch {
            val times = cloud.reportTimes(serviceId, System.currentTimeMillis() - 24 * 3_600_000L)
            _state.update { if (it.open == serviceId) it.copy(history = times ?: emptyList()) else it }
        }
        // Re-check just this one so the detail screen is fresh.
        scope.launch {
            val s = com.dorp.pulse.engine.Services.byId(serviceId) ?: return@launch
            val live = com.dorp.pulse.engine.Services.check(s)
            val off = com.dorp.pulse.engine.Services.official(s)
            val rep = cloud.reportCount(s.id, System.currentTimeMillis() - 3_600_000)
            _state.update { st -> st.copy(services = st.services + (s.id to ServiceState(live, off, rep ?: st.services[s.id]?.reports))) }
        }
    }

    fun report(serviceId: String, kind: String) {
        _state.update { it.copy(reporting = true, reportFailed = false) }
        scope.launch {
            val ok = cloud.report(serviceId, kind)
            val now = System.currentTimeMillis()
            _state.update { st ->
                val cur = st.services[serviceId]
                st.copy(
                    reporting = false,
                    reportFailed = !ok,
                    reported = if (ok) st.reported + serviceId else st.reported,
                    history = if (ok && st.open == serviceId) (st.history.orEmpty() + now) else st.history,
                    services = if (ok && cur != null && serviceId !in st.reported) st.services + (serviceId to cur.copy(reports = (cur.reports ?: 0) + 1)) else st.services,
                )
            }
        }
    }
}

// ---------------------------------------------------------------- Remote Desktop (RDP)

data class RdpTarget(val name: String, val host: String, val port: Int = 3389, val username: String = "")

data class RdpCheckResult(val host: String, val port: Int, val reachable: Boolean, val rttMs: Long? = null)

data class RdpState(
    val targets: List<RdpTarget> = emptyList(),
    val name: String = "",
    val host: String = "",
    val port: String = "3389",
    val username: String = "",
    val checking: Boolean = false,
    val check: RdpCheckResult? = null,
)

class RdpController(app: Application, scope: CoroutineScope) : ToolController<RdpState>(RdpState(), scope) {
    private val prefs = app.getSharedPreferences("rdp", Context.MODE_PRIVATE)

    init { _state.update { it.copy(targets = load()) } }

    fun setName(v: String) = _state.update { it.copy(name = v) }
    fun setHost(v: String) = _state.update { it.copy(host = v) }
    fun setPort(v: String) = _state.update { it.copy(port = v.filter { ch -> ch.isDigit() }.take(5)) }
    fun setUsername(v: String) = _state.update { it.copy(username = v) }

    fun currentTarget(): RdpTarget? {
        val s = _state.value
        val host = s.host.trim().ifEmpty { return null }
        val port = s.port.toIntOrNull()?.takeIf { it in 1..65535 } ?: 3389
        val name = s.name.trim().ifEmpty { host }
        return RdpTarget(name, host, port, s.username.trim())
    }

    fun saveCurrent(): RdpTarget? {
        val t = currentTarget() ?: return null
        val list = listOf(t) + _state.value.targets.filterNot { it.host == t.host && it.port == t.port }
        _state.update { it.copy(targets = list, name = "", host = "", username = "") }
        persist(list)
        return t
    }

    fun remove(t: RdpTarget) {
        val list = _state.value.targets - t
        _state.update { it.copy(targets = list) }
        persist(list)
    }

    fun checkPort(host: String = _state.value.host, portStr: String = _state.value.port) {
        val h = host.trim().ifEmpty { return }
        val p = portStr.toIntOrNull()?.takeIf { it in 1..65535 } ?: 3389
        _state.update { it.copy(checking = true, check = null) }
        launchJob { id ->
            val t0 = System.currentTimeMillis()
            val ok = runCatching {
                java.net.Socket().use { sock ->
                    sock.connect(java.net.InetSocketAddress(h, p), 2500)
                }
            }.isSuccess
            val rtt = System.currentTimeMillis() - t0
            if (id == runId) _state.update { it.copy(check = RdpCheckResult(h, p, ok, if (ok) rtt else null)) }
        }
    }

    override fun onError(id: Int, e: Exception) { if (id == runId) _state.update { it.copy(checking = false) } }
    override fun onFinished(id: Int) { if (id == runId) _state.update { it.copy(checking = false) } }

    fun rdpUri(t: RdpTarget): String {
        val addr = if (t.port == 3389) t.host else "${t.host}:${t.port}"
        val encAddr = java.net.URLEncoder.encode(addr, "UTF-8").replace("+", "%20")
        val base = "rdp://full%20address=s:$encAddr"
        return if (t.username.isNotBlank()) {
            val encUser = java.net.URLEncoder.encode(t.username, "UTF-8").replace("+", "%20")
            "$base&username=s:$encUser"
        } else base
    }

    fun rdpFileText(t: RdpTarget): String = buildString {
        val addr = if (t.port == 3389) t.host else "${t.host}:${t.port}"
        appendLine("full address:s:$addr")
        if (t.username.isNotBlank()) appendLine("username:s:${t.username}")
        appendLine("prompt for credentials:i:1")
        appendLine("administrative session:i:0")
    }

    private fun persist(list: List<RdpTarget>) {
        val arr = JSONArray()
        list.forEach {
            arr.put(JSONObject().put("n", it.name).put("h", it.host).put("p", it.port).put("u", it.username))
        }
        prefs.edit().putString("targets", arr.toString()).apply()
    }

    private fun load(): List<RdpTarget> = runCatching {
        val arr = JSONArray(prefs.getString("targets", "[]"))
        List(arr.length()) { i ->
            arr.getJSONObject(i).let {
                RdpTarget(it.getString("n"), it.getString("h"), it.optInt("p", 3389), it.optString("u", ""))
            }
        }
    }.getOrDefault(emptyList())
}

// ---------------------------------------------------------------- Subnet / CIDR

data class SubnetInfo(
    val network: String,
    val broadcast: String,
    val mask: String,
    val wildcard: String,
    val firstHost: String,
    val lastHost: String,
    val usableHosts: Long,
    val cidr: Int,
    val type: String,
)

data class SubnetState(
    val input: String = "192.168.1.0/24",
    val info: SubnetInfo? = SubnetCalculator.calculate("192.168.1.0/24"),
    val invalid: Boolean = false,
)

object SubnetCalculator {
    fun calculate(raw: String): SubnetInfo? {
        val cleaned = raw.trim()
        val parts = cleaned.split("/")
        val ipStr = parts.getOrNull(0)?.trim() ?: return null
        val cidr = if (parts.size == 2) parts[1].trim().toIntOrNull() ?: return null else 24
        if (cidr !in 0..32) return null

        val octets = ipStr.split(".")
        if (octets.size != 4) return null
        var ip = 0L
        for (o in octets) {
            val v = o.toIntOrNull() ?: return null
            if (v !in 0..255) return null
            ip = (ip shl 8) or v.toLong()
        }

        val mask = if (cidr == 0) 0L else (0xFFFFFFFFL shl (32 - cidr)) and 0xFFFFFFFFL
        val wildcard = mask xor 0xFFFFFFFFL
        val network = ip and mask
        val broadcast = network or wildcard
        val total = 1L shl (32 - cidr)
        val usable = when {
            cidr >= 31 -> total
            else -> (total - 2L).coerceAtLeast(0L)
        }
        val first = if (cidr >= 31) network else network + 1L
        val last = if (cidr >= 31) broadcast else broadcast - 1L

        val firstOctet = ((ip shr 24) and 0xFF).toInt()
        val secondOctet = ((ip shr 16) and 0xFF).toInt()
        val type = when {
            firstOctet == 10 || (firstOctet == 172 && secondOctet in 16..31) || (firstOctet == 192 && secondOctet == 168) -> "Private (RFC 1918)"
            firstOctet == 127 -> "Loopback"
            firstOctet == 169 && secondOctet == 254 -> "Link-Local (APIPA)"
            firstOctet in 224..239 -> "Multicast"
            else -> "Public IPv4"
        }

        return SubnetInfo(
            network = fmt(network),
            broadcast = fmt(broadcast),
            mask = fmt(mask),
            wildcard = fmt(wildcard),
            firstHost = fmt(first),
            lastHost = fmt(last),
            usableHosts = usable,
            cidr = cidr,
            type = type,
        )
    }

    private fun fmt(ip: Long): String =
        "${(ip shr 24) and 0xFF}.${(ip shr 16) and 0xFF}.${(ip shr 8) and 0xFF}.${ip and 0xFF}"
}

class SubnetController(private val app: Application, scope: CoroutineScope) : ToolController<SubnetState>(SubnetState(), scope) {
    fun setInput(v: String) {
        val calc = SubnetCalculator.calculate(v)
        _state.update { it.copy(input = v, info = calc, invalid = v.isNotBlank() && calc == null) }
    }

    fun useMyIp() {
        val sub = currentSubnet(app)
        if (sub != null) {
            setInput("${sub.self}/${sub.prefix}")
        }
    }
}

// ---------------------------------------------------------------- SSL & HTTP Inspector

data class SslCheckResult(
    val host: String,
    val statusCode: Int,
    val ttfbMs: Long,
    val tlsProtocol: String,
    val issuer: String,
    val subject: String,
    val expiresAt: Long,
    val daysRemaining: Long,
)

data class SslCheckState(
    val host: String = "google.com",
    val loading: Boolean = false,
    val result: SslCheckResult? = null,
    val error: Boolean = false,
)

class SslCheckController(scope: CoroutineScope) : ToolController<SslCheckState>(SslCheckState(), scope) {
    fun setHost(v: String) = _state.update { it.copy(host = v) }

    fun check(target: String? = null) {
        val raw = (target ?: _state.value.host).trim()
            .removePrefix("https://")
            .removePrefix("http://")
            .substringBefore("/")
            .ifEmpty { return }
        _state.update { it.copy(host = raw, loading = true, error = false, result = null) }
        launchJob { id ->
            val t0 = System.currentTimeMillis()
            val url = java.net.URL("https://$raw")
            val conn = (url.openConnection() as javax.net.ssl.HttpsURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 8000
                instanceFollowRedirects = false
                requestMethod = "HEAD"
            }
            try {
                conn.connect()
                val status = conn.responseCode
                val ttfb = System.currentTimeMillis() - t0
                val certs = conn.serverCertificates
                val x509 = certs.firstOrNull() as? java.security.cert.X509Certificate
                val tls = runCatching {
                    val f = conn.javaClass.getDeclaredField("delegate")
                    f.isAccessible = true
                    val delegate = f.get(conn)
                    val sMethod = delegate?.javaClass?.methods?.firstOrNull { it.name == "getSSLSession" }
                    (sMethod?.invoke(delegate) as? javax.net.ssl.SSLSession)?.protocol
                }.getOrNull() ?: "TLS"
                val expiry = x509?.notAfter?.time ?: 0L
                val days = if (expiry > 0L) (expiry - System.currentTimeMillis()) / 86_400_000L else 0L
                val issuer = x509?.issuerX500Principal?.name
                    ?.split(",")?.firstOrNull { it.trim().startsWith("O=") || it.trim().startsWith("CN=") }
                    ?.substringAfter("=")?.trim() ?: x509?.issuerX500Principal?.name.orEmpty()
                val subject = x509?.subjectX500Principal?.name
                    ?.split(",")?.firstOrNull { it.trim().startsWith("CN=") }
                    ?.substringAfter("=")?.trim() ?: raw
                val res = SslCheckResult(
                    host = raw,
                    statusCode = status,
                    ttfbMs = ttfb,
                    tlsProtocol = tls,
                    issuer = issuer,
                    subject = subject,
                    expiresAt = expiry,
                    daysRemaining = days,
                )
                if (id == runId) _state.update { it.copy(result = res) }
            } finally {
                conn.disconnect()
            }
        }
    }

    override fun onError(id: Int, e: Exception) { if (id == runId) _state.update { it.copy(error = true) } }
    override fun onFinished(id: Int) { if (id == runId) _state.update { it.copy(loading = false) } }
}
