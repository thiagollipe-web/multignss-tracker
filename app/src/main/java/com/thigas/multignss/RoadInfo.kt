package com.thigas.multignss

import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.math.ceil
import org.json.JSONObject

/** Ordem = prioridade da voz quando há mais de um alerta perto. */
enum class AlertKind(val label: String) {
    CAMERA("Radar"), HAZARD("Perigo"), RAIL("Passagem de nível"), TOLL("Pedágio"), BUMP("Lombada")
}
data class RoadAlert(val at: LatLon, val kind: AlertKind, val limitKmh: Int? = null)
data class SpeedWay(val points: List<LatLon>, val limitKmh: Int)
data class RoadData(val alerts: List<RoadAlert>, val ways: List<SpeedWay>)

/**
 * Radares, lombadas, pedágios, passagens de nível e limites (maxspeed) do OpenStreetMap na rota, via Overpass.
 * ponytail: servidores públicos do Overpass às vezes caem; sem resposta = sem radar/limite (a rota segue normal);
 * upgrade: baixar os radares do país uma vez e guardar offline.
 */
object RoadInfo {
    private val MIRRORS = listOf(
        "https://overpass-api.de/api/interpreter",
        "https://overpass.kumi.systems/api/interpreter",
        "https://overpass.private.coffee/api/interpreter",
    )
    private const val TIMEOUT_MS = 30000
    private const val MAX_POLY_POINTS = 120
    const val SNAP_M = 25.0
    const val ON_ROUTE_M = 15.0 // lombada da rua transversal fica de fora
    const val MAX_ROUTE_M = 200_000.0 // acima disso a consulta Overpass estoura o tempo

    fun fetch(route: Route, ua: String): RoadData {
        val body = "data=" + URLEncoder.encode(query(route.points), "UTF-8")
        var last: Exception? = null
        for (m in MIRRORS) {
            try { return onRoute(parse(post(m, body, ua)), route.points) } catch (e: Exception) { last = e }
        }
        throw last ?: IllegalStateException("Overpass indisponível")
    }

    fun query(points: List<LatLon>): String {
        val step = ceil(points.size / MAX_POLY_POINTS.toDouble()).toInt().coerceAtLeast(1)
        val sample = points.filterIndexed { i, _ -> i % step == 0 }.let { if (it.last() != points.last()) it + points.last() else it }
        val poly = sample.joinToString(",") { "%.5f,%.5f".format(java.util.Locale.US, it.lat, it.lon) }
        return "[out:json][timeout:25];way(around:15,$poly)[\"highway\"]->.r;(node(around:40,$poly)[\"highway\"=\"speed_camera\"];" +
            "node(w.r)[\"traffic_calming\"~\"^(bump|hump|table)$\"];node(w.r)[\"barrier\"=\"toll_booth\"];" +
            "node(w.r)[\"railway\"=\"level_crossing\"];way.r[\"maxspeed\"];);out geom;"
    }

    /** Radar pode ficar na calçada (o servidor já filtra a 40 m); o resto tem de estar na própria rota. */
    fun onRoute(d: RoadData, route: List<LatLon>) = d.copy(
        alerts = d.alerts.filter { it.kind == AlertKind.CAMERA || Geo.distToLine(it.at, route) <= ON_ROUTE_M },
    )

    private fun kind(tags: JSONObject?): AlertKind? = when {
        tags == null -> null
        tags.optString("highway") == "speed_camera" -> AlertKind.CAMERA
        tags.optString("barrier") == "toll_booth" -> AlertKind.TOLL
        tags.optString("railway") == "level_crossing" -> AlertKind.RAIL
        tags.has("traffic_calming") -> AlertKind.BUMP
        else -> null
    }

    private fun post(url: String, body: String, ua: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"; c.doOutput = true
            c.connectTimeout = TIMEOUT_MS; c.readTimeout = TIMEOUT_MS
            c.setRequestProperty("User-Agent", ua)
            c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            c.outputStream.use { it.write(body.toByteArray()) }
            if (c.responseCode != 200) error("Overpass HTTP ${c.responseCode}")
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            c.disconnect()
        }
    }

    fun parse(json: String): RoadData {
        val els = JSONObject(json).getJSONArray("elements")
        val alerts = mutableListOf<RoadAlert>()
        val ways = mutableListOf<SpeedWay>()
        for (i in 0 until els.length()) {
            val e = els.getJSONObject(i)
            val limit = parseMaxspeed(e.optJSONObject("tags")?.optString("maxspeed").orEmpty())
            when (e.optString("type")) {
                "node" -> kind(e.optJSONObject("tags"))?.let { k -> alerts += RoadAlert(LatLon(e.getDouble("lat"), e.getDouble("lon")), k, limit) }
                "way" -> {
                    val g = e.optJSONArray("geometry") ?: continue
                    if (limit == null) continue
                    ways += SpeedWay((0 until g.length()).map { LatLon(g.getJSONObject(it).getDouble("lat"), g.getJSONObject(it).getDouble("lon")) }, limit)
                }
            }
        }
        return RoadData(alerts, ways)
    }

    /** "60" → 60, "40 mph" → 64; "BR:urban", "none", "signals" → null. */
    fun parseMaxspeed(v: String): Int? {
        val n = v.trim().takeWhile { it.isDigit() }.toIntOrNull() ?: return null
        return if (v.contains("mph")) (n * 1.609).toInt() else n
    }

    /** Limite da via mais próxima (até [SNAP_M] m), ou null. */
    fun limitAt(here: LatLon, ways: List<SpeedWay>): Int? =
        ways.map { it to Geo.distToLine(here, it.points) }.filter { it.second <= SNAP_M }.minByOrNull { it.second }?.first?.limitKmh

    /** Alertas dentro de [rangeM], do mais perto ao mais longe, sem os já passados. */
    fun near(here: LatLon, alerts: List<RoadAlert>, passed: Set<RoadAlert>, rangeM: Double): List<Pair<RoadAlert, Double>> =
        alerts.filter { it !in passed }.map { it to Geo.dist(here, it.at) }.filter { it.second <= rangeM }.sortedBy { it.second }

    // --- Alertas marcados pela pessoa: uma linha "lat,lon,TIPO", só no aparelho ---
    fun toLine(a: RoadAlert) = "${a.at.lat},${a.at.lon},${a.kind.name}"
    fun fromLine(line: String): RoadAlert? {
        val c = line.split(',')
        if (c.size != 3) return null
        val lat = c[0].toDoubleOrNull() ?: return null
        val lon = c[1].toDoubleOrNull() ?: return null
        return RoadAlert(LatLon(lat, lon), AlertKind.entries.find { it.name == c[2] } ?: return null)
    }
}

/** Noite = 18h às 6h (ponytail: hora fixa; upgrade: calcular nascer/pôr do sol pela posição). */
fun isNight(hour: Int) = hour >= 18 || hour < 6
