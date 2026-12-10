package com.radarwifi

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.location.LocationManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

class MainActivity : Activity() {

    private lateinit var web: WebView
    private lateinit var wifi: WifiManager

    /** Puente que la interfaz (HTML) usa para pedir datos REALES del sistema. */
    inner class Bridge {

        @JavascriptInterface
        fun readWifi(): String = wifiState().toString()

        @JavascriptInterface fun startHost() { startServer() }
        @JavascriptInterface fun stopHost() { stopServer() }
        @JavascriptInterface fun hostOk(): Boolean = server != null
        @JavascriptInterface fun getPeers(): String {
            val now = System.currentTimeMillis()
            val arr = JSONArray()
            peers.entries.removeIf { now - it.value.optLong("t") > 8000 }
            peers.values.forEach { arr.put(it) }
            return arr.toString()
        }
        @JavascriptInterface fun startSensor(name: String) { stopSensorLoop(); startSensorLoop(name) }
        @JavascriptInterface fun stopSensor() { stopSensorLoop() }
        @JavascriptInterface fun sensorStatus(): String = sensorMsg

        @JavascriptInterface
        fun requestPermission() {
            runOnUiThread { askPermission() }
        }

        @JavascriptInterface
        fun openGateway(ip: String) {
            if (!Regex("^\\d{1,3}(\\.\\d{1,3}){3}$").matches(ip)) return
            runOnUiThread {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("http://$ip")))
                } catch (_: Exception) { }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun wifiState(): JSONObject {
        val o = JSONObject()
        val permiso = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        o.put("permiso", permiso)
        o.put("ubicacionActiva", locationOn())
        o.put("wifiActivo", wifi.isWifiEnabled)

        val info = if (wifi.isWifiEnabled) wifi.connectionInfo else null
        // -127 = Android indica "sin lectura válida / no conectado"
        val rssi = info?.rssi ?: -127
        val conectado = info != null && rssi > -127 && rssi < 0
        o.put("conectado", conectado)

        if (conectado && info != null) {
            o.put("rssi", rssi)
            o.put("frecuenciaMHz", info.frequency)
            o.put("velocidadMbps", info.linkSpeed)
            val ssid = info.ssid?.trim('"')
            o.put("ssid", if (ssid == null || ssid == "<unknown ssid>") JSONObject.NULL else ssid)
            val bssid = info.bssid
            o.put("bssid", if (bssid == null || bssid == "02:00:00:00:00:00") JSONObject.NULL else bssid)
            val g = wifi.dhcpInfo?.gateway ?: 0
            o.put(
                "gateway",
                if (g == 0) JSONObject.NULL
                else "${g and 255}.${(g shr 8) and 255}.${(g shr 16) and 255}.${(g shr 24) and 255}"
            )
        }
        return o
    }

    // ---------- Anfitrión: recibe los RSSI que reportan los celulares sensores ----------
    private val PORT = 8080
    private val peers = ConcurrentHashMap<String, JSONObject>()
    @Volatile private var server: ServerSocket? = null

    private fun startServer() {
        if (server != null) return
        thread(isDaemon = true) {
            try {
                val s = ServerSocket(PORT)
                server = s
                while (!s.isClosed) {
                    val c = s.accept()
                    thread(isDaemon = true) { handle(c) }
                }
            } catch (_: Exception) {
            } finally { server = null }
        }
    }

    private fun stopServer() {
        try { server?.close() } catch (_: Exception) { }
        server = null
        peers.clear()
    }

    private fun handle(c: Socket) {
        c.use { sock ->
            sock.soTimeout = 2000
            val line = sock.getInputStream().bufferedReader().readLine() ?: return
            val path = line.split(" ").getOrNull(1) ?: return
            if (path.startsWith("/report")) {
                val q = path.substringAfter('?', "").split("&").mapNotNull {
                    val kv = it.split("=", limit = 2)
                    if (kv.size == 2) kv[0] to URLDecoder.decode(kv[1], "UTF-8") else null
                }.toMap()
                val id = q["id"]?.take(12) ?: return
                val rssi = q["rssi"]?.toIntOrNull() ?: return
                if (rssi <= -127 || rssi >= 0 || (peers.size >= 20 && !peers.containsKey(id))) return
                peers[id] = JSONObject().put("id", id).put("name", (q["name"] ?: "?").take(16))
                    .put("rssi", rssi).put("t", System.currentTimeMillis())
            }
            sock.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok".toByteArray())
        }
    }

    // ---------- Sensor: envía mi RSSI real al anfitrión (la puerta de enlace) ----------
    @Volatile private var sensorOn = false
    @Volatile private var sensorMsg = "inactivo"

    private fun startSensorLoop(name: String) {
        sensorOn = true
        thread(isDaemon = true) {
            val id = (Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID) ?: "x").take(6)
            val label = (if (name.isBlank()) Build.MODEL else name).take(16)
            while (sensorOn) {
                try {
                    val w = wifiState()
                    val gw = w.optString("gateway", "")
                    if (!w.optBoolean("conectado") || gw.isEmpty() || gw == "null") {
                        sensorMsg = "Sin WiFi o sin puerta de enlace"
                    } else {
                        val u = URL("http://$gw:$PORT/report?id=$id&name=${URLEncoder.encode(label, "UTF-8")}&rssi=${w.getInt("rssi")}")
                        val c = u.openConnection() as HttpURLConnection
                        c.connectTimeout = 1500
                        c.readTimeout = 1500
                        sensorMsg = if (c.responseCode == 200) "Enviando a $gw" else "Respuesta ${c.responseCode} de $gw"
                        c.disconnect()
                    }
                } catch (_: Exception) {
                    sensorMsg = "El anfitrión no responde. ¿Tiene abierto el modo Radar?"
                }
                try { Thread.sleep(2000) } catch (_: InterruptedException) { }
            }
            sensorMsg = "inactivo"
        }
    }

    private fun stopSensorLoop() { sensorOn = false }

    private fun locationOn(): Boolean {
        val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        return if (Build.VERSION.SDK_INT >= 28) lm.isLocationEnabled else true
    }

    private fun askPermission() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION), 1)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK

        wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager

        web = WebView(this)
        web.setBackgroundColor(Color.BLACK)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true   // guarda A, n y marcadores
        web.addJavascriptInterface(Bridge(), "Android")
        setContentView(web)
        web.loadUrl("file:///android_asset/index.html")

        askPermission()
    }
}
