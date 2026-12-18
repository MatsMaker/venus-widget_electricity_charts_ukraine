package com.example.venuswidget

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Notifications.createChannels(this)
        requestPermissions()
        StatusWorker.schedulePeriodic(this)
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    MainScreen(StationRepository(applicationContext))
                }
            }
        }
    }

    /** Доступ до локальної мережі (Android 17+) і сповіщення (Android 13+). */
    private fun requestPermissions() {
        val wanted = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 36) wanted += "android.permission.ACCESS_LOCAL_NETWORK"
        if (Build.VERSION.SDK_INT >= 33) wanted += Manifest.permission.POST_NOTIFICATIONS
        val missing = wanted.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 1)
    }
}

@Composable
private fun MainScreen(repo: StationRepository) {
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf(repo.last()) }
    var ip by remember { mutableStateOf(repo.stationIp) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    // лічильник, щоб перечитати графік із кешу після змін
    var scheduleVersion by remember { mutableIntStateOf(0) }

    fun run(text: String, action: suspend () -> Unit) {
        if (busy) return
        busy = true
        message = text
        scope.launch {
            try {
                action()
            } catch (e: Exception) {
                message = "Помилка: ${e.message ?: e.javaClass.simpleName}"
            } finally {
                busy = false
                StationWidget.updateAll(repo.context)
            }
        }
    }

    // Поки екран відкритий: оновлюємо графік і перечитуємо стан, який пише фонове стеження.
    LaunchedEffect(Unit) {
        repo.refreshSchedule()
        scheduleVersion++
        while (true) {
            delay(10_000)
            status = repo.last()
            scheduleVersion++
        }
    }

    Column(
        modifier = Modifier
            .safeDrawingPadding()
            .padding(16.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Marstek Venus E", fontSize = 24.sp, fontWeight = FontWeight.Bold)
        Text("Станція: ${ip ?: "не знайдена"}")

        StatusCard(status)

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(enabled = !busy, onClick = {
                run("Опитую станцію…") {
                    status = repo.refresh().first
                    repo.refreshSchedule(force = true)
                    scheduleVersion++
                    ip = repo.stationIp
                    message = ""
                }
            }) { Text("Оновити") }

            OutlinedButton(enabled = !busy, onClick = {
                run("Шукаю станцію в мережі…") {
                    val device = repo.discover()
                    ip = repo.stationIp
                    message = if (device != null) {
                        "Знайдено ${device.model} (прошивка ${device.firmware}) на ${device.ip}"
                    } else {
                        "Станцію не знайдено. Перевірте: телефон у тій самій Wi-Fi мережі, " +
                            "Open API увімкнено в застосунку Marstek, порт 30000."
                    }
                }
            }) { Text("Знайти станцію") }
        }
        if (message.isNotEmpty()) Text(message)

        HorizontalDivider()
        ScheduleSection(repo, scheduleVersion)

        HorizontalDivider()
        GroupSection(repo) { scope.launch { repo.refreshSchedule(force = true); scheduleVersion++ } }

        HorizontalDivider()
        MonitorSection()

        HorizontalDivider()
        Text("Як визначається мережа", fontWeight = FontWeight.Bold)
        Text(
            "Open API станції не має поля «є мережа», тому висновок робиться за поведінкою батареї:\n" +
                "• почала розряджатися (і не віддає енергію в мережу): мережа зникла;\n" +
                "• почала заряджатися від мережі або віддає енергію в мережу: мережа є;\n" +
                "• простоює: лишається попередній висновок.\n" +
                "Напрям струму батареї визначається за зміною залишку ємності за ~3 хвилини, " +
                "тому сповіщення приходить із затримкою 2–4 хвилини.\n\n" +
                "Графік береться з YASNO (ДТЕК Київські електромережі) і показує план, а не факт."
        )
    }
}

@Composable
private fun StatusCard(status: StationStatus?) {
    val color = when {
        status == null -> Color(0xFF616161)
        !status.online -> Color(0xFF37474F)
        status.grid == GridState.PRESENT -> Color(0xFF2E7D32)
        status.grid == GridState.ABSENT -> Color(0xFFC62828)
        else -> Color(0xFF616161)
    }
    Card(colors = CardDefaults.cardColors(containerColor = color)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (status == null) {
                Text("Ще не опитували", color = Color.White, fontSize = 20.sp)
                return@Column
            }
            var title = status.grid.title
            if (status.grid != GridState.UNKNOWN && status.gridSince > 0) {
                title += " з ${StationWidget.time(status.gridSince)}"
            }
            Text(title, color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
            if (!status.online) Text("Станція недоступна: ${status.note}", color = Color.White)
            else Text(status.note, color = Color.White)
            status.soc?.let { Text("Заряд батареї: $it %", color = Color.White) }
            status.mode?.let { Text("Режим: $it", color = Color.White) }
            status.ongridPower?.let { Text("Мережевий порт: $it Вт", color = Color.White) }
            status.offgridPower?.let { Text("Резервний вихід: $it Вт", color = Color.White) }
            Text("Оновлено: ${StationWidget.time(status.updatedAt)}", color = Color.White)
        }
    }
}

@Composable
private fun ScheduleSection(repo: StationRepository, version: Int) {
    // version у ключі: перечитуємо кеш, коли він оновився
    val days = remember(version) { repo.schedule() }
    val group = remember(version) { repo.group }
    Text("Графік відключень", fontWeight = FontWeight.Bold, fontSize = 18.sp)
    Text(remember(version) { StationWidget.scheduleText(repo) })
    if (group != null) {
        Text("Черга $group" + (repo.address?.let { " · $it" } ?: ""))
    }
    days?.forEach { day ->
        val label = if (day.date == java.time.LocalDate.now()) "Сьогодні" else "Завтра"
        val outages = Schedule.outages(day)
        val text = when {
            day.status != "ScheduleApplies" -> Schedule.statusText(day.status)
            outages.isEmpty() -> "відключень немає"
            else -> outages.joinToString(", ") { (a, b) -> "${hm(a)}–${hm(b, end = true)}" }
        }
        Text("$label (${day.date.dayOfMonth}.${"%02d".format(day.date.monthValue)}): $text")
    }
    if (repo.scheduleFetchedAt > 0) {
        Text("Завантажено: ${StationWidget.time(repo.scheduleFetchedAt)}", fontSize = 12.sp)
    }
}

/** Час «HH:mm»; кінець інтервалу опівночі показуємо як 24:00. */
private fun hm(millis: Long, end: Boolean = false): String =
    java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(java.util.Date(millis))
        .let { if (end && it == "00:00") "24:00" else it }

/** Пошук черги за адресою через YASNO або ручне введення. */
@Composable
private fun GroupSection(repo: StationRepository, onChanged: () -> Unit) {
    val scope = rememberCoroutineScope()
    var streetQuery by remember { mutableStateOf("") }
    var streets by remember { mutableStateOf(emptyList<ScheduleClient.Item>()) }
    var street by remember { mutableStateOf<ScheduleClient.Item?>(null) }
    var houseQuery by remember { mutableStateOf("") }
    var houses by remember { mutableStateOf(emptyList<ScheduleClient.Item>()) }
    var manual by remember { mutableStateOf(repo.group ?: "") }
    var info by remember { mutableStateOf("") }

    fun search(block: suspend () -> Unit) = scope.launch {
        try {
            info = "Пошук…"
            block()
        } catch (e: Exception) {
            info = "Помилка: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    Text("Черга (адреса)", fontWeight = FontWeight.Bold, fontSize = 18.sp)
    Text("Вулиця так, як її пише YASNO (наприклад «Хрещатик»). Нові назви вулиць можуть бути ще відсутні: спробуйте стару назву.")
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = streetQuery, onValueChange = { streetQuery = it },
            label = { Text("Вулиця") }, singleLine = true, modifier = Modifier.weight(1f),
        )
        Button(onClick = {
            search {
                streets = ScheduleClient.streets(streetQuery.trim())
                street = null; houses = emptyList()
                info = if (streets.isEmpty()) "Вулицю не знайдено" else ""
            }
        }) { Text("Знайти") }
    }
    if (street == null) {
        streets.take(15).forEach { s ->
            Text(s.name, modifier = Modifier.fillMaxWidth().clickable { street = s }.padding(vertical = 6.dp))
        }
    } else {
        val st = street!!
        Text("Вулиця: ${st.name}", fontWeight = FontWeight.Bold)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = houseQuery, onValueChange = { houseQuery = it },
                label = { Text("Будинок") }, singleLine = true, modifier = Modifier.weight(1f),
            )
            Button(onClick = {
                search {
                    houses = ScheduleClient.houses(st.id, houseQuery.trim())
                    info = if (houses.isEmpty()) "Будинок не знайдено" else ""
                }
            }) { Text("Знайти") }
        }
        houses.take(20).forEach { h ->
            Text(h.name, modifier = Modifier.fillMaxWidth().clickable {
                search {
                    val g = ScheduleClient.group(st.id, h.id)
                    if (g == null) {
                        info = "YASNO не повернув черги для цього будинку"
                    } else {
                        repo.group = g
                        repo.address = "${st.name}, ${h.name}"
                        manual = g
                        info = "Черга $g збережена"
                        onChanged()
                    }
                }
            }.padding(vertical = 6.dp))
        }
    }

    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = manual, onValueChange = { manual = it },
            label = { Text("Або черга вручну, напр. 19.1") }, singleLine = true, modifier = Modifier.weight(1f),
        )
        OutlinedButton(onClick = {
            val g = manual.trim()
            if (Regex("""\d+\.\d+""").matches(g)) {
                repo.group = g
                repo.address = null
                info = "Черга $g збережена"
                onChanged()
            } else {
                info = "Формат черги: число.число, наприклад 19.1"
            }
        }) { Text("Зберегти") }
    }
    if (info.isNotEmpty()) Text(info)
}

@SuppressLint("BatteryLife")
@Composable
private fun MonitorSection() {
    val context = LocalContext.current
    var enabled by remember { mutableStateOf(MonitorService.isEnabled(context)) }
    val pm = context.getSystemService(PowerManager::class.java)
    var unrestricted by remember { mutableStateOf(pm.isIgnoringBatteryOptimizations(context.packageName)) }

    Text("Сповіщення про зникнення мережі", fontWeight = FontWeight.Bold, fontSize = 18.sp)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Стежити постійно", modifier = Modifier.weight(1f))
        Switch(checked = enabled, onCheckedChange = {
            enabled = it
            MonitorService.setEnabled(context, it)
        })
    }
    Text(
        "Поки ввімкнено, у шторці висить постійне сповіщення, а телефон опитує станцію раз на 2 хвилини " +
            "(це трохи витрачає заряд телефона). Якщо станція не відповідає, опитування рідшають до 10 хвилин. Без стеження віджет оновлюється раз на 15 хвилин, " +
            "і сповіщення приходять із такою ж затримкою.",
        fontSize = 13.sp,
    )
    if (!Notifications.canPost(context)) {
        Text("Сповіщення заборонені: дозвольте їх у налаштуваннях додатка.", color = Color(0xFFC62828))
    }
    if (!unrestricted) {
        OutlinedButton(onClick = {
            context.startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                    .setData(Uri.parse("package:${context.packageName}"))
            )
            unrestricted = true
        }) { Text("Дозволити роботу у фоні без обмежень") }
    }
}
