package com.thigas.multignss

import android.content.Context
import android.speech.tts.TextToSpeech
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Quanto a voz fala. */
enum class VoiceMode(val label: String) { FULL("completa"), SHORT("essencial"), OFF("muda") }

/** Destino, rota, navegação passo a passo com voz e recálculo ao sair da rota. */
class RouteGuide(context: Context, private val scope: CoroutineScope, private val online: () -> Boolean) {
    private val app = context.applicationContext
    private val ua = "${app.packageName}/${app.packageManager.getPackageInfo(app.packageName, 0).versionName} (Android)"

    private val _destination = MutableStateFlow<Place?>(null)
    val destination: StateFlow<Place?> = _destination.asStateFlow()
    private val _route = MutableStateFlow<Route?>(null)
    val route: StateFlow<Route?> = _route.asStateFlow()
    private val _nav = MutableStateFlow<NavState?>(null)
    val nav: StateFlow<NavState?> = _nav.asStateFlow()
    private val _navigating = MutableStateFlow(false)
    val navigating: StateFlow<Boolean> = _navigating.asStateFlow()
    private val _results = MutableStateFlow<List<Place>>(emptyList())
    val results: StateFlow<List<Place>> = _results.asStateFlow()
    private val _status = MutableStateFlow("")
    val status: StateFlow<String> = _status.asStateFlow()
    private val _mode = MutableStateFlow(TravelMode.CAR)
    val mode: StateFlow<TravelMode> = _mode.asStateFlow()

    private val _limit = MutableStateFlow<Int?>(null)
    val limit: StateFlow<Int?> = _limit.asStateFlow()
    /** Limite menor logo à frente na rota, ou null. */
    private val _limitDrop = MutableStateFlow<Int?>(null)
    val limitDrop: StateFlow<Int?> = _limitDrop.asStateFlow()
    private val _alert = MutableStateFlow<Pair<RoadAlert, Double>?>(null)
    val alert: StateFlow<Pair<RoadAlert, Double>?> = _alert.asStateFlow()

    private val prefs = app.getSharedPreferences("nav", Context.MODE_PRIVATE)
    private val _voice = MutableStateFlow(VoiceMode.entries.find { it.name == prefs.getString("voice", null) } ?: VoiceMode.FULL)
    val voice: StateFlow<VoiceMode> = _voice.asStateFlow()
    fun nextVoice() {
        _voice.value = VoiceMode.entries[(_voice.value.ordinal + 1) % VoiceMode.entries.size]
        prefs.edit().putString("voice", _voice.value.name).apply()
        if (_voice.value == VoiceMode.OFF) tts.stop()
    }

    // Alertas marcados pela pessoa. Ficam só no aparelho (não há servidor nem comunidade).
    private val mineFile = java.io.File(app.filesDir, "meus_alertas.csv")
    private val _mine = MutableStateFlow(
        runCatching { if (mineFile.exists()) mineFile.readLines().mapNotNull(RoadInfo::fromLine) else emptyList() }.getOrDefault(emptyList()),
    )
    val mine: StateFlow<List<RoadAlert>> = _mine.asStateFlow()

    /** Marca um alerta onde a pessoa está. Devolve false sem posição ou se o disco falhar. */
    fun mark(kind: AlertKind): Boolean {
        val a = RoadAlert(here ?: return false, kind)
        return runCatching { mineFile.appendText(RoadInfo.toLine(a) + "\n") }.onSuccess {
            passed += a // acabou de marcar: não avisa sobre o que está aqui
            _mine.value += a
        }.isSuccess
    }

    fun clearMine() { mineFile.delete(); _mine.value = emptyList() }

    // onFix chega no Dispatchers.IO enquanto a UI chama search/clear na main: estado compartilhado
    // fica visível entre threads (@Volatile) e o conjunto aceita escrita concorrente.
    @Volatile private var road: RoadData? = null
    @Volatile private var roadFor: Place? = null
    private val passed: MutableSet<RoadAlert> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private val warned: MutableSet<RoadAlert> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    @Volatile private var lastBumpAt: LatLon? = null
    @Volatile private var warnedDrop: Int? = null

    private val _arrived = MutableStateFlow(false)
    val arrived: StateFlow<Boolean> = _arrived.asStateFlow()
    fun dismissArrived() { _arrived.value = false }

    @Volatile private var here: LatLon? = null
    @Volatile private var lastReroute = 0L
    @Volatile private var spokenStep = -1
    @Volatile private var warnedStep = -1
    @Volatile private var routeJob: Job? = null

    private var ttsReady = false
    private lateinit var tts: TextToSpeech

    init {
        tts = TextToSpeech(app) { ok ->
            ttsReady = ok == TextToSpeech.SUCCESS
            if (ttsReady) tts.language = Locale("pt", "BR")
        }
    }

    fun setMode(m: TravelMode) {
        _mode.value = m
        _destination.value?.let { setDestination(it) }
    }

    fun search(query: String) {
        if (query.isBlank()) return
        if (!online()) { _status.value = "Sem internet para buscar endereço. Segure o dedo no mapa."; return }
        _status.value = "Buscando…"
        scope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { Routing.search(query, here, ua) } }
            r.onSuccess { _results.value = it; _status.value = if (it.isEmpty()) "Nada encontrado" else "" }
                .onFailure { _status.value = "Erro na busca: ${it.message}" }
        }
    }

    fun setDestination(p: Place) {
        _results.value = emptyList(); _arrived.value = false
        _destination.value = p
        computeRoute()
    }

    fun computeRoute() {
        val from = here ?: run { _status.value = "Esperando sua posição GNSS…"; return }
        val to = _destination.value?.at ?: return
        if (!online()) { _status.value = "Sem internet: não dá para calcular a rota agora"; return }
        routeJob?.cancel() // destino/modo novo vence o pedido antigo
        _status.value = "Calculando rota…"
        routeJob = scope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { Routing.route(from, to, _mode.value, ua) } }
            r.onSuccess {
                _route.value = it
                spokenStep = -1; warnedStep = -1
                _nav.value = Navigator.update(it, from, 0)
                _status.value = "${Navigator.formatDist(it.distanceM)} · ${Navigator.formatTime(it.durationS)}"
                loadRoad(it)
            }.onFailure { _status.value = "Erro na rota: ${it.message}" }
        }
    }

    /** Radares e limites: uma consulta por destino (recálculo reaproveita). */
    private fun loadRoad(r: Route) {
        val d = _destination.value
        if (road != null && roadFor == d) return
        road = null; roadFor = d; passed.clear(); warned.clear()
        if (r.distanceM > RoadInfo.MAX_ROUTE_M) { _status.value += " · rota longa: sem radares"; return }
        scope.launch {
            val res = withContext(Dispatchers.IO) { runCatching { RoadInfo.fetch(r, ua) } }
            if (roadFor != _destination.value) return@launch // destino mudou durante a busca
            res.onSuccess {
                road = it
                _status.value += " · " + summary(it.alerts)
            }.onFailure { _status.value += " · radares indisponíveis" }
        }
    }

    fun start() {
        if (_route.value == null) return
        _navigating.value = true
        spokenStep = -1
        _nav.value?.let { announce(it) }
    }

    fun stop() { _navigating.value = false; tts.stop() }

    fun clear() {
        routeJob?.cancel() // senão a rota pedida antes reaparece depois do "Limpar"
        stop()
        _route.value = null; _nav.value = null; _destination.value = null; _status.value = ""
        road = null; roadFor = null; _limit.value = null; _limitDrop.value = null; _alert.value = null; _arrived.value = false
    }

    fun onFix(f: Fix) {
        val p = LatLon(f.lat, f.lon)
        here = p
        val spoke = checkRoad(p, (f.speedMs ?: 0f).toDouble())
        val r = _route.value ?: return
        val s = Navigator.update(r, p, _nav.value?.stepIndex ?: 0, (f.accuracyM ?: 0f).toDouble(), (f.speedMs ?: 0f).toDouble())
        _nav.value = s
        if (!_navigating.value) return
        if (s.arrived) { speak("Você chegou ao destino"); _arrived.value = true; stop(); return }
        if (s.offRoute) {
            val now = System.currentTimeMillis()
            if (now - lastReroute > REROUTE_MS && online()) {
                lastReroute = now
                speak("Recalculando rota")
                computeRoute()
            }
            return
        }
        if (!spoke) announce(s)
    }

    /** Atualiza limite e alertas; devolve true se falou algo (a manobra espera a próxima leitura). */
    private fun checkRoad(p: LatLon, speedMs: Double): Boolean {
        val pts = _route.value?.points
        val ways = road?.ways.orEmpty()
        val limit = RoadInfo.limitAt(p, ways)
        _limit.value = limit
        val ahead = if (limit != null && pts != null) Geo.ahead(p, pts, maxOf(DROP_MIN_M, speedMs * DROP_SECONDS)) else null
        val drop = ahead?.let { RoadInfo.limitAt(it, ways) }?.takeIf { it < limit!! }
        _limitDrop.value = drop

        val mineHere = _mine.value.filter { pts == null || Geo.dist(p, it.at) <= ALERT_RANGE_M && Geo.distToLine(it.at, pts) <= MINE_ON_ROUTE_M }
        val near = RoadInfo.near(p, road?.alerts.orEmpty() + mineHere, passed, ALERT_RANGE_M)
        near.filter { it.second < ALERT_PASSED_M }.forEach { passed += it.first }
        val next = near.filter { it.second >= ALERT_PASSED_M }
        _alert.value = next.firstOrNull()
        if (!_navigating.value) return false

        next.filter { it.first !in warned }.minByOrNull { it.first.kind }?.let { (a, d) ->
            warned += a
            // lombadas em sequência: uma fala basta, o aviso na tela continua
            val repeated = a.kind == AlertKind.BUMP && lastBumpAt?.let { Geo.dist(it, a.at) < BUMP_GROUP_M } == true
            if (a.kind == AlertKind.BUMP) lastBumpAt = a.at
            if (!repeated && (_voice.value == VoiceMode.FULL || a.kind <= AlertKind.HAZARD)) {
                speak("${a.kind.label} em ${Navigator.formatDist(d)}" + (a.limitKmh?.let { ", limite $it" } ?: ""))
                return true
            }
        }
        if (drop == null) warnedDrop = null
        else if (warnedDrop != drop) {
            warnedDrop = drop
            speak("Limite cai para $drop")
            return true
        }
        return false
    }

    private fun summary(alerts: List<RoadAlert>): String {
        val n = alerts.groupingBy { it.kind }.eachCount()
        fun c(k: AlertKind, one: String, many: String) = n[k]?.let { "$it ${if (it == 1) one else many}" }
        return listOfNotNull(
            c(AlertKind.CAMERA, "radar", "radares"), c(AlertKind.TOLL, "pedágio", "pedágios"),
            c(AlertKind.BUMP, "lombada", "lombadas"), c(AlertKind.RAIL, "passagem de nível", "passagens de nível"),
        ).joinToString(" · ").ifEmpty { "sem alertas no mapa" }
    }

    private fun announce(s: NavState) {
        val r = _route.value ?: return
        val next = r.steps.getOrNull(s.stepIndex + 1) ?: return
        if (spokenStep != s.stepIndex) {
            spokenStep = s.stepIndex
            if (_voice.value == VoiceMode.FULL) speak("Em ${Navigator.formatDist(s.toNextM)}, ${next.text.lowercase()}")
        } else if (s.toNextM < WARN_M && warnedStep != s.stepIndex + 1) {
            warnedStep = s.stepIndex + 1
            speak(next.text)
        }
    }

    private fun speak(t: String) {
        if (ttsReady && _voice.value != VoiceMode.OFF) tts.speak(t, TextToSpeech.QUEUE_FLUSH, null, "nav")
    }

    fun shutdown() { tts.shutdown() }

    companion object {
        private const val REROUTE_MS = 15_000L
        private const val WARN_M = 60.0
        private const val ALERT_RANGE_M = 400.0
        private const val ALERT_PASSED_M = 30.0
        private const val MINE_ON_ROUTE_M = 40.0 // marcado em movimento: folga do GNSS
        private const val BUMP_GROUP_M = 300.0
        private const val DROP_MIN_M = 150.0
        private const val DROP_SECONDS = 10.0
    }
}
