package com.example.venuswidget

import android.content.Context
import androidx.core.content.edit
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.roundToInt

/** Стан зовнішньої мережі в квартирі, як ми його оцінюємо за поведінкою станції. */
enum class GridState(val title: String) {
    PRESENT("Мережа є"),
    ABSENT("Мережі немає"),
    UNKNOWN("Мережа: невідомо"),
}

/** Що зараз робить батарея станції. */
enum class Flow(val title: String) {
    CHARGING("заряджається"),
    DISCHARGING("розряджається"),
    EXPORTING("віддає в мережу"),
    IDLE("простоює"),
}

data class StationStatus(
    /** false: станцію не вдалося опитати (дані нижче з попереднього разу). */
    val online: Boolean,
    val grid: GridState,
    /** З якого часу триває поточний стан мережі (0 = невідомо). */
    val gridSince: Long,
    val flow: Flow?,
    /** Оцінка потужності батареї, Вт: + заряд, - розряд. */
    val batteryPower: Int?,
    val soc: Int?,
    val mode: String?,
    val ongridPower: Int?,
    val offgridPower: Int?,
    val updatedAt: Long,
    val note: String,
)

/** Зміна стану мережі, про яку треба сповістити. */
data class GridEvent(val from: GridState, val to: GridState, val status: StationStatus)

/**
 * Опитує станцію та визначає стан мережі.
 *
 * Ключова ознака (за задумом користувача): батарея почала розряджатися, отже мережа зникла;
 * почала заряджатися, отже мережа повернулась. Поля bat_power станція не повертає,
 * тому напрям визначаємо за зміною залишку ємності bat_capacity за кілька хвилин,
 * а заряд від мережі ще й одразу видно за від'ємним ongrid_power.
 *
 * Віддача в мережу (ongrid_power > 0) теж розряджає батарею, але можлива лише
 * за наявності мережі, тому вважається ознакою «мережа є».
 */
class StationRepository(val context: Context) {

    companion object {
        /** Поріг потужності через мережевий порт, Вт. */
        private const val GRID_W = 20
        /** Поріг потужності батареї за зміною ємності, Вт (менше вважаємо простоєм/власним споживанням). */
        private const val BATTERY_W = 25
        /** Вікно, за яким рахуємо зміну ємності. */
        private const val WINDOW_MIN_MS = 3 * 60_000L
        private const val WINDOW_MAX_MS = 15 * 60_000L
        /**
         * Як часто дозволено автоматичний пошук станції, коли вона не відповідає.
         * Широкомовний запит — не частіше ніж раз на 30 хв, перебір /24 — раз на 6 год.
         * Часті пошуки, схоже, перезавантажували станцію; кнопка «Знайти» ці межі не враховує.
         */
        private const val AUTO_BROADCAST_MS = 30 * 60_000L
        private const val AUTO_SCAN_MS = 6 * 60 * 60_000L
        /** Як часто оновлювати графік YASNO. */
        private const val SCHEDULE_TTL_MS = 30 * 60_000L
    }

    private val prefs = context.getSharedPreferences("station", Context.MODE_PRIVATE)
    private val client = MarstekClient(context)

    var stationIp: String?
        get() = prefs.getString("ip", null)
        set(value) = prefs.edit { putString("ip", value) }

    /** Черга відключень YASNO, наприклад "19.1". */
    var group: String?
        get() = prefs.getString("group", null)
        set(value) = prefs.edit {
            putString("group", value)
            remove("schedule_json")
            putLong("schedule_at", 0)
        }

    var address: String?
        get() = prefs.getString("address", null)
        set(value) = prefs.edit { putString("address", value) }

    /** Пошук станції на вимогу користувача: з перебором /24. */
    suspend fun discover(): MarstekClient.Device? = discover(fullScan = true)

    private suspend fun discover(fullScan: Boolean): MarstekClient.Device? {
        val now = System.currentTimeMillis()
        prefs.edit {
            putLong("discover_at", now)
            if (fullScan) putLong("scan_at", now)
        }
        val device = client.discover(fullScan)
        if (device != null) stationIp = device.ip
        return device
    }

    /**
     * Автоматичний пошук, коли станція не відповідає за відомою адресою (чи адреси ще немає).
     * null, якщо пошук зараз не дозволено або станцію не знайдено.
     */
    private suspend fun autoDiscover(now: Long): MarstekClient.Device? {
        if (now - prefs.getLong("discover_at", 0) < AUTO_BROADCAST_MS) return null
        val fullScan = now - prefs.getLong("scan_at", 0) >= AUTO_SCAN_MS
        return discover(fullScan)
    }

    // ---------------------------------------------------------------- станція

    /**
     * Опитує станцію, оновлює стан мережі й повертає подію, якщо стан змінився.
     * @param withMode чи питати ще й режим роботи (зайвий запит при частому опитуванні).
     */
    suspend fun refresh(withMode: Boolean = true): Pair<StationStatus, GridEvent?> {
        val now = System.currentTimeMillis()
        val prev = last()

        if (!client.hasWifi()) return offline(prev, now, "телефон не в Wi-Fi") to null

        // Станція не відповіла — просто чекаємо наступного циклу, а не шукаємо її одразу:
        // поки вона перезавантажується, сплески пакетів лише заважають їй піднятися.
        var ip = stationIp
        var es = ip?.let { client.query(it, "ES.GetStatus") }
        if (es == null) {
            val found = autoDiscover(now)
            if (found != null && found.ip != ip) {
                ip = found.ip
                es = client.query(ip, "ES.GetStatus")
            }
        }
        if (ip == null || es == null) {
            val note = if (ip == null) "станцію не знайдено" else "станція не відповідає"
            return offline(prev, now, note) to null
        }

        val bat = client.query(ip, "Bat.GetStatus")
        val modeResult = if (withMode) client.query(ip, "ES.GetMode") else null

        val ongrid = es.intOrNull("ongrid_power")
        val offgrid = es.intOrNull("offgrid_power")
        val soc = bat?.intOrNull("soc") ?: es.intOrNull("bat_soc")
        val capacity = bat?.doubleOrNull("bat_capacity")
            ?: es.doubleOrNull("bat_cap")?.let { cap -> soc?.let { cap * it / 100.0 } }

        val batteryPower = capacity?.let { trend(now, it) }
        val flow = when {
            ongrid != null && ongrid < -GRID_W -> Flow.CHARGING
            ongrid != null && ongrid > GRID_W -> Flow.EXPORTING
            batteryPower != null && batteryPower > BATTERY_W -> Flow.CHARGING
            batteryPower != null && batteryPower < -BATTERY_W -> Flow.DISCHARGING
            else -> Flow.IDLE
        }

        // Лічильник енергії з мережі виріс: мережа точно була.
        val gridIn = es.longOrNull("total_grid_input_energy")
        val prevGridIn = prefs.getLong("grid_in", -1)
        if (gridIn != null) prefs.edit { putLong("grid_in", gridIn) }
        val gridInGrew = gridIn != null && prevGridIn >= 0 && gridIn > prevGridIn

        val oldGrid = prev?.grid ?: GridState.UNKNOWN
        val newGrid = when (flow) {
            Flow.CHARGING, Flow.EXPORTING -> GridState.PRESENT
            Flow.DISCHARGING -> GridState.ABSENT
            // Простій: лишаємо попередній висновок (світло є, батарея повна, нічого не відбувається).
            Flow.IDLE -> if (gridInGrew) GridState.PRESENT else oldGrid
        }
        val since = if (newGrid != oldGrid || prev?.gridSince == 0L) now else prev?.gridSince ?: now

        val note = when (flow) {
            // Заряд від мережі точніше видно на мережевому порту, ніж за зміною ємності.
            Flow.CHARGING -> "станція заряджається" +
                watts(if (ongrid != null && ongrid < -GRID_W) ongrid else batteryPower)
            Flow.DISCHARGING -> "станція розряджається" + watts(batteryPower)
            Flow.EXPORTING -> "станція віддає в мережу" + watts(ongrid)
            Flow.IDLE -> "станція простоює"
        }

        val status = StationStatus(
            online = true,
            grid = newGrid,
            gridSince = since,
            flow = flow,
            batteryPower = batteryPower,
            soc = soc,
            mode = modeResult?.optString("mode") ?: prev?.mode,
            ongridPower = ongrid,
            offgridPower = offgrid,
            updatedAt = now,
            note = note,
        )
        save(status)
        // Сповіщаємо про зміну стану; з «невідомо» лише про зникнення мережі.
        val event = if (newGrid != oldGrid && (oldGrid != GridState.UNKNOWN || newGrid == GridState.ABSENT)) {
            GridEvent(oldGrid, newGrid, status)
        } else null
        return status to event
    }

    private fun watts(w: Int?) = w?.let { " ≈ ${abs(it)} Вт" } ?: ""

    /**
     * Зберігає вибірку ємності й повертає середню потужність батареї (Вт) за останні 3–15 хвилин.
     * null, якщо даних ще замало.
     */
    private fun trend(now: Long, capacity: Double): Int? {
        val samples = (prefs.getString("samples", "") ?: "")
            .split(';').mapNotNull { s ->
                val p = s.split(':')
                if (p.size == 2) p[0].toLongOrNull()?.let { t -> p[1].toDoubleOrNull()?.let { t to it } } else null
            }
            .filter { now - it.first <= WINDOW_MAX_MS } + (now to capacity)
        prefs.edit { putString("samples", samples.joinToString(";") { "${it.first}:${it.second}" }) }

        // Найсвіжіша вибірка, старша за 3 хв: так початок розряду помітно якнайшвидше.
        val base = samples.lastOrNull { now - it.first >= WINDOW_MIN_MS } ?: return null
        val hours = (now - base.first) / 3_600_000.0
        return ((capacity - base.second) / hours).roundToInt()
    }

    private fun offline(prev: StationStatus?, now: Long, note: String): StationStatus {
        val s = (prev ?: StationStatus(
            online = false, grid = GridState.UNKNOWN, gridSince = 0, flow = null, batteryPower = null,
            soc = null, mode = null, ongridPower = null, offgridPower = null, updatedAt = now, note = note,
        )).copy(online = false, note = note, updatedAt = now)
        save(s)
        return s
    }

    private fun save(s: StationStatus) {
        prefs.edit {
            putBoolean("online", s.online)
            putString("grid", s.grid.name)
            putLong("grid_since", s.gridSince)
            putString("flow", s.flow?.name)
            putInt("bat_power", s.batteryPower ?: Int.MIN_VALUE)
            putInt("soc", s.soc ?: -1)
            putString("mode", s.mode)
            putInt("ongrid", s.ongridPower ?: Int.MIN_VALUE)
            putInt("offgrid", s.offgridPower ?: Int.MIN_VALUE)
            putLong("updated", s.updatedAt)
            putString("note", s.note)
        }
    }

    /** Останній збережений стан (для віджета й екрана без нового опитування). */
    fun last(): StationStatus? {
        val grid = prefs.getString("grid", null) ?: return null
        return StationStatus(
            online = prefs.getBoolean("online", false),
            grid = runCatching { GridState.valueOf(grid) }.getOrDefault(GridState.UNKNOWN),
            gridSince = prefs.getLong("grid_since", 0),
            flow = prefs.getString("flow", null)?.let { runCatching { Flow.valueOf(it) }.getOrNull() },
            batteryPower = prefs.getInt("bat_power", Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE },
            soc = prefs.getInt("soc", -1).takeIf { it >= 0 },
            mode = prefs.getString("mode", null),
            ongridPower = prefs.getInt("ongrid", Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE },
            offgridPower = prefs.getInt("offgrid", Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE },
            updatedAt = prefs.getLong("updated", 0),
            note = prefs.getString("note", "") ?: "",
        )
    }

    // ---------------------------------------------------------------- графік

    /** Оновлює графік обраної черги, якщо кеш застарів. Помилки мережі не критичні. */
    suspend fun refreshSchedule(force: Boolean = false) {
        val g = group ?: return
        val age = System.currentTimeMillis() - prefs.getLong("schedule_at", 0)
        if (!force && age < SCHEDULE_TTL_MS) return
        try {
            val json = ScheduleClient.plannedOutages(g)
            prefs.edit {
                putString("schedule_json", json)
                putLong("schedule_at", System.currentTimeMillis())
                remove("schedule_error")
            }
        } catch (e: Exception) {
            prefs.edit { putString("schedule_error", e.message ?: e.javaClass.simpleName) }
        }
    }

    fun schedule(): List<DaySchedule>? = prefs.getString("schedule_json", null)?.let {
        runCatching { Schedule.parse(it) }.getOrNull()
    }

    val scheduleFetchedAt: Long get() = prefs.getLong("schedule_at", 0)
    val scheduleError: String? get() = prefs.getString("schedule_error", null)
}

private fun JSONObject.intOrNull(key: String): Int? =
    if (has(key) && !isNull(key)) optDouble(key).takeIf { !it.isNaN() }?.roundToInt() else null

private fun JSONObject.doubleOrNull(key: String): Double? =
    if (has(key) && !isNull(key)) optDouble(key).takeIf { !it.isNaN() } else null

private fun JSONObject.longOrNull(key: String): Long? =
    if (has(key) && !isNull(key)) optLong(key) else null
