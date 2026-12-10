package com.example.venuswidget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View
import android.widget.RemoteViews
import java.text.SimpleDateFormat
import java.time.LocalDate
import java.time.LocalDateTime
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Віджет, варіант «B · Шкала доби»:
 *  - рядок 1: факт за станцією (пігулка), «ПОЗАПЛАНОВО», заряд;
 *  - рядок 2: смуга на 24 години з відключеннями за графіком, минуле притемнене, риска «зараз»;
 *  - рядок 3: наступна зміна за графіком і відлік до неї.
 */
class StationWidget : AppWidgetProvider() {

    override fun onEnabled(context: Context) {
        StatusWorker.schedulePeriodic(context)
    }

    override fun onDisabled(context: Context) {
        StatusWorker.cancelPeriodic(context)
    }

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        render(context, manager, ids, refreshing = false)
        StatusWorker.schedulePeriodic(context)
        StatusWorker.refreshNow(context)
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == ACTION_REFRESH) {
            val manager = AppWidgetManager.getInstance(context)
            render(context, manager, ids(context, manager), refreshing = true)
            StatusWorker.refreshNow(context)
        }
    }

    /** Як показати фактичний стан. */
    private enum class Fact(val card: Int, val pill: Int, val icon: Int, val textColor: Int, val countColor: Int) {
        ON(R.drawable.card_on, R.drawable.pill_on, R.drawable.ic_bolt, Color.WHITE, Color.WHITE),
        OFF(R.drawable.card_off, R.drawable.pill_off, R.drawable.ic_bolt_off, AMBER, AMBER),
        UNKNOWN(R.drawable.card_gray, R.drawable.pill_gray, R.drawable.ic_bolt_outline, Color.WHITE, Color.WHITE),
        OFFLINE(R.drawable.card_gray, R.drawable.pill_gray, R.drawable.ic_wifi_off, Color.WHITE, Color.WHITE),
    }

    companion object {
        private const val ACTION_REFRESH = "com.example.venuswidget.REFRESH"
        private const val AMBER = 0xFFFBBF24.toInt()

        private fun ids(context: Context, manager: AppWidgetManager): IntArray =
            manager.getAppWidgetIds(ComponentName(context, StationWidget::class.java))

        fun updateAll(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            render(context, manager, ids(context, manager), refreshing = false)
        }

        private fun render(
            context: Context,
            manager: AppWidgetManager,
            ids: IntArray,
            refreshing: Boolean,
        ) {
            if (ids.isEmpty()) return
            val repo = StationRepository(context)
            val status = repo.last()
            val days = if (repo.group != null) repo.schedule() else null
            val plan = days?.let { Schedule.now(it) }
            val views = RemoteViews(context.packageName, R.layout.widget_station)

            // --- рядок 1: факт і заряд
            val fact = when {
                status == null -> Fact.UNKNOWN
                !status.online -> Fact.OFFLINE
                status.grid == GridState.PRESENT -> Fact.ON
                status.grid == GridState.ABSENT -> Fact.OFF
                else -> Fact.UNKNOWN
            }
            val title = when {
                status == null -> "Venus E"
                fact == Fact.OFFLINE -> "Нема зв’язку"
                fact == Fact.ON -> "Світло є"
                fact == Fact.OFF -> "Немає"
                else -> "Невідомо"
            }
            views.setInt(R.id.widget_root, "setBackgroundResource", fact.card)
            views.setInt(R.id.pill, "setBackgroundResource", fact.pill)
            views.setImageViewResource(R.id.pill_icon, fact.icon)
            views.setTextViewText(R.id.pill_text, title)
            views.setTextColor(R.id.pill_text, fact.textColor)
            views.setTextViewText(R.id.soc, status?.soc?.let { "$it%" } ?: "—")
            views.setImageViewBitmap(R.id.battery_icon, drawBattery(status?.soc))

            // Позапланово: світла немає, а за графіком воно мало бути.
            val unplanned = fact == Fact.OFF && plan?.outageNow == false
            views.setViewVisibility(R.id.badge, if (unplanned) View.VISIBLE else View.GONE)
            // З бейджем у рядку тісно: іконку батареї ховаємо, щоб заряд не обрізався.
            views.setViewVisibility(R.id.battery_icon, if (unplanned) View.GONE else View.VISIBLE)

            // --- рядок 2: смуга доби
            val today = days?.firstOrNull { it.date == LocalDate.now() }
            views.setImageViewBitmap(R.id.bar, drawBar(today))

            // --- рядок 3: наступна зміна
            val now = System.currentTimeMillis()
            val next = plan?.nextChange
            val (label, nextText, count) = when {
                repo.group == null -> Triple("Графік відключень", "оберіть чергу", "")
                days == null -> Triple("Графік ${repo.group}", "завантаження…", "")
                plan?.dayStatus != null -> Triple("Графік ${repo.group}", plan.dayStatus, "")
                plan?.outageNow == null -> Triple("Графік ${repo.group}", "немає даних", "")
                unplanned -> Triple("За графіком мало бути світло", next?.let { "до ${time(it)}" } ?: "", "—")
                plan.outageNow -> Triple("Світло за графіком", next?.let { at(it) } ?: "не очікується", countdown(now, next))
                else -> Triple("Відключення за графіком", next?.let { at(it) } ?: "не заплановано", countdown(now, next))
            }
            views.setTextViewText(R.id.next_label, label)
            views.setTextViewText(R.id.next, nextText)
            views.setTextViewText(R.id.count, count)
            views.setTextColor(R.id.count, fact.countColor)
            views.setTextViewText(
                R.id.updated,
                when {
                    refreshing -> "оновлення…"
                    status != null -> "дані ${time(status.updatedAt)}"
                    else -> ""
                },
            )

            val tap = PendingIntent.getBroadcast(
                context, 0,
                Intent(context, StationWidget::class.java).setAction(ACTION_REFRESH),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            views.setOnClickPendingIntent(R.id.widget_root, tap)
            manager.updateAppWidget(ids, views)
        }

        /** «о 14:30» або «завтра о 01:30». */
        private fun at(millis: Long): String {
            val t = time(millis)
            val space = t.lastIndexOf(' ')
            return if (space > 0) "${t.substring(0, space)} о ${t.substring(space + 1)}" else "о $t"
        }

        /** «2:15» до моменту [to]. */
        private fun countdown(now: Long, to: Long?): String {
            if (to == null || to <= now) return ""
            val min = (to - now + 59_999) / 60_000
            return "${min / 60}:${"%02d".format(min % 60)}"
        }

        /**
         * Смуга доби: світлі години — зелені, відключення — темні смуги, минуле притемнене,
         * біла риска — зараз. Без графіка — сіра смуга лише з рискою.
         */
        /**
         * Іконка батареї, заповнена відповідно до заряду.
         * Менше 20 % — бурштинова заливка; заряд невідомий — порожній корпус.
         */
        private fun drawBattery(soc: Int?): Bitmap {
            val w = 112
            val h = 64
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            val p = Paint(Paint.ANTI_ALIAS_FLAG)

            // корпус
            p.style = Paint.Style.STROKE
            p.strokeWidth = 6f
            p.color = Color.WHITE
            c.drawRoundRect(RectF(3f, 3f, 100f, 61f), 12f, 12f, p)
            // контакт
            p.style = Paint.Style.FILL
            c.drawRoundRect(RectF(103f, 21f, 111f, 43f), 3f, 3f, p)

            // заливка за рівнем заряду
            if (soc != null && soc > 0) {
                val level = soc.coerceIn(0, 100) / 100f
                val left = 11f
                val right = 92f
                p.color = if (soc < 20) AMBER else Color.WHITE
                c.drawRoundRect(RectF(left, 11f, left + (right - left) * level, 53f), 6f, 6f, p)
            }
            return bmp
        }

        private fun drawBar(day: DaySchedule?): Bitmap {
            val w = 900
            val h = 64
            val r = 18f
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            val p = Paint(Paint.ANTI_ALIAS_FLAG)

            // обрізаємо все по заокругленому прямокутнику
            c.clipPath(Path().apply { addRoundRect(RectF(0f, 0f, w.toFloat(), h.toFloat()), r, r, Path.Direction.CW) })
            val applies = day != null && day.status == "ScheduleApplies"
            p.color = if (applies) 0xFF2F6B47.toInt() else 0xFF3A414D.toInt()
            c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), p)

            val dayStart = day?.slots?.firstOrNull()?.start
            fun x(millis: Long) = ((millis - dayStart!!) / 86_400_000f * w).coerceIn(0f, w.toFloat())

            if (applies && dayStart != null) {
                for ((a, b) in Schedule.outages(day)) {
                    val left = x(a)
                    val right = x(b)
                    c.save()
                    c.clipRect(left, 0f, right, h.toFloat())
                    p.color = 0xFF1F2937.toInt()
                    c.drawRect(left, 0f, right, h.toFloat(), p)
                    // діагональні смуги
                    p.color = 0xFF7A5518.toInt()
                    p.strokeWidth = 7f
                    var sx = left - h
                    while (sx < right + h) {
                        c.drawLine(sx, h.toFloat(), sx + h, 0f, p)
                        sx += 22f
                    }
                    c.restore()
                }
            }

            // минуле і «зараз» за місцевим часом
            val nowT = LocalDateTime.now()
            val frac = (nowT.hour * 60 + nowT.minute) / 1440f
            val nowX = frac * w
            p.color = 0x61000000
            c.drawRect(0f, 0f, nowX, h.toFloat(), p)
            p.color = Color.WHITE
            c.drawRect(nowX - 3f, 0f, nowX + 3f, h.toFloat(), p)
            return bmp
        }

        /** Рядок графіка для головного екрана: «Графік: світло до 14:30» тощо. */
        fun scheduleText(repo: StationRepository): String {
            val group = repo.group ?: return "Графік: оберіть чергу в додатку"
            val days = repo.schedule() ?: return "Графік $group: " +
                (repo.scheduleError?.let { "помилка завантаження" } ?: "завантаження…")
            val now = Schedule.now(days)
            now.dayStatus?.let { return "Графік $group: $it" }
            val outage = now.outageNow ?: return "Графік $group: немає даних на зараз"
            val next = now.nextChange
            return when {
                outage && next != null -> "Графік: відключення до ${time(next)}"
                outage -> "Графік: відключення"
                next != null -> "Графік: світло до ${time(next)}"
                else -> "Графік: відключень не заплановано"
            }
        }

        /** «14:30» для сьогодні, «завтра 03:00», або дата для інших днів. */
        fun time(millis: Long): String {
            val now = Calendar.getInstance()
            val t = Calendar.getInstance().apply { timeInMillis = millis }
            val hm = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(millis))
            val dayDiff = (t.get(Calendar.YEAR) - now.get(Calendar.YEAR)) * 366 +
                t.get(Calendar.DAY_OF_YEAR) - now.get(Calendar.DAY_OF_YEAR)
            return when (dayDiff) {
                0 -> hm
                1 -> "завтра $hm"
                -1 -> "вчора $hm"
                else -> SimpleDateFormat("dd.MM HH:mm", Locale.getDefault()).format(Date(millis))
            }
        }
    }
}
