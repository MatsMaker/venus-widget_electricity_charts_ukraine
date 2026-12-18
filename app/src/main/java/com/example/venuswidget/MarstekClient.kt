package com.example.venuswidget

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.SocketTimeoutException

/**
 * Клієнт локального Open API станції Marstek (JSON-RPC поверх UDP).
 *
 * Станція губить запити, якщо слати їх підряд, тому між запитами робимо паузу,
 * а кожен запит повторюємо кілька разів.
 *
 * Усі запити застосунку (стеження, фонове оновлення, кнопки на екрані) проходять
 * через один спільний замок, тож до станції ніколи не летять два запити одночасно.
 */
class MarstekClient(private val context: Context) {

    companion object {
        const val PORT = 30000
        private const val QUERY_TIMEOUT_MS = 4000
        private const val QUERY_RETRIES = 3
        private const val QUERY_PAUSE_MS = 1500L
        private const val DISCOVERY_WAIT_MS = 5000L

        /** Один на весь процес: різні екземпляри клієнта не опитують станцію паралельно. */
        private val lock = Mutex()
    }

    data class Device(val ip: String, val model: String, val firmware: Int)

    private var nextId = 100

    /** Wi-Fi мережа телефона та його IPv4-адреса в ній. */
    private fun wifi(): Pair<Network, LinkAddress>? {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        for (network in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(network) ?: continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            ) continue
            val link = cm.getLinkProperties(network) ?: continue
            val addr = link.linkAddresses.firstOrNull { it.address is Inet4Address } ?: continue
            return network to addr
        }
        return null
    }

    fun hasWifi(): Boolean = wifi() != null

    private fun openSocket(): DatagramSocket {
        val socket = DatagramSocket()
        // Надсилаємо саме через Wi-Fi, навіть якщо в Wi-Fi немає інтернету
        // і Android вважає основною мобільну мережу.
        wifi()?.first?.bindSocket(socket)
        return socket
    }

    /** Один JSON-RPC запит; повертає поле result або null, якщо станція не відповіла. */
    suspend fun query(ip: String, method: String): JSONObject? = lock.withLock { queryLocked(ip, method) }

    private suspend fun queryLocked(ip: String, method: String): JSONObject? = withContext(Dispatchers.IO) {
        val id = nextId++
        val payload = JSONObject()
            .put("id", id)
            .put("method", method)
            .put("params", JSONObject().put("id", 0))
            .toString().toByteArray()
        val target = InetAddress.getByName(ip)

        openSocket().use { socket ->
            socket.soTimeout = QUERY_TIMEOUT_MS
            val buf = ByteArray(4096)
            repeat(QUERY_RETRIES) {
                socket.send(DatagramPacket(payload, payload.size, target, PORT))
                val deadline = System.currentTimeMillis() + QUERY_TIMEOUT_MS
                while (System.currentTimeMillis() < deadline) {
                    val packet = DatagramPacket(buf, buf.size)
                    try {
                        socket.receive(packet)
                    } catch (e: SocketTimeoutException) {
                        break
                    }
                    val js = parse(packet) ?: continue
                    if (packet.address.hostAddress == ip && js.optInt("id", -1) == id) {
                        delay(QUERY_PAUSE_MS)
                        return@withContext js.optJSONObject("result")
                    }
                }
                delay(QUERY_PAUSE_MS)
            }
            null
        }
    }

    /**
     * Шукає станцію: широкомовний запит Marstek.GetDevice (як радить документація),
     * а якщо ніхто не відповів і [fullScan], то запит на кожну адресу підмережі /24.
     *
     * Перебір /24 — це ~500 пакетів за мить; схоже, саме такі сплески перезавантажували
     * станцію, тож він лише на вимогу користувача або зрідка (див. StationRepository).
     */
    suspend fun discover(fullScan: Boolean): Device? = lock.withLock {
        // Після сплеску пакетів даємо станції перепочити.
        discoverLocked(fullScan).also { delay(QUERY_PAUSE_MS) }
    }

    private suspend fun discoverLocked(fullScan: Boolean): Device? = withContext(Dispatchers.IO) {
        val (_, link) = wifi() ?: return@withContext null
        val myIp = link.address.address  // 4 байти
        val payload = JSONObject()
            .put("id", 0)
            .put("method", "Marstek.GetDevice")
            .put("params", JSONObject().put("ble_mac", "0"))
            .toString().toByteArray()

        openSocket().use { socket ->
            socket.broadcast = true
            socket.soTimeout = 300

            fun send(addr: InetAddress) = try {
                socket.send(DatagramPacket(payload, payload.size, addr, PORT))
            } catch (e: Exception) {
                // окремі адреси можуть бути недоступні, це нормально
            }

            fun listen(): Device? {
                val buf = ByteArray(4096)
                val deadline = System.currentTimeMillis() + DISCOVERY_WAIT_MS
                while (System.currentTimeMillis() < deadline) {
                    val packet = DatagramPacket(buf, buf.size)
                    try {
                        socket.receive(packet)
                    } catch (e: SocketTimeoutException) {
                        continue
                    }
                    val result = parse(packet)?.optJSONObject("result") ?: continue
                    if (!result.has("device")) continue
                    return Device(
                        ip = packet.address.hostAddress ?: continue,
                        model = result.optString("device"),
                        firmware = result.optInt("ver"),
                    )
                }
                return null
            }

            // 1) широкомовний запит
            send(InetAddress.getByName("255.255.255.255"))
            val bcast = myIp.clone().also { it[3] = 255.toByte() }
            send(InetAddress.getByAddress(bcast))
            listen()?.let { return@withContext it }
            if (!fullScan) return@withContext null

            // 2) перебір усіх адрес /24, двічі: станція іноді пропускає запити
            repeat(2) {
                for (host in 1..254) {
                    val addr = myIp.clone().also { it[3] = host.toByte() }
                    if (addr.contentEquals(myIp)) continue
                    send(InetAddress.getByAddress(addr))
                }
                listen()?.let { return@withContext it }
            }
            null
        }
    }

    private fun parse(packet: DatagramPacket): JSONObject? = try {
        JSONObject(String(packet.data, 0, packet.length, Charsets.UTF_8))
    } catch (e: Exception) {
        null
    }
}
