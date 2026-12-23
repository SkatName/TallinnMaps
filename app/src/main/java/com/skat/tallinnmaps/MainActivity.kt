package com.skat.tallinnmaps

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.app.DatePickerDialog
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import org.osmdroid.config.Configuration
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.BoundingBox
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Polyline
import org.osmdroid.views.overlay.infowindow.InfoWindow
import java.text.SimpleDateFormat
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var map: MapView
    private lateinit var routeButton: Button
    private lateinit var scheduleButton: Button
    private lateinit var status: TextView

    private val background = Executors.newFixedThreadPool(2)
    private val handler = Handler(Looper.getMainLooper())

    private var gtfs: GtfsData? = null
    private var routesFailed = false
    private var routesLoading = false
    private var selectedRoute: Route? = null
    private val routeLines = ArrayList<Polyline>()
    private val vehicleMarkers = HashMap<String, Marker>()
    private val iconCache = HashMap<String, BitmapDrawable>()
    private var lastVehicles: List<Vehicle> = emptyList()

    private var schedule: RouteSchedule? = null
    private var scheduleFailed = false
    private var openScheduleWhenReady = false
    private val stopMarkers = ArrayList<Marker>()

    /** Маршрут, выбранный до пересоздания экрана (смена языка или поворот): вернём его после загрузки. */
    private var routeToRestore: String? = null

    private val refresher = object : Runnable {
        override fun run() {
            loadVehicles()
            handler.postDelayed(this, REFRESH_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // OpenStreetMap требует, чтобы приложение представлялось своим именем
        Configuration.getInstance().userAgentValue = packageName

        setContentView(R.layout.activity_main)
        title = getString(R.string.full_title)

        map = findViewById(R.id.map)
        routeButton = findViewById(R.id.route_button)
        scheduleButton = findViewById(R.id.schedule_button)
        status = findViewById(R.id.status)

        map.setTileSource(TileSourceFactory.MAPNIK)
        map.setMultiTouchControls(true)
        map.controller.setZoom(13.0)
        map.controller.setCenter(GeoPoint(59.4370, 24.7536))

        val townHall = Marker(map).apply {
            position = GeoPoint(59.4372, 24.7453)
            setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
            title = getString(R.string.town_hall)
        }
        map.overlays.add(townHall)

        routeButton.setOnClickListener { chooseRoute() }
        scheduleButton.setOnClickListener { openSchedule() }
        routeToRestore = savedInstanceState?.getString(STATE_ROUTE)
        loadRoutes()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_ROUTE, selectedRoute?.id ?: routeToRestore)
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        // На кнопке написан язык, на который она переключит
        menu.add(Menu.NONE, MENU_LANGUAGE, Menu.NONE, R.string.switch_language)
            .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId != MENU_LANGUAGE) return super.onOptionsItemSelected(item)
        val next = if (getString(R.string.locale_tag) == "et") "ru" else "et"
        // Android сам запоминает выбор и пересоздаёт экран на новом языке
        AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(next))
        return true
    }

    private fun loadRoutes() {
        routesLoading = true
        routesFailed = false
        routeButton.text = getString(R.string.routes_loading)
        background.execute {
            try {
                val data = GtfsLoader.load(applicationContext)
                runOnUiThread {
                    if (isDestroyed) return@runOnUiThread
                    gtfs = data
                    routesLoading = false
                    routeButton.text = getString(R.string.route_all)
                    showVehicles(lastVehicles)
                    val restored = data.routes.firstOrNull { it.id == routeToRestore }
                    routeToRestore = null
                    if (restored != null) selectRoute(restored)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (isDestroyed) return@runOnUiThread
                    routesLoading = false
                    routesFailed = true
                    routeButton.text = getString(R.string.routes_retry)
                    Toast.makeText(this, getString(R.string.routes_error, e.message), Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun chooseRoute(forSchedule: Boolean = false) {
        val data = gtfs
        if (data == null) {
            if (routesFailed && !routesLoading) loadRoutes()
            else Toast.makeText(this, R.string.routes_loading, Toast.LENGTH_SHORT).show()
            return
        }
        val builder = AlertDialog.Builder(this).setTitle(R.string.route_dialog_title)
        if (!forSchedule) {
            builder.setNeutralButton(R.string.route_all_item) { _, _ -> selectRoute(null) }
        }
        builder.setNegativeButton(R.string.close, null)

        val density = resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()
        val content = LinearLayout(builder.context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), dp(12))
        }
        builder.setView(ScrollView(builder.context).apply { addView(content) })
        val dialog = builder.create()

        val (night, day) = data.routes.partition { it.longName.startsWith(NIGHT_PREFIX) }
        val sections = listOf(
            R.string.section_buses to day.filter { kindFor(it) == Kind.BUS },
            R.string.section_trolleys to day.filter { kindFor(it) == Kind.TROLLEY },
            R.string.section_trams to day.filter { kindFor(it) == Kind.TRAM },
            R.string.section_night to night,
        )
        for ((title, routes) in sections) {
            if (routes.isEmpty()) continue
            content.addView(TextView(builder.context).apply {
                setText(title)
                textSize = 16f
                setTypeface(typeface, Typeface.BOLD)
                setPadding(0, dp(12), 0, dp(6))
            })
            for (rowRoutes in routes.chunked(TILES_PER_ROW)) {
                val row = LinearLayout(builder.context)
                for (i in 0 until TILES_PER_ROW) {
                    // Пустые места в последнем ряду держат одинаковую ширину плиток
                    val route = rowRoutes.getOrNull(i)
                    val tile = if (route == null) View(builder.context) else routeTile(builder.context, route) {
                        dialog.dismiss()
                        selectRoute(route)
                        if (forSchedule) openSchedule()
                    }
                    row.addView(tile, LinearLayout.LayoutParams(0, dp(52), 1f).apply {
                        setMargins(dp(3), dp(3), dp(3), dp(3))
                    })
                }
                content.addView(row)
            }
        }
        dialog.show()
    }

    /** Цветной квадратик с номером маршрута; цвет тот же, что у транспорта на карте. */
    private fun routeTile(context: Context, route: Route, onClick: () -> Unit): TextView {
        val density = resources.displayMetrics.density
        val shape = GradientDrawable().apply {
            cornerRadius = 10 * density
            setColor(kindFor(route).color)
            if (route == selectedRoute) setStroke((4 * density).toInt(), android.graphics.Color.parseColor("#FFC107"))
        }
        val ripple = ColorStateList.valueOf(android.graphics.Color.parseColor("#66FFFFFF"))
        return TextView(context).apply {
            text = route.shortName
            contentDescription = labelFor(route)
            gravity = Gravity.CENTER
            textSize = 18f
            maxLines = 1
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(android.graphics.Color.WHITE)
            background = RippleDrawable(ripple, shape, null)
            setOnClickListener { onClick() }
            setOnLongClickListener {
                Toast.makeText(this@MainActivity, labelFor(route), Toast.LENGTH_LONG).show()
                true
            }
        }
    }

    private fun selectRoute(route: Route?) {
        selectedRoute = route
        map.overlays.removeAll(routeLines.toSet())
        routeLines.clear()
        clearStops()

        if (route == null) {
            routeButton.text = getString(R.string.route_all)
        } else {
            routeButton.text = "${getString(kindFor(route).titleRes)} ${route.shortName}"
            val density = resources.displayMetrics.density
            val shapes = gtfs?.shapesByRoute?.get(route.id).orEmpty()
            for (points in shapes) {
                if (points.size < 2) continue
                val line = Polyline(map).apply {
                    setPoints(points)
                    outlinePaint.color = route.color
                    outlinePaint.strokeWidth = 6 * density
                    outlinePaint.strokeCap = Paint.Cap.ROUND
                }
                routeLines.add(line)
                map.overlays.add(0, line)
            }
            val all = shapes.flatten()
            if (all.size >= 2) {
                map.zoomToBoundingBox(BoundingBox.fromGeoPoints(all), true, (48 * density).toInt())
            } else {
                Toast.makeText(this, R.string.route_no_shape, Toast.LENGTH_SHORT).show()
            }
            loadSchedule(route)
        }
        showVehicles(lastVehicles)
    }

    private fun clearStops() {
        schedule = null
        scheduleFailed = false
        openScheduleWhenReady = false
        for (marker in stopMarkers) map.overlays.remove(marker)
        stopMarkers.clear()
    }

    private fun loadSchedule(route: Route) {
        val file = gtfs?.file ?: return
        scheduleFailed = false
        background.execute {
            val result = runCatching { ScheduleLoader.load(file, route.id) }
            runOnUiThread {
                // Пока читали файл, могли выбрать другой маршрут
                if (isDestroyed || selectedRoute != route) return@runOnUiThread
                val loaded = result.getOrNull()
                if (loaded == null) {
                    scheduleFailed = true
                    openScheduleWhenReady = false
                    Toast.makeText(this, R.string.schedule_error, Toast.LENGTH_LONG).show()
                    return@runOnUiThread
                }
                schedule = loaded
                showStops(loaded, route)
                if (openScheduleWhenReady) {
                    openScheduleWhenReady = false
                    chooseDirection(loaded, route)
                }
            }
        }
    }

    private fun showStops(schedule: RouteSchedule, route: Route) {
        val icon = stopIcon(route.color)
        // Под значками транспорта, но над линией маршрута
        var index = routeLines.size
        for (stop in schedule.directions.flatMap { it.stops }.distinctBy { it.id }) {
            val marker = Marker(map).apply {
                position = stop.position
                this.icon = icon
                title = stop.name
                setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
                setOnMarkerClickListener { _, _ ->
                    showTimes(schedule, route, stop, null, today())
                    true
                }
            }
            stopMarkers.add(marker)
            map.overlays.add(index++, marker)
        }
        map.invalidate()
    }

    private fun stopIcon(color: Int): BitmapDrawable {
        val density = resources.displayMetrics.density
        // Картинка больше самого кружка, чтобы по остановке было легко попасть пальцем
        val size = (28 * density).toInt()
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
        canvas.drawCircle(size / 2f, size / 2f, 6 * density, paint)
        paint.color = android.graphics.Color.WHITE
        canvas.drawCircle(size / 2f, size / 2f, 3.5f * density, paint)
        return BitmapDrawable(resources, bitmap)
    }

    private fun openSchedule() {
        val route = selectedRoute
        if (route == null) {
            chooseRoute(forSchedule = true)
            return
        }
        val loaded = schedule
        if (loaded != null) {
            chooseDirection(loaded, route)
            return
        }
        openScheduleWhenReady = true
        Toast.makeText(this, R.string.schedule_loading, Toast.LENGTH_SHORT).show()
        if (scheduleFailed) loadSchedule(route)
    }

    private fun chooseDirection(schedule: RouteSchedule, route: Route) {
        val directions = schedule.directions
        when (directions.size) {
            0 -> Toast.makeText(this, R.string.schedule_empty, Toast.LENGTH_LONG).show()
            1 -> chooseStop(schedule, route, directions[0])
            else -> AlertDialog.Builder(this)
                .setTitle(getString(R.string.direction_title, "${getString(kindFor(route).titleRes)} ${route.shortName}"))
                .setItems(directions.map { directionLabel(it) }.toTypedArray()) { _, which ->
                    chooseStop(schedule, route, directions[which])
                }
                .show()
        }
    }

    private fun directionLabel(d: Direction): String = "${d.from} → ${d.to}"

    private fun chooseStop(schedule: RouteSchedule, route: Route, direction: Direction) {
        val stops = schedule.boardingStops(direction)
        AlertDialog.Builder(this)
            .setTitle(directionLabel(direction))
            .setItems(stops.map { it.name }.toTypedArray()) { _, which ->
                showTimes(schedule, route, stops[which], direction.id, today())
            }
            .show()
    }

    private fun today(): LocalDate = LocalDate.now(TALLINN_ZONE)

    private fun showTimes(schedule: RouteSchedule, route: Route, stop: Stop, directionId: String?, date: LocalDate) {
        AlertDialog.Builder(this)
            .setTitle("${stop.name} · ${getString(kindFor(route).titleRes)} ${route.shortName}")
            .setMessage(timesText(schedule, stop, directionId, date))
            .setPositiveButton(R.string.close, null)
            .setNeutralButton(R.string.other_day) { _, _ ->
                DatePickerDialog(this, { _, y, m, d ->
                    showTimes(schedule, route, stop, directionId, LocalDate.of(y, m + 1, d))
                }, date.year, date.monthValue - 1, date.dayOfMonth).show()
            }
            .show()
    }

    private fun timesText(schedule: RouteSchedule, stop: Stop, directionId: String?, date: LocalDate): CharSequence {
        val text = SpannableStringBuilder()
        fun bold(line: String) {
            val start = text.length
            text.append(line).append('\n')
            text.setSpan(StyleSpan(Typeface.BOLD), start, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }

        if (date == today()) {
            val next = schedule.upcoming(stop.id, directionId, LocalDateTime.now(TALLINN_ZONE), 3)
            if (next.isNotEmpty()) {
                bold(getString(R.string.next_title))
                for ((wait, departure) in next) {
                    text.append(formatMinutes(departure.minutes)).append(" · ")
                        .append(waitText(wait))
                    if (departure.headsign.isNotEmpty()) text.append(" → ").append(departure.headsign)
                    text.append('\n')
                }
                text.append('\n')
            }
        }

        val day = date.format(DateTimeFormatter.ofPattern("d MMMM, EEEE", Locale.forLanguageTag(getString(R.string.locale_tag))))
        bold(day)
        val all = schedule.departures(stop.id, directionId, date)
        if (all.isEmpty()) text.append(getString(R.string.no_departures))
        // Группы по часу: «07:  05  20  35»; рейсы после полуночи идут последними
        for ((hour, group) in all.groupBy { it.minutes / 60 }) {
            text.append("%02d:  ".format(hour % 24))
                .append(group.map { "%02d".format(it.minutes % 60) }.distinct().joinToString("  "))
                .append('\n')
        }
        return text
    }

    private fun waitText(minutes: Int): String = when {
        minutes == 0 -> getString(R.string.wait_now)
        minutes < 60 -> getString(R.string.wait_minutes, minutes)
        else -> getString(R.string.wait_hours, minutes / 60, minutes % 60)
    }

    private fun loadVehicles() {
        background.execute {
            try {
                val vehicles = LiveLoader.load()
                runOnUiThread {
                    if (isDestroyed) return@runOnUiThread
                    lastVehicles = vehicles
                    showVehicles(vehicles)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (isDestroyed) return@runOnUiThread
                    status.text = getString(R.string.live_error)
                }
            }
        }
    }

    /** Номера линий, по которым сейчас ходят троллейбусы (по живым данным). */
    private fun trolleyLines(): Set<String> =
        lastVehicles.filter { it.kind == Kind.TROLLEY }.map { normalizeLine(it.line) }.toSet()

    /** В расписании троллейбусы могут числиться автобусами: уточняем по живым данным. */
    private fun kindFor(route: Route): Kind =
        if (route.kind == Kind.BUS && normalizeLine(route.shortName) in trolleyLines()) Kind.TROLLEY
        else route.kind

    private fun labelFor(route: Route): String =
        "${getString(kindFor(route).titleRes)} ${route.shortName} — ${route.longName}"

    private fun sameFamily(a: Kind, b: Kind): Boolean =
        a == b || (a != Kind.TRAM && b != Kind.TRAM)

    private fun matches(vehicle: Vehicle, route: Route?): Boolean =
        route == null || (sameFamily(vehicle.kind, route.kind) &&
            normalizeLine(vehicle.line) == normalizeLine(route.shortName))

    private fun showVehicles(vehicles: List<Vehicle>) {
        val route = selectedRoute
        val visible = vehicles.filter { matches(it, route) }
        val seen = HashSet<String>()

        for (v in visible) {
            val key = "${v.kind}-${v.id}"
            seen.add(key)
            val marker = vehicleMarkers.getOrPut(key) {
                Marker(map).apply {
                    setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
                    setOnMarkerClickListener { clicked, _ ->
                        val wasOpen = clicked.isInfoWindowShown
                        InfoWindow.closeAllInfoWindowsOn(map)
                        if (!wasOpen) clicked.showInfoWindow()
                        true
                    }
                    map.overlays.add(this)
                }
            }
            marker.icon = iconFor(v)
            marker.title = "${getString(v.kind.titleRes)} ${normalizeLine(v.line)}"
            marker.snippet = pathText(v)
            // Последним: смена позиции перерисовывает открытую подсказку уже с новым текстом
            marker.position = v.position
        }

        val gone = vehicleMarkers.keys.filter { it !in seen }
        for (key in gone) {
            vehicleMarkers.remove(key)?.let {
                it.closeInfoWindow()
                map.overlays.remove(it)
            }
        }

        val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        status.text = getString(R.string.live_status, visible.size, time)
        map.invalidate()
    }

    /** Текст подсказки: откуда, через что и куда едет транспорт (osmdroid показывает его как HTML). */
    private fun pathText(v: Vehicle): String {
        val path = gtfs?.pathOf(v).orEmpty()
        val lines = ArrayList<String>()
        fun add(label: Int, value: String) {
            lines.add("<b>${getString(label)}</b> ${TextUtils.htmlEncode(value)}")
        }
        if (path.size >= 2) {
            add(R.string.path_from, path.first())
            if (path.size > 2) add(R.string.path_via, path.subList(1, path.size - 1).joinToString(", "))
        }
        val destination = path.lastOrNull() ?: v.destination
        if (destination.isNotEmpty()) add(R.string.path_to, destination)
        return lines.joinToString("<br>")
    }

    private fun iconFor(v: Vehicle): BitmapDrawable {
        val label = normalizeLine(v.line)
        return iconCache.getOrPut("${v.kind}-$label") {
            val density = resources.displayMetrics.density
            val size = (26 * density).toInt()
            val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = v.kind.color }
            val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = android.graphics.Color.WHITE
                style = Paint.Style.STROKE
                strokeWidth = 2 * density
            }
            val r = size / 2f
            canvas.drawCircle(r, r, r - density, fill)
            canvas.drawCircle(r, r, r - density, border)
            val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = android.graphics.Color.WHITE
                textAlign = Paint.Align.CENTER
                isFakeBoldText = true
                textSize = (if (label.length > 2) 9 else 11) * density
            }
            canvas.drawText(label, r, r - (text.descent() + text.ascent()) / 2, text)
            BitmapDrawable(resources, bitmap)
        }
    }

    override fun onResume() {
        super.onResume()
        map.onResume()
        handler.post(refresher)
    }

    override fun onPause() {
        handler.removeCallbacks(refresher)
        map.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        background.shutdownNow()
        super.onDestroy()
    }

    companion object {
        private const val REFRESH_MS = 10_000L
        private const val MENU_LANGUAGE = 1
        private const val STATE_ROUTE = "route"
        private const val TILES_PER_ROW = 5
        private const val NIGHT_PREFIX = "ÖÖ"
    }
}
