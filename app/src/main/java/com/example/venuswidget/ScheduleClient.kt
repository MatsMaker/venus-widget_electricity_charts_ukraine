package com.example.venuswidget

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.LocalDate
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneOffset

/**
 * Графіки планових відключень YASNO (Київ, ДТЕК Київські електромережі).
 *
 * Той самий публічний API, яким користується сайт і застосунок YASNO:
 *  - addresses/v2/streets, houses, group: визначення черги за адресою;
 *  - planned-outages: графік усіх черг на сьогодні та завтра.
 */
object ScheduleClient {

    private const val BASE = "https://app.yasno.ua/api/blackout-service/public/shutdowns"
    private const val REGION = 25   // Київ
    private const val DSO = 902     // ДТЕК Київські електромережі

    data class Item(val id: Int, val name: String)

    suspend fun streets(query: String): List<Item> =
        items(get("$BASE/addresses/v2/streets?regionId=$REGION&dsoId=$DSO&query=${enc(query)}"))

    suspend fun houses(streetId: Int, query: String): List<Item> =
        items(get("$BASE/addresses/v2/houses?regionId=$REGION&dsoId=$DSO&streetId=$streetId&query=${enc(query)}"))

    /** Черга будинку у форматі YASNO, наприклад "19.1". */
    suspend fun group(streetId: Int, houseId: Int): String? {
        val js = JSONObject(
            get("$BASE/addresses/v2/group?regionId=$REGION&dsoId=$DSO&streetId=$streetId&houseId=$houseId")
        )
        if (!js.has("group")) return null
        return "${js.getInt("group")}.${js.optInt("subgroup", 1)}"
    }

    /** Сирий JSON графіка однієї черги (зберігаємо як є, розбираємо при показі). */
    suspend fun plannedOutages(group: String): String? {
        val all = JSONObject(get("$BASE/regions/$REGION/dsos/$DSO/planned-outages"))
        return all.optJSONObject(group)?.toString()
    }

    private suspend fun get(url: String): String = withContext(Dispatchers.IO) {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15000
        conn.readTimeout = 15000
        conn.setRequestProperty("Accept", "application/json")
        conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Android) VenusWidget")
        try {
            if (conn.responseCode != 200) error("YASNO: HTTP ${conn.responseCode}")
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun items(json: String): List<Item> {
        val arr = JSONArray(json)
        return (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            Item(o.getInt("id"), o.getString("value"))
        }
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
}

/** Відрізок графіка: [start, end) у мілісекундах epoch. */
data class Slot(val start: Long, val end: Long, val type: String) {
    /** Будь-який тип, крім NotPlanned, вважаємо відключенням (Definite, а також можливі інші). */
    val isOutage: Boolean get() = type != "NotPlanned"
}

data class DaySchedule(val date: LocalDate, val status: String, val slots: List<Slot>)

/** Що каже графік прямо зараз. */
data class ScheduleNow(
    /** null: на цей момент графіка немає. */
    val outageNow: Boolean?,
    /** Коли зміниться стан за графіком (null: до кінця відомих даних змін немає). */
    val nextChange: Long?,
    /** Статус дня, якщо графік не діє (наприклад, аварійні відключення). */
    val dayStatus: String?,
)

object Schedule {

    fun parse(json: String): List<DaySchedule> {
        val o = JSONObject(json)
        return listOf("today", "tomorrow").mapNotNull { key ->
            val day = o.optJSONObject(key) ?: return@mapNotNull null
            val dateTime = OffsetDateTime.parse(day.getString("date"))
            val date = dateTime.toLocalDate()
            val offset = dateTime.offset
            val arr = day.optJSONArray("slots") ?: JSONArray()
            val slots = (0 until arr.length()).map {
                val s = arr.getJSONObject(it)
                Slot(
                    start = at(date, s.getInt("start"), offset),
                    end = at(date, s.getInt("end"), offset),
                    type = s.getString("type"),
                )
            }
            DaySchedule(date, day.optString("status"), slots)
        }
    }

    /** Хвилини від початку доби -> момент часу (1440 = опівніч наступного дня). */
    private fun at(date: LocalDate, minutes: Int, offset: ZoneOffset): Long {
        val d = date.plusDays((minutes / 1440).toLong())
        val m = minutes % 1440
        return d.atTime(LocalTime.of(m / 60, m % 60)).toInstant(offset).toEpochMilli()
    }

    fun now(days: List<DaySchedule>, now: Long = System.currentTimeMillis()): ScheduleNow {
        val today = days.firstOrNull { day ->
            day.slots.isNotEmpty() && day.slots.first().start <= now && now < day.slots.last().end
        }
        if (today != null && today.status != "ScheduleApplies") {
            return ScheduleNow(null, null, statusText(today.status))
        }
        // Склеюємо дні, де графік діє, і шукаємо найближчу зміну «є світло / немає світла».
        val slots = days.filter { it.status == "ScheduleApplies" }.flatMap { it.slots }.sortedBy { it.start }
        val i = slots.indexOfFirst { now >= it.start && now < it.end }
        if (i < 0) return ScheduleNow(null, null, null)
        val outage = slots[i].isOutage
        var j = i
        while (j + 1 < slots.size && slots[j + 1].isOutage == outage && slots[j + 1].start == slots[j].end) j++
        val next = if (j + 1 < slots.size) slots[j].end else null
        return ScheduleNow(outage, next, null)
    }

    /** Відключення (склеєні) у межах дня, для показу списком. */
    fun outages(day: DaySchedule): List<Pair<Long, Long>> {
        val out = mutableListOf<Pair<Long, Long>>()
        for (s in day.slots.filter { it.isOutage }) {
            val last = out.lastOrNull()
            if (last != null && last.second == s.start) out[out.size - 1] = last.first to s.end
            else out += s.start to s.end
        }
        return out
    }

    fun statusText(status: String): String = when (status) {
        "ScheduleApplies" -> "графік діє"
        "WaitingForSchedule" -> "графік ще не оприлюднено"
        "EmergencyShutdowns" -> "аварійні відключення, графік не діє"
        else -> status
    }
}
