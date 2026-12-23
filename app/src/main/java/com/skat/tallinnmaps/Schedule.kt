package com.skat.tallinnmaps

import org.osmdroid.util.GeoPoint
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.zip.ZipFile

val TALLINN_ZONE: ZoneId = ZoneId.of("Europe/Tallinn")

data class Stop(val id: String, val name: String, val position: GeoPoint)

/** Одно направление маршрута: откуда и куда идёт основной вариант и остановки в порядке движения. */
data class Direction(val id: String, val from: String, val to: String, val stops: List<Stop>)

/** Одно отправление. Минуты считаются от начала дня расписания и бывают больше 1440 (рейс после полуночи). */
data class Departure(val minutes: Int, val headsign: String, val serviceId: String, val directionId: String)

/** По каким дням действует каждый график (service_id) из calendar.txt и calendar_dates.txt. */
class ServiceCalendar(
    private val weekly: Map<String, Weekly>,
    private val exceptions: Map<String, Map<LocalDate, Boolean>>,
) {
    class Weekly(val days: BooleanArray, val start: LocalDate, val end: LocalDate)

    fun isActive(serviceId: String, date: LocalDate): Boolean {
        exceptions[serviceId]?.get(date)?.let { return it }
        val w = weekly[serviceId] ?: return false
        return date >= w.start && date <= w.end && w.days[date.dayOfWeek.value - 1]
    }
}

class RouteSchedule(
    val directions: List<Direction>,
    private val departuresByStop: Map<String, List<Departure>>,
    private val calendar: ServiceCalendar,
) {
    /** Остановки, с которых в этом направлении можно уехать (без конечной). */
    fun boardingStops(direction: Direction): List<Stop> =
        direction.stops.filter { stop -> departuresByStop[stop.id].orEmpty().any { it.directionId == direction.id } }

    /** Отправления с остановки за день расписания; directionId = null означает оба направления. */
    fun departures(stopId: String, directionId: String?, date: LocalDate): List<Departure> =
        departuresByStop[stopId].orEmpty()
            .filter { (directionId == null || it.directionId == directionId) && calendar.isActive(it.serviceId, date) }
            .distinctBy { it.minutes to it.headsign }
            .sortedBy { it.minutes }

    /** Ближайшие отправления: сколько минут ждать и само отправление. Учитывает ночные рейсы вчерашнего дня. */
    fun upcoming(stopId: String, directionId: String?, now: LocalDateTime, limit: Int): List<Pair<Int, Departure>> {
        val today = now.toLocalDate()
        val minuteNow = now.hour * 60 + now.minute
        return listOf(-1L, 0L, 1L)
            .flatMap { shift ->
                departures(stopId, directionId, today.plusDays(shift))
                    .map { (it.minutes + shift.toInt() * 1440 - minuteNow) to it }
            }
            .filter { it.first in 0..1440 }
            .sortedBy { it.first }
            .take(limit)
    }
}

object ScheduleLoader {
    private val DATE = DateTimeFormatter.BASIC_ISO_DATE
    private val WEEK = listOf("monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday")

    private class Trip(val directionId: String, val headsign: String, val serviceId: String)
    private class Call(val seq: Int, val stopId: String, val minutes: Int?, val boarding: Boolean)

    /** Собирает расписание одного маршрута. Читает большой stop_times.txt, поэтому только в фоне. */
    fun load(file: File, routeId: String): RouteSchedule = ZipFile(file).use { zip ->
        val trips = HashMap<String, Trip>()
        zip.forEachRow("trips.txt") { t ->
            if (t["route_id"] == routeId) {
                trips[t["trip_id"].orEmpty()] =
                    Trip(t["direction_id"].orEmpty(), t["trip_headsign"].orEmpty(), t["service_id"].orEmpty())
            }
        }

        val calls = HashMap<String, ArrayList<Call>>()
        zip.forEachRow("stop_times.txt", keepFirstColumn = "trip_id" to trips.keys) { s ->
            val tripId = s["trip_id"].orEmpty()
            if (tripId in trips) {
                val time = s["departure_time"].orEmpty().ifEmpty { s["arrival_time"].orEmpty() }
                calls.getOrPut(tripId) { ArrayList() }.add(
                    Call(
                        seq = s["stop_sequence"]?.toIntOrNull() ?: 0,
                        stopId = s["stop_id"].orEmpty(),
                        minutes = parseMinutes(time),
                        boarding = s["pickup_type"] != "1",
                    )
                )
            }
        }
        calls.values.forEach { list -> list.sortBy { it.seq } }

        val usedStops = calls.values.flatMapTo(HashSet()) { list -> list.map { it.stopId } }
        val stops = HashMap<String, Stop>()
        zip.forEachRow("stops.txt") { s ->
            val id = s["stop_id"].orEmpty()
            val lat = s["stop_lat"]?.toDoubleOrNull()
            val lon = s["stop_lon"]?.toDoubleOrNull()
            if (id in usedStops && lat != null && lon != null) {
                stops[id] = Stop(id, s["stop_name"].orEmpty(), GeoPoint(lat, lon))
            }
        }

        val departures = HashMap<String, ArrayList<Departure>>()
        for ((tripId, list) in calls) {
            val trip = trips.getValue(tripId)
            // С последней остановки рейса уехать нельзя, поэтому её время не показываем
            for (call in list.dropLast(1)) {
                if (call.minutes == null || !call.boarding) continue
                departures.getOrPut(call.stopId) { ArrayList() }
                    .add(Departure(call.minutes, trip.headsign, trip.serviceId, trip.directionId))
            }
        }

        val directions = calls.entries.groupBy { trips.getValue(it.key).directionId }
            .toSortedMap()
            .map { (directionId, group) ->
                // Основа списка: самый частый вариант рейса. Остановки других вариантов вставляем после
                // предыдущей общей, а начало рейсов из парка (общей остановки ещё не было) ставим в конец.
                val patterns = group.map { entry -> entry.value.map { it.stopId } }
                    .groupingBy { it }.eachCount().entries
                    .sortedByDescending { it.value }.map { it.key }
                val order = ArrayList(patterns.first().distinct())
                val fromDepot = LinkedHashSet<String>()
                for (pattern in patterns.drop(1)) {
                    var at = -1
                    for (stopId in pattern) {
                        val known = order.indexOf(stopId)
                        when {
                            known >= 0 -> at = known
                            at >= 0 -> order.add(++at, stopId)
                            else -> fromDepot.add(stopId)
                        }
                    }
                }
                order.addAll(fromDepot.filter { it !in order })
                val headsign = group.map { trips.getValue(it.key).headsign }
                    .filter { it.isNotEmpty() }
                    .groupingBy { it }.eachCount().maxByOrNull { it.value }?.key
                val main = patterns.first().mapNotNull { stops[it] }
                Direction(
                    id = directionId,
                    from = main.firstOrNull()?.name.orEmpty(),
                    to = headsign ?: main.lastOrNull()?.name.orEmpty(),
                    stops = order.mapNotNull { stops[it] },
                )
            }
            .filter { it.stops.isNotEmpty() }

        RouteSchedule(directions, departures, readCalendar(zip))
    }

    private fun readCalendar(zip: ZipFile): ServiceCalendar {
        val weekly = HashMap<String, ServiceCalendar.Weekly>()
        zip.forEachRow("calendar.txt") { c ->
            val start = parseDate(c["start_date"])
            val end = parseDate(c["end_date"])
            if (start != null && end != null) {
                val days = BooleanArray(7) { c[WEEK[it]] == "1" }
                weekly[c["service_id"].orEmpty()] = ServiceCalendar.Weekly(days, start, end)
            }
        }
        val exceptions = HashMap<String, HashMap<LocalDate, Boolean>>()
        zip.forEachRow("calendar_dates.txt") { c ->
            val date = parseDate(c["date"])
            if (date != null) {
                exceptions.getOrPut(c["service_id"].orEmpty()) { HashMap() }[date] = c["exception_type"] == "1"
            }
        }
        return ServiceCalendar(weekly, exceptions)
    }

    private fun parseDate(text: String?): LocalDate? =
        text?.let { runCatching { LocalDate.parse(it, DATE) }.getOrNull() }

    /** «25:10:00» → 1510 минут. */
    private fun parseMinutes(text: String): Int? {
        val parts = text.split(':')
        val h = parts.getOrNull(0)?.trim()?.toIntOrNull() ?: return null
        val m = parts.getOrNull(1)?.toIntOrNull() ?: return null
        return h * 60 + m
    }
}

/** Минуты от начала дня → «ЧЧ:ММ»; 1510 превращается в «01:10». */
fun formatMinutes(minutes: Int): String = "%02d:%02d".format(minutes / 60 % 24, minutes % 60)
