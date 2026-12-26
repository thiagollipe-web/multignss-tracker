package com.thigas.multignss

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration as AndroidConfiguration
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.io.File
import java.io.IOException
import java.util.Collections
import java.util.WeakHashMap
import org.osmdroid.config.Configuration
import org.osmdroid.tileprovider.BitmapPool
import org.osmdroid.tileprovider.cachemanager.CacheManager
import org.osmdroid.tileprovider.tilesource.ITileSource
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.tileprovider.tilesource.TileSourcePolicyException
import org.osmdroid.views.MapView

/**
 * Cache de tiles, arquivos offline (.mbtiles/.zip/.sqlite), pré-download e trilha gravada em disco.
 * Os arquivos em [baseDir] são lidos sozinhos pelo MapTileFileArchiveProvider padrão do osmdroid.
 */
class OfflineMapManager(context: Context) : ComponentCallbacks2 {
    private val app = context.applicationContext

    /** Limite de tiles em RAM por mapa, calculado pelo heap do aparelho (ver [tileBudget]). */
    val maxTilesInMemory: Int = tileBudget(app.getSystemService(ActivityManager::class.java).memoryClass, TILE_PX)

    // Mapas vivos, só com referência fraca: um MapView descartado sem detach() não fica preso aqui.
    private val liveMaps: MutableSet<MapView> = Collections.newSetFromMap(WeakHashMap())
    val baseDir: File = File(app.getExternalFilesDir(null) ?: app.filesDir, "osmdroid")
    private val trailFile = File(app.filesDir, "trail.csv")

    // Limpo = OSM padrão (sem chave), mas a política dele proíbe pré-download em massa.
    // Topo = OpenTopoMap, usado para baixar áreas offline.
    fun tileSource(topo: Boolean): ITileSource = if (topo) TileSourceFactory.OpenTopo else TileSourceFactory.MAPNIK

    init {
        baseDir.mkdirs()
        Configuration.getInstance().apply {
            load(app, app.getSharedPreferences("osmdroid", Context.MODE_PRIVATE))
            userAgentValue = app.packageName
            osmdroidBasePath = baseDir
            osmdroidTileCache = File(baseDir, "tiles")
            cacheMapTileCount = maxTilesInMemory.toShort()
            cacheMapTileOvershoot = 0
        }
        app.registerComponentCallbacks(this)
    }

    // --- Memória dos tiles ---
    // O osmdroid já guarda os tiles em RAM num cache LRU próprio (MapTileCache), que protege os tiles
    // visíveis e descarta os demais. O problema é que ele cresce sozinho a cada zoom/pinça e nunca
    // encolhe. Aqui o crescimento automático é desligado e o teto vira [maxTilesInMemory]; sob pressão
    // de memória o cache é esvaziado. Um segundo LruCache por fora guardaria os mesmos bitmaps 2x.

    /** Chame logo após criar o MapView. */
    fun attach(map: MapView) {
        map.tileProvider.tileCache.apply {
            setAutoEnsureCapacity(false)
            setStressedMemory(false)
            ensureCapacity(maxTilesInMemory)
        }
        liveMaps += map
    }

    /** Chame no onDispose, antes de MapView.onDetach(). */
    fun detach(map: MapView) {
        liveMaps -= map
        map.tileProvider.clearTileCache()
    }

    override fun onTrimMemory(level: Int) {
        if (level < ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) return
        // Sobram só os tiles da tela; o resto volta do cache em disco quando precisar.
        liveMaps.toList().forEach { m ->
            m.tileProvider.tileCache.apply { setStressedMemory(true); garbageCollection() }
            if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) m.tileProvider.clearTileCache()
        }
        BitmapPool.getInstance().clearBitmapPool()
    }

    @Deprecated("Substituído por onTrimMemory nas APIs novas")
    override fun onLowMemory() = onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_COMPLETE)

    override fun onConfigurationChanged(newConfig: AndroidConfiguration) {}

    /** Chamado no onCleared do ViewModel. */
    fun close() {
        app.unregisterComponentCallbacks(this)
        liveMaps.clear()
    }

    fun offlineArchives(): List<String> =
        baseDir.listFiles()?.filter { it.extension.lowercase() in ARCHIVE_EXT }?.map { it.name }.orEmpty()

    fun isOnline(): Boolean {
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    /** Baixa a área visível do zoom atual até +2, sem passar de [MAX_TILES]. */
    fun downloadVisible(map: MapView, onStatus: (String) -> Unit) {
        val box = map.boundingBox
        val zMin = map.zoomLevelDouble.toInt().coerceIn(1, MAX_ZOOM)
        val cm = try { CacheManager(map) } catch (e: TileSourcePolicyException) {
            onStatus("Esta fonte de mapa não permite download"); return
        }
        var zMax = (zMin + 2).coerceAtMost(MAX_ZOOM)
        while (zMax > zMin && cm.possibleTilesInArea(box, zMin, zMax) > MAX_TILES) zMax--
        val total = cm.possibleTilesInArea(box, zMin, zMax)
        if (total > MAX_TILES) { onStatus("Área grande demais ($total tiles). Aproxime o zoom."); return }

        try { cm.downloadAreaAsyncNoUI(app, box, zMin, zMax, object : CacheManager.CacheManagerCallback {
            override fun downloadStarted() = onStatus("Baixando $total tiles (zoom $zMin–$zMax)…")
            override fun setPossibleTilesInArea(total: Int) {}
            override fun updateProgress(progress: Int, currentZoomLevel: Int, zoomMin: Int, zoomMax: Int) =
                onStatus("Baixando: $progress/$total tiles")
            override fun onTaskComplete() = onStatus("Área salva: $total tiles disponíveis offline")
            override fun onTaskFailed(errors: Int) = onStatus("Download terminou com $errors erros (sem rede?)")
        }) } catch (e: TileSourcePolicyException) {
            onStatus("Este estilo de mapa não permite baixar área. Ligue o Estilo Topo.")
        }
    }

    // --- Trilha: cada ponto vai para o disco na hora (sobrevive ao app ser fechado) ---

    fun appendTrail(p: TrackPoint) {
        try {
            trailFile.appendText("${p.lat},${p.lon},${p.ele ?: ""},${p.timeMs ?: ""}\n")
        } catch (e: IOException) {
            // ponytail: falha de disco só perde o ponto; upgrade: avisar na UI se repetir
        }
    }

    fun loadTrail(): List<TrackPoint> =
        if (!trailFile.exists()) emptyList() else trailFile.readLines().mapNotNull(::parseLine)

    fun clearTrail() { trailFile.delete() }

    companion object {
        const val MAX_TILES = 500 // o OpenTopoMap é voluntário e pede para não sobrecarregar com download em massa
        const val MAX_ZOOM = 17 // teto do pré-download (zooms maiores multiplicam os tiles)
        private const val TILE_PX = 256 // OSM e OpenTopo servem tiles de 256 px
        private const val HEAP_FRACTION = 8 // até 1/8 do heap do app para tiles em RAM
        const val MIN_TILES = 40 // cobre a tela de um celular grande com folga
        const val MAX_TILES_IN_MEMORY = 256

        /** Quantos tiles ARGB_8888 de [tilePx] px cabem em 1/[HEAP_FRACTION] de [memoryClassMb]. */
        fun tileBudget(memoryClassMb: Int, tilePx: Int): Int {
            val budgetBytes = memoryClassMb.toLong() * 1024 * 1024 / HEAP_FRACTION
            val perTile = tilePx.toLong() * tilePx * 4
            return (budgetBytes / perTile).toInt().coerceIn(MIN_TILES, MAX_TILES_IN_MEMORY)
        }
        private val ARCHIVE_EXT = setOf("mbtiles", "zip", "sqlite", "gemf")

        fun parseLine(line: String): TrackPoint? {
            val c = line.split(',')
            if (c.size < 4) return null
            val lat = c[0].toDoubleOrNull() ?: return null
            val lon = c[1].toDoubleOrNull() ?: return null
            return TrackPoint(lat, lon, c[2].toDoubleOrNull(), c[3].toLongOrNull())
        }
    }
}
