package com.thigas.multignss

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.json.JSONArray
import org.junit.Test

class RoadInfoTest {
    private val overpass = """{"elements":[
      {"type":"node","id":1,"lat":0.003,"lon":0.0,"tags":{"highway":"speed_camera","maxspeed":"60"}},
      {"type":"node","id":2,"lat":0.009,"lon":0.0,"tags":{"highway":"speed_camera"}},
      {"type":"way","id":3,"tags":{"maxspeed":"50"},"geometry":[{"lat":0.0,"lon":0.0},{"lat":0.01,"lon":0.0}]},
      {"type":"way","id":4,"tags":{"maxspeed":"BR:urban"},"geometry":[{"lat":0.0,"lon":0.0},{"lat":0.0,"lon":0.01}]}]}"""

    @Test fun `le radares e vias com limite numerico`() {
        val d = RoadInfo.parse(overpass)
        assertEquals(2, d.alerts.size)
        assertEquals(60, d.alerts[0].limitKmh)
        assertNull(d.alerts[1].limitKmh)
        assertEquals(1, d.ways.size) // BR:urban sem número fica de fora
    }

    @Test fun `limite em kmh e mph`() {
        assertEquals(60, RoadInfo.parseMaxspeed("60"))
        assertEquals(64, RoadInfo.parseMaxspeed("40 mph"))
        assertNull(RoadInfo.parseMaxspeed("none"))
        assertNull(RoadInfo.parseMaxspeed(""))
    }

    @Test fun `limite da via mais proxima`() {
        val d = RoadInfo.parse(overpass)
        assertEquals(50, RoadInfo.limitAt(LatLon(0.005, 0.0001), d.ways)) // ~11 m da via
        assertNull(RoadInfo.limitAt(LatLon(0.005, 0.01), d.ways)) // longe
    }

    @Test fun `proximo radar ignora os ja passados e os longe`() {
        val d = RoadInfo.parse(overpass)
        val (c, dist) = RoadInfo.near(LatLon(0.0, 0.0), d.alerts, emptySet(), 400.0).first()
        assertEquals(60, c.limitKmh)
        assertEquals(333.0, dist, 5.0)
        assertTrue(RoadInfo.near(LatLon(0.0, 0.0), d.alerts, setOf(c), 400.0).isEmpty()) // o outro está a 1 km
    }

    @Test fun `consulta amostra a rota e inclui o fim`() {
        val pts = (0..500).map { LatLon(it * 0.0001, 0.0) }
        val q = RoadInfo.query(pts)
        assertTrue(q.contains("0.05000,0.00000")) // último ponto
        assertTrue(q.split(",").size / 2 <= 2 * 130) // a rota aparece 2x: radares e vias
        assertTrue(q.contains("speed_camera") && q.contains("maxspeed"))
    }

    @Test fun `le lombada, pedagio e ferrovia e descarta o que nao esta na rota`() {
        val d = RoadInfo.parse("""{"elements":[
          {"type":"node","lat":0.001,"lon":0.0,"tags":{"traffic_calming":"hump"}},
          {"type":"node","lat":0.002,"lon":0.001,"tags":{"traffic_calming":"bump"}},
          {"type":"node","lat":0.003,"lon":0.0,"tags":{"barrier":"toll_booth"}},
          {"type":"node","lat":0.004,"lon":0.0,"tags":{"railway":"level_crossing"}},
          {"type":"node","lat":0.005,"lon":0.0,"tags":{"amenity":"cafe"}}]}""")
        assertEquals(listOf(AlertKind.BUMP, AlertKind.BUMP, AlertKind.TOLL, AlertKind.RAIL), d.alerts.map { it.kind })
        val r = RoadInfo.onRoute(d, listOf(LatLon(0.0, 0.0), LatLon(0.01, 0.0)))
        assertEquals(listOf(AlertKind.BUMP, AlertKind.TOLL, AlertKind.RAIL), r.alerts.map { it.kind }) // a 2ª lombada está a 110 m
    }

    @Test fun `alerta marcado ida e volta`() {
        val a = RoadAlert(LatLon(-23.2, -47.3), AlertKind.HAZARD)
        assertEquals(a, RoadInfo.fromLine(RoadInfo.toLine(a)))
        assertNull(RoadInfo.fromLine("1,2,NADA")); assertNull(RoadInfo.fromLine("lixo"))
    }

    @Test fun `ponto a frente na rota`() {
        val line = listOf(LatLon(0.0, 0.0), LatLon(0.005, 0.0), LatLon(0.005, 0.005))
        val p = Geo.ahead(LatLon(0.004, 0.0), line, 222.4)!! // 111 m até a curva + 111 m depois
        assertEquals(0.005, p.lat, 1e-5); assertEquals(0.001, p.lon, 1e-5)
        assertNull(Geo.ahead(LatLon(0.005, 0.0045), line, 200.0)) // a rota acaba antes
    }

    @Test fun `faixas do OSRM`() {
        val l = Routing.lanes(JSONArray("""[{"valid":false,"indications":["left"]},{"valid":true,"indications":["none"]},{"valid":true,"indications":["straight","right"]}]"""))
        assertEquals(listOf(Lane(false, Turn.LEFT), Lane(true, Turn.STRAIGHT), Lane(true, Turn.STRAIGHT)), l)
        assertTrue(Routing.lanes(null).isEmpty())
    }

    @Test fun `noite das 18h as 6h`() {
        assertTrue(isNight(18)); assertTrue(isNight(2)); assertFalse(isNight(6)); assertFalse(isNight(12))
    }
}
