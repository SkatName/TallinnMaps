package com.skat.tallinnmaps

import android.content.Context
import android.graphics.Color
import org.osmdroid.util.GeoPoint
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.text.Normalizer
import java.util.zip.ZipFile

/** Вид транспорта, общий для расписания (GTFS) и живых данных (gps.txt). */
enum class Kind(val titleRes: Int, val color: Int) {
    BUS(R.string.kind_bus, Color.parseColor("#1565C0")),
    TRAM(R.string.kind_tram, Color.parseColor("#C62828")),
    TROLLEY(R.string.kind_trolley, Color.parseColor("#2E7D32"));

    companion object {
        /** GTFS route_type: 0 и 900–999 трамвай, 11 и 800–899 троллейбус, остальное автобус. */
        fun fromGtfs(type: Int): Kind = when {
            type == 0 || type in 900..999 -> TRAM
            type == 11 || type in 800..899 -> TROLLEY
            else -> BUS
        }

        /** Первый столбец gps.txt: 1 троллейбус, 2 автобус, 3 трамвай. */
        fun fromGps(code: Int): Kind = when (code) {
            1 -> TROLLEY
            3 -> TRAM
            else -> BUS
        }
    }
}

/** Номер линии без букв-префиксов, чтобы «T6» и «6» совпадали. */
fun normalizeLine(line: String): String = line.trim().trimStart('T', 't')

data class Route(
    val id: String,
    val shortName: String,
    val longName: String,
    val kind: Kind,
    val color: Int,
)

data class Vehicle(
    val id: String,
    val kind: Kind,
    val line: String,
    val position: GeoPoint,
    val destination: String,
)

class GtfsData(
    val routes: List<Route>,
    val shapesByRoute: Map<String, List<List<GeoPoint>>>,
    val file: File,
    private val tripNames: Map<String, String>,
) {
    /**
     * Путь рейса по линии и конечной: ["Männiku", "Viru", "Metsakooli tee"].
     * Первый пункт — откуда, последний — куда, между ними — через что. Пусто, если такого рейса в расписании нет.
     */
    fun pathOf(vehicle: Vehicle): List<String> =
        tripNames[pathKey(vehicle.kind, vehicle.line, vehicle.destination)]
            ?.split(" - ")?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
}

/** Троллейбусы в расписании числятся автобусами, поэтому различаем только трамвай и всё остальное. */
internal fun pathKey(kind: Kind, line: String, destination: String): String {
    // «Maneeži» в расписании и «Maneezi» в живых данных — одна остановка
    val plain = Normalizer.normalize(destination.trim().lowercase(), Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")
    return "${kind == Kind.TRAM}|${normalizeLine(line)}|$plain"
}

/** Простой разбор строки CSV с учётом кавычек. */
private fun parseCsv(line: String): List<String> {
    val out = ArrayList<String>()
    val sb = StringBuilder()
    var quoted = false
    var i = 0
    while (i < line.length) {
        val c = line[i]
        when {
            quoted && c == '"' && i + 1 < line.length && line[i + 1] == '"' -> { sb.append('"'); i++ }
            c == '"' -> quoted = !quoted
            c == ',' && !quoted -> { out.add(sb.toString()); sb.setLength(0) }
            else -> sb.append(c)
        }
        i++
    }
    out.add(sb.toString())
    return out
}

/** Читает CSV-файл из архива построчно и отдаёт каждую строку как «имя столбца → значение».
 *  keepFirstColumn (имя столбца, нужные значения) пропускает лишние строки без разбора, если этот столбец первый:
 *  в stop_times.txt сотни тысяч строк, и полный разбор каждой на телефоне был бы медленным. */
internal fun ZipFile.forEachRow(
    name: String,
    keepFirstColumn: Pair<String, Set<String>>? = null,
    block: (Map<String, String>) -> Unit,
) {
    val entry = entries().toList().firstOrNull { it.name == name || it.name.endsWith("/$name") }
        ?: return
    BufferedReader(InputStreamReader(getInputStream(entry), Charsets.UTF_8)).use { reader ->
        val header = reader.readLine()?.removePrefix("\uFEFF")?.let(::parseCsv) ?: return
        val wanted = keepFirstColumn?.takeIf { header.first().trim() == it.first }?.second
        while (true) {
            val line = reader.readLine() ?: break
            if (line.isBlank()) continue
            if (wanted != null && !line.startsWith('"') && line.substringBefore(',').trim() !in wanted) continue
            val values = parseCsv(line)
            val row = HashMap<String, String>(header.size * 2)
            for (i in header.indices) row[header[i].trim()] = values.getOrElse(i) { "" }.trim()
            block(row)
        }
    }
}

private fun openConnection(url: String): HttpURLConnection {
    var current = url
    repeat(5) {
        val conn = URL(current).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 30_000
        conn.instanceFollowRedirects = false
        conn.setRequestProperty("User-Agent", "TallinnMaps/1.0 (Android)")
        val code = conn.responseCode
        if (code in 300..399) {
            val location = conn.getHeaderField("Location") ?: throw IllegalStateException("HTTP $code")
            current = URL(URL(current), location).toString()
            conn.disconnect()
        } else {
            if (code != 200) throw IllegalStateException("HTTP $code")
            return conn
        }
    }
    throw IllegalStateException("HTTP 3xx")
}

object GtfsLoader {
    private const val GTFS_URL = "https://eu-gtfs.remix.com/tallinn.zip"
    private const val MAX_AGE_MS = 24L * 60 * 60 * 1000

    /** Скачивает расписание Таллина (раз в сутки, дальше из кэша) и собирает маршруты с линиями. */
    fun load(context: Context): GtfsData {
        val file = File(context.cacheDir, "tallinn_gtfs.zip")
        val fresh = file.exists() && System.currentTimeMillis() - file.lastModified() < MAX_AGE_MS
        if (!fresh) {
            try {
                download(context, file)
            } catch (e: Exception) {
                // Без интернета лучше показать прошлое расписание, чем ничего
                if (!file.exists()) throw e
            }
        }

        ZipFile(file).use { zip ->
            val routes = ArrayList<Route>()
            zip.forEachRow("routes.txt") { r ->
                // Троллейбусы в расписании записаны автобусами, их выдаёт пометка в названии
                val kind = if (r["route_long_name"].orEmpty().contains("trollibuss", ignoreCase = true)) Kind.TROLLEY
                else Kind.fromGtfs(r["route_type"]?.toIntOrNull() ?: 3)
                val color = r["route_color"]?.takeIf { it.length == 6 }
                    ?.let { runCatching { Color.parseColor("#$it") }.getOrNull() }
                    ?: kind.color
                routes.add(
                    Route(
                        id = r["route_id"].orEmpty(),
                        shortName = r["route_short_name"].orEmpty(),
                        longName = r["route_long_name"].orEmpty(),
                        kind = kind,
                        color = color,
                    )
                )
            }

            // Какие линии (shape) относятся к какому маршруту
            val shapeIdsByRoute = HashMap<String, LinkedHashSet<String>>()
            // Сколько рейсов с каждым названием («Männiku - Viru - Metsakooli tee») у маршрута и конечной
            val nameCounts = HashMap<Pair<String, String>, HashMap<String, Int>>()
            zip.forEachRow("trips.txt") { t ->
                val tripName = t["trip_short_name"].orEmpty()
                if (tripName.isNotEmpty()) {
                    nameCounts.getOrPut(t["route_id"].orEmpty() to t["trip_headsign"].orEmpty()) { HashMap() }
                        .merge(tripName, 1, Int::plus)
                }
                val shapeId = t["shape_id"].orEmpty()
                if (shapeId.isNotEmpty()) {
                    shapeIdsByRoute.getOrPut(t["route_id"].orEmpty()) { LinkedHashSet() }.add(shapeId)
                }
            }
            val wanted = shapeIdsByRoute.values.flatten().toHashSet()

            // Точки линий: shape_id → [порядковый номер, широта, долгота]
            val rawShapes = HashMap<String, ArrayList<DoubleArray>>()
            zip.forEachRow("shapes.txt") { s ->
                val id = s["shape_id"].orEmpty()
                if (id in wanted) {
                    val lat = s["shape_pt_lat"]?.toDoubleOrNull()
                    val lon = s["shape_pt_lon"]?.toDoubleOrNull()
                    val seq = s["shape_pt_sequence"]?.toDoubleOrNull()
                    if (lat != null && lon != null && seq != null) {
                        rawShapes.getOrPut(id) { ArrayList() }.add(doubleArrayOf(seq, lat, lon))
                    }
                }
            }
            val shapes = rawShapes.mapValues { (_, pts) ->
                pts.sortBy { it[0] }
                pts.map { GeoPoint(it[1], it[2]) }
            }

            val shapesByRoute = shapeIdsByRoute.mapValues { (_, ids) -> ids.mapNotNull { shapes[it] } }

            val sorted = routes
                .filter { it.shortName.isNotEmpty() }
                .sortedWith(
                    compareBy<Route>({ it.kind.ordinal },
                        { normalizeLine(it.shortName).toIntOrNull() ?: Int.MAX_VALUE },
                        { it.shortName })
                )
            
            // Если к одной конечной ходят разные варианты, берём самый частый
            val routesById = routes.associateBy { it.id }
            val tripNames = HashMap<String, String>()
            for ((key, counts) in nameCounts) {
                val route = routesById[key.first] ?: continue
                tripNames[pathKey(route.kind, route.shortName, key.second)] = counts.maxByOrNull { it.value }!!.key
            }
            return GtfsData(sorted, shapesByRoute, file, tripNames)
        }
    }

    private fun download(context: Context, file: File) {
        val tmp = File(context.cacheDir, "tallinn_gtfs.part")
        val conn = openConnection(GTFS_URL)
        try {
            conn.inputStream.use { input -> tmp.outputStream().use { input.copyTo(it) } }
        } finally {
            conn.disconnect()
        }
        ZipFile(tmp).close() // оборванная загрузка не должна заменить рабочий файл
        if (!tmp.renameTo(file)) {
            tmp.copyTo(file, overwrite = true)
            tmp.delete()
        }
    }
}

object LiveLoader {
    private const val GPS_URL = "https://transport.tallinn.ee/gps.txt"

    /** Текущие координаты транспорта Таллина. */
    fun load(): List<Vehicle> {
        val conn = openConnection(GPS_URL)
        try {
            val text = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            return text.lineSequence().mapNotNull { line ->
                val f = line.split(',')
                if (f.size < 7) return@mapNotNull null
                val lon = f[2].toLongOrNull() ?: return@mapNotNull null
                val lat = f[3].toLongOrNull() ?: return@mapNotNull null
                Vehicle(
                    id = f[6],
                    kind = Kind.fromGps(f[0].toIntOrNull() ?: 2),
                    line = f[1],
                    position = GeoPoint(lat / 1_000_000.0, lon / 1_000_000.0),
                    destination = f.getOrElse(9) { "" },
                )
            }.toList()
        } finally {
            conn.disconnect()
        }
    }
}
