package se.bossman.bossman_connect

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.view.KeyEvent
import android.view.WindowManager
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

/** Bryggan mellan Flutter-gränssnittet (lib/main.dart) och Bluetooth (BoseLink.kt). */
class MainActivity : FlutterActivity() {

    private lateinit var channel: MethodChannel
    private var pendingPermission: MethodChannel.Result? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("bossman", Context.MODE_PRIVATE) }

    /** All Bluetooth-I/O på EN tråd, så att sessionen aldrig används från två håll samtidigt. */
    private val io = Executors.newSingleThreadExecutor()
    @Volatile private var session: BoseSession? = null
    private var sessionAddress: String? = null

    /** Senaste spelläge från högtalaren (05 04: 00 stopp, 01 spelar, 02 paus), -1 = okänt. */
    @Volatile private var speakerPlayState = -1

    /**
     * Högtalaren skickar låtbyten m.m. själv, men de lästes förr bara vid nästa anrop (batteri var 60:e s).
     * Var 3:e s läses det som väntar (bara läsning, inga kommandon). Hoppar över om förra läsningen inte körts.
     */
    private val pumpQueued = AtomicBoolean(false)
    private var pumping = false
    private val pumpTick = object : Runnable {
        override fun run() {
            if (session == null) { pumping = false; return }
            if (!pumpQueued.getAndSet(true)) {
                try {
                    io.execute {
                        try {
                            val s = session
                            s?.pump()
                            // Keepalive: högtalaren stänger kanalen efter 20 min utan kommandon, och Flutters
                            // minutfråga stannar när appen ligger i bakgrunden (natten 2026-12-06).
                            if (s != null && System.currentTimeMillis() - s.lastSent > KEEPALIVE_MS) {
                                if (s.battery(quiet = true) == null) log("Keepalive: no answer from the speaker.")
                            }
                        } catch (e: Exception) {
                            closeAfterError(e)
                        } finally {
                            pumpQueued.set(false)
                        }
                    }
                } catch (_: RejectedExecutionException) {
                    pumping = false; return // appen stängs
                }
            }
            mainHandler.postDelayed(this, 3000)
        }
    }

    private fun startPumping() {
        mainHandler.post {
            if (!pumping) { pumping = true; mainHandler.postDelayed(pumpTick, 3000) }
        }
    }
    private var batteryReceiver: BroadcastReceiver? = null
    private var audioReceiver: BroadcastReceiver? = null

    /** A2DP-proxyn: LÄSER om telefonens ljud går till en enhet (publikt API). Ansluta prövas via dolt API (tryConnectAudio). */
    @Volatile private var a2dp: BluetoothProfile? = null

    /** ABORT under pågående PARTY (Niklas 2026-11-28: dottern tryckte PARTY mot fel enhet och det gick inte att stoppa). */
    @Volatile private var abortParty = false

    /**
     * Automatisk återlänkning (Niklas 2026-12-01: Lantern ropar "party mode disconnected" under spelning).
     * [linkedPartner] = partnern som ska vara länkad; null = ingen återlänkning (användaren gjorde UNLINK, SWAP,
     * ny CONNECT …). Högst [RELINK_MAX] automatiska återlänkningar per [RELINK_WINDOW_MS].
     */
    @Volatile private var linkedPartner: String? = null
    @Volatile private var relinkPending = false

    /**
     * Partnern som var länkad när kanalen bröts (fälttest 2026-12-02: Ninja släppte partner, ljud och kanal på en
     * gång). Den automatiska återanslutningen länkar om den. Nollas av allt användaren själv gör.
     */
    @Volatile private var lostPartner: String? = null
    private val relinkTimes = mutableListOf<Long>()

    /**
     * Tystnad (Niklas 2026-12-17): när sagorna är slut somnar högtalarna efter ca 20 min, och då ska appen INTE
     * återansluta eller länka om (det gav "party connected/disconnected"-rop mitt i natten). Automatiken räddar
     * bara när musik spelat, appen pausat den eller användaren gjort något de senaste [QUIET_MS].
     */
    @Volatile private var lastPlayingAt = 0L
    @Volatile private var lastUserActionAt = 0L

    /** När appen pausade musiken inför en länkning (0 = inte). Överlever ett avbrott, så att musiken startas igen. */
    @Volatile private var pausedByAppAt = 0L

    /** Senaste gången högtalaren rapporterade att partnern försvann (räknas även under en återlänkning). */
    @Volatile private var lastDropAt = 0L

    private fun pausePending() = pausedByAppAt > 0 && System.currentTimeMillis() - pausedByAppAt < PAUSE_VALID_MS

    private fun activeRecently(): Boolean {
        val now = System.currentTimeMillis()
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return speakerPlayState == 0x01 || am.isMusicActive || pausePending() ||
            now - lastPlayingAt < QUIET_MS || now - lastUserActionAt < QUIET_MS
    }

    private fun quietText(): String {
        val last = maxOf(lastPlayingAt, lastUserActionAt)
        return if (last == 0L) "a while" else "${(System.currentTimeMillis() - last) / 60_000} min"
    }

    // ---- Logg till fil (Niklas 2026-12-01: loggen försvann när appen stängdes) ----

    private val logFile by lazy { File(filesDir, "bossman-log.txt") }
    private val oldLogFile by lazy { File(filesDir, "bossman-log.old.txt") }
    private val logWriter = Executors.newSingleThreadExecutor()
    private val logStamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US) // bara på logWriter-tråden

    private fun persist(msg: String) {
        val t = System.currentTimeMillis()
        try {
            logWriter.execute {
                try {
                    if (logFile.length() > LOG_MAX_BYTES) {
                        oldLogFile.delete()
                        logFile.renameTo(oldLogFile)
                    }
                    logFile.appendText("${logStamp.format(Date(t))}  $msg\n")
                } catch (_: Exception) {
                    // Loggen får aldrig fälla appen.
                }
            }
        } catch (_: RejectedExecutionException) {
            // appen stängs
        }
    }

    /** De sista [LOG_COPY_CHARS] tecknen av sparad logg (gammal + aktuell fil). Körs på logWriter-tråden. */
    private fun savedLog(): String {
        val text = buildString {
            if (oldLogFile.exists()) append(oldLogFile.readText())
            if (logFile.exists()) append(logFile.readText())
        }
        if (text.length <= LOG_COPY_CHARS) return text
        val cut = text.length - LOG_COPY_CHARS
        val nl = text.indexOf('\n', cut)
        return text.substring(if (nl in cut until text.length) nl + 1 else cut)
    }

    private fun log(msg: String) {
        persist(msg)
        testLog?.let { l -> synchronized(l) { l.add(System.currentTimeMillis() to msg) } }
        mainHandler.post { channel.invokeMethod("log", msg) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        removeOldUpdateFiles()
        // "phone" kom ur 05 01 (aktiv ljudkälla) och kan vara en annan telefon; "voicePrompts" är borttaget.
        prefs.edit().remove("phone").remove("voicePrompts").apply()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(pumpTick)
        batteryReceiver?.let { try { unregisterReceiver(it) } catch (_: Exception) {} }
        audioReceiver?.let { try { unregisterReceiver(it) } catch (_: Exception) {} }
        a2dp?.let { p -> try { adapter()?.closeProfileProxy(BluetoothProfile.A2DP, p) } catch (_: Exception) {} }
        linkedPartner = null
        abortParty = true // ett pågående AUTO TEST slutar vid nästa kontrollpunkt
        io.execute { session?.close(); session = null }
        io.shutdown()
        logWriter.shutdown()
        super.onDestroy()
    }

    /** ota_update lämnar den nedladdade APK:n kvar i files/ota_update/ — den har gjort sitt när appen startat. */
    private fun removeOldUpdateFiles() {
        try {
            File(filesDir, "ota_update").listFiles()?.forEach { f -> if (f.name.endsWith(".apk")) f.delete() }
        } catch (_: Exception) {
            // Städning får aldrig fälla appen.
        }
    }

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        channel = MethodChannel(flutterEngine.dartExecutor.binaryMessenger, "bossman/bose")
        channel.setMethodCallHandler { call, result ->
            when (call.method) {
                "requestPermission" -> requestBtPermission(result)
                "openBluetoothSettings" -> {
                    try {
                        startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                        result.success(true)
                    } catch (e: Exception) {
                        result.error("NO_SETTINGS", "Couldn't open Bluetooth settings.", null)
                    }
                }
                "bondedDevices" -> bondedDevices(result)
                "loadSettings" -> result.success(
                    mapOf(
                        "primary" to prefs.getString("primary", null),
                        "partner" to prefs.getString("partner", null),
                        "commands" to prefs.getString("commands", ""),
                    )
                )
                "saveSettings" -> {
                    val e = prefs.edit()
                    for (key in listOf("primary", "partner", "commands")) {
                        if (call.hasArgument(key)) e.putString(key, call.argument<String>(key))
                    }
                    e.apply()
                    result.success(null)
                }
                // Rader som Flutter-sidan själv loggar (Kotlin-raderna sparas redan i log()).
                "writeLog" -> {
                    persist(call.arguments as? String ?: "")
                    result.success(null)
                }
                "savedLog" -> try {
                    logWriter.execute {
                        val text = try { savedLog() } catch (_: Exception) { "" }
                        mainHandler.post { result.success(text) }
                    }
                } catch (_: RejectedExecutionException) {
                    result.success("")
                }
                "connect" -> connect(call.argument<String>("address") ?: "", call.argument<Boolean>("auto") ?: false, result)
                "status" -> onSession(result) { s -> statusOf(s) }
                // Minutfrågan loggas inte (Niklas 2026-12-01); bara uteblivet svar syns.
                "battery" -> onSession(result) { s -> s.battery(quiet = true) ?: (-1).also { log("Battery: no answer from the speaker.") } }
                "media" -> result.success(MediaListener.current(this))
                "mediaAccess" -> result.success(MediaListener.granted(this))
                "openMediaAccess" -> {
                    val direct = Intent("android.settings.NOTIFICATION_LISTENER_DETAIL_SETTINGS")
                        .putExtra("android.provider.extra.NOTIFICATION_LISTENER_COMPONENT_NAME",
                            MediaListener.component(this).flattenToString())
                    val list = Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")
                    val ok = listOf(direct, list).any { i ->
                        try { startActivity(i); true } catch (_: Exception) { false }
                    }
                    result.success(ok)
                }
                "clearLog" -> try {
                    logWriter.execute {
                        try { logFile.delete(); oldLogFile.delete() } catch (_: Exception) {}
                        mainHandler.post { result.success(null) }
                    }
                } catch (_: RejectedExecutionException) {
                    result.success(null)
                }
                "party" -> {
                    abortParty = false
                    linkedPartner = null
                    lostPartner = null
                    lastUserActionAt = System.currentTimeMillis()
                    // Ett tryck nollar räknaren: tidigare automatiska försök ska inte spärra en party du själv startar.
                    synchronized(relinkTimes) { relinkTimes.clear() }
                    onSession(result) { s -> userParty(s, call.argument<String>("partner")) }
                }
                // Körs på huvudtråden (I/O-tråden är upptagen med party): sätter bara flaggan som party läser.
                "abort" -> {
                    abortParty = true
                    lostPartner = null
                    result.success(true)
                }
                "autoTest" -> {
                    abortParty = false
                    linkedPartner = null
                    lostPartner = null
                    pausedByAppAt = 0
                    lastUserActionAt = System.currentTimeMillis()
                    // Skärmen hålls tänd: Android fryser appen i bakgrunden (2026-12-01).
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    val partner = call.argument<String>("partner") ?: ""
                    val build = call.argument<Int>("build") ?: 0
                    io.execute {
                        var closed = false
                        val message = try {
                            autoTestProblem(partner) ?: run { closed = true; runAutoTest(partner, build) }
                        } catch (e: Exception) {
                            closed = true
                            "Auto test stopped: ${e.message ?: e.javaClass.simpleName}"
                        }
                        testLog = null
                        testPartner = null
                        pausedByAppAt = 0
                        if (closed) testClose()
                        mainHandler.post {
                            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                            result.success(mapOf("closed" to closed, "message" to message))
                        }
                    }
                }
                "testReport" -> result.success(try { testFile.readText() } catch (_: Exception) { "" })
                // STOP (Niklas 2026-12-17): ingen automatik alls förrän användaren trycker CONNECT eller PARTY.
                "stopAuto" -> {
                    abortParty = true
                    linkedPartner = null
                    lostPartner = null
                    pausedByAppAt = 0
                    result.success(true)
                }
                // Stänger bara kanalen (en automatisk återanslutning som stoppades medan den pågick). Ingen "disconnected".
                "closeSession" -> io.execute {
                    linkedPartner = null
                    session?.close(); session = null; sessionAddress = null
                    mainHandler.post { result.success(null) }
                }
                "setVolume" -> {
                    lastUserActionAt = System.currentTimeMillis()
                    val level = call.argument<Int>("level") ?: 0
                    onSession(result) { s -> s.setVolume(level) }
                }
                "unlink" -> {
                    linkedPartner = null
                    lostPartner = null
                    pausedByAppAt = 0
                    onSession(result) { s -> linkedPartner = null; unlink(s, call.argument<String>("partner")) }
                }
                "swap" -> {
                    linkedPartner = null
                    lostPartner = null
                    pausedByAppAt = 0
                    lastUserActionAt = System.currentTimeMillis()
                    onSession(result) { s -> linkedPartner = null; swap(s, call.argument<String>("partner")) }
                }
                "audioMode" -> {
                    val stereo = call.argument<Boolean>("stereo") ?: false
                    onSession(result) { s -> s.setAudioMode(stereo) }
                }
                "sendRaw" -> {
                    val cmds = try {
                        BoseProtocol.parseCommands(call.argument<String>("commands") ?: "")
                    } catch (e: IllegalArgumentException) {
                        result.error("BAD_COMMANDS", e.message, null)
                        return@setMethodCallHandler
                    }
                    onSession(result) { s -> cmds.forEach { s.sendRaw(it) }; true }
                }
                // Ingen "disconnected"-händelse härifrån: Flutter ska inte återansluta automatiskt.
                "disconnectAll" -> {
                    linkedPartner = null
                    lostPartner = null
                    pausedByAppAt = 0
                    io.execute {
                        val s = session
                        val host = sessionAddress
                        session = null; sessionAddress = null
                        val partners = try {
                            if (s != null) disconnectAll(s) else emptyList()
                        } catch (e: Exception) {
                            log("Disconnect stopped: ${e.message ?: e.javaClass.simpleName} – dropping the sound from the phone's side.")
                            emptyList()
                        } finally {
                            s?.close()
                        }
                        val released = listOfNotNull(host) + partners
                        releaseAudio(released)
                        if (released.isNotEmpty()) {
                            ReconnectGuard.arm(this, released)
                            log("Guard on for ${ReconnectGuard.MINUTES} min: if a speaker takes the phone back, the app drops it. CONNECT turns the guard off.")
                        }
                        mainHandler.post { result.success(null) }
                    }
                }
                else -> result.notImplemented()
            }
        }
        listenForBattery()
        listenForAudio()
    }

    // ---- Ljudanslutning (A2DP): bara läsning ----

    @SuppressLint("MissingPermission")
    private fun connectA2dpProxy() {
        if (a2dp != null) return
        try {
            adapter()?.getProfileProxy(this, object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                    a2dp = proxy
                    // Gränssnittet kan ha frågat innan proxyn var klar — skicka läget för anslutna enheter.
                    for (d in proxy.connectedDevices) {
                        channel.invokeMethod("audio", mapOf("address" to d.address, "connected" to true))
                    }
                }
                override fun onServiceDisconnected(profile: Int) { a2dp = null }
            }, BluetoothProfile.A2DP)
        } catch (_: Exception) {
            // Utan proxy visas ljudläget som okänt.
        }
    }

    /** true/false, eller null om det inte går att avgöra (proxyn inte klar / saknar behörighet). */
    @SuppressLint("MissingPermission")
    private fun audioConnected(d: BluetoothDevice): Boolean? = try {
        a2dp?.getConnectionState(d)?.let { it == BluetoothProfile.STATE_CONNECTED }
    } catch (_: Exception) { null }

    @SuppressLint("MissingPermission")
    private fun label(d: BluetoothDevice): String = try {
        (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) d.alias else null) ?: d.name ?: d.address
    } catch (_: Exception) { d.address }

    /** Högtalarna appen arbetar med just nu (värd, partner, sparade val). */
    private fun isOurSpeaker(address: String): Boolean =
        listOfNotNull(sessionAddress, linkedPartner, lostPartner, prefs.getString("primary", null), prefs.getString("partner", null))
            .any { it.equals(address, ignoreCase = true) }

    /**
     * Ljudets och radiolänkens läge. Förr gick ljudändringar bara till gränssnittet och syntes aldrig i loggen
     * (analysen 2026-12-17 kunde inte avgöra när ljudet försvann). Bygge 35 loggar dem.
     */
    private fun listenForAudio() {
        if (audioReceiver != null) return
        val r = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                @Suppress("DEPRECATION")
                val d = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
                when (intent.action) {
                    BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED -> {
                        val state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)
                        if (state != BluetoothProfile.STATE_CONNECTED && state != BluetoothProfile.STATE_DISCONNECTED) return
                        val up = state == BluetoothProfile.STATE_CONNECTED
                        log("Audio: ${label(d)} ${if (up) "connected" else "disconnected"}.")
                        channel.invokeMethod("audio", mapOf("address" to d.address, "connected" to up))
                    }
                    BluetoothA2dp.ACTION_PLAYING_STATE_CHANGED -> {
                        // Telefonens ljudström startar/stannar = musik spelade fram till nu (tystnadsregeln).
                        if (isOurSpeaker(d.address)) lastPlayingAt = System.currentTimeMillis()
                        when (intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)) {
                            BluetoothA2dp.STATE_PLAYING -> log("Audio: streaming to ${label(d)}.")
                            BluetoothA2dp.STATE_NOT_PLAYING -> log("Audio: stopped streaming to ${label(d)}.")
                        }
                    }
                    BluetoothDevice.ACTION_ACL_CONNECTED ->
                        if (isOurSpeaker(d.address)) log("Bluetooth: radio link to ${label(d)} up.")
                    BluetoothDevice.ACTION_ACL_DISCONNECTED ->
                        if (isOurSpeaker(d.address)) log("Bluetooth: radio link to ${label(d)} down.")
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
            addAction(BluetoothA2dp.ACTION_PLAYING_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
        }
        try {
            // Systemets broadcast — kräver ingen exported-flagga, men Android 13+ vill ha en uttrycklig.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(r, filter, Context.RECEIVER_EXPORTED)
            } else {
                registerReceiver(r, filter)
            }
            audioReceiver = r
        } catch (_: Exception) {
            // Ljudläget läses ändå vid CONNECT och uppdatering av listan.
        }
    }

    private fun adapter(): BluetoothAdapter? =
        (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter

    private fun requestBtPermission(result: MethodChannel.Result) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        ) {
            result.success(true)
            return
        }
        pendingPermission = result
        requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), REQ_BT)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_BT) {
            pendingPermission?.success(grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED)
            pendingPermission = null
        }
    }

    // ---- Androids egen batterinivå (HFP/BLE-rapporter) — fungerar för alla enheter, t.ex. Jabra ----

    /** Dold men tillgänglig API (BluetoothDevice.getBatteryLevel); -1 = okänd. */
    private fun androidBattery(d: BluetoothDevice): Int = try {
        d.javaClass.getMethod("getBatteryLevel").invoke(d) as Int
    } catch (_: Exception) { -1 }

    private fun androidConnected(d: BluetoothDevice): Boolean = try {
        d.javaClass.getMethod("isConnected").invoke(d) as Boolean
    } catch (_: Exception) { false }

    private fun listenForBattery() {
        if (batteryReceiver != null) return
        val r = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                @Suppress("DEPRECATION")
                val d = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
                val level = intent.getIntExtra(EXTRA_BATTERY_LEVEL, -1)
                channel.invokeMethod("battery", mapOf("address" to d.address, "level" to level))
            }
        }
        val filter = IntentFilter(ACTION_BATTERY_LEVEL_CHANGED)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(r, filter, Context.RECEIVER_EXPORTED)
            } else {
                registerReceiver(r, filter)
            }
            batteryReceiver = r
        } catch (_: Exception) {
            // Utan live-uppdatering läses nivån ändå vid uppdatering av listan.
        }
    }

    @SuppressLint("MissingPermission")
    private fun bondedDevices(result: MethodChannel.Result) {
        val adapter = adapter()
        if (adapter == null) {
            result.error("NO_BT", "This phone has no Bluetooth.", null)
            return
        }
        if (!adapter.isEnabled) {
            result.error("BT_OFF", "Bluetooth is off – turn it on and tap refresh.", null)
            return
        }
        connectA2dpProxy()
        // Läser bara telefonens lista över parkopplade enheter — ingen anslutning, ingen sökning.
        // Alias = namnet du själv gett enheten i telefonens Bluetooth-inställningar (Android 11+).
        result.success(adapter.bondedDevices.map {
            val name = (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) it.alias else null) ?: it.name ?: "Unknown"
            mapOf(
                "name" to name,
                "address" to it.address,
                "battery" to androidBattery(it),
                "connected" to androidConnected(it),
                "audio" to audioConnected(it),
            )
        })
    }

    // ---- Session mot vald högtalare ----

    /**
     * Försök starta telefonens ljud (A2DP) mot högtalaren, som Bose Connect gör (br4: telefonen öppnar A2DP
     * före Bose-kanalen). Dolt API (BluetoothA2dp.connect) — kan nekas. Utfallet loggas; "No audio"-pillen (öppnar Bluetooth-inställningarna) finns
     * kvar som reserv.
     */
    private fun tryConnectAudio(device: BluetoothDevice, stop: () -> Boolean = { false }) {
        val proxy = a2dp ?: return log("Audio: Android's audio service isn't ready – skipping auto-connect.")
        try {
            val ok = proxy.javaClass.getMethod("connect", BluetoothDevice::class.java).invoke(proxy, device) as? Boolean
            log(if (ok == true) "Audio: asked Android to connect the speaker's sound …" else "Audio: Android declined to connect the sound.")
            if (ok != true) return
            // Bose Connect öppnade sin kanal ca 0,3 s EFTER att ljudet var uppe. Fälttest 2026-12-02 21:13: kanalen
            // öppnad 1,5 s efter förfrågan, medan Ninja ännu anslöt ljudet → Ninja slutade svara och stängde kanalen.
            val end = System.currentTimeMillis() + 10000
            while (audioConnected(device) != true && System.currentTimeMillis() < end && !stop()) Thread.sleep(250)
            log(if (audioConnected(device) == true) "Audio: connected." else "Audio: not connected after 10 s – continuing.")
            Thread.sleep(500)
        } catch (e: java.lang.reflect.InvocationTargetException) {
            val c = e.targetException
            log("Audio: auto-connect not allowed (${c.javaClass.simpleName}: ${c.message ?: ""}).")
        } catch (e: Exception) {
            log("Audio: auto-connect not available (${e.javaClass.simpleName}).")
        }
    }

    /** Öppnar kontrollkanalen och minns vilken väg som fungerade för just den här högtalaren. */
    private fun openSession(device: BluetoothDevice): BoseSession? {
        val key = "route_${device.address}"
        val s = BoseSession.open(device, ::log, prefs.getString(key, null)) ?: return null
        prefs.edit().putString(key, s.route).apply()
        return s
    }

    /**
     * [auto] = automatisk återanslutning efter ett avbrott: bara öppna och läsa status — ingen utkastning,
     * så att en hackande kanal aldrig rör en pågående party.
     */
    private fun connect(address: String, auto: Boolean, result: MethodChannel.Result) {
        val adapter = adapter()
        if (adapter == null || !adapter.isEnabled) {
            result.error("BT_OFF", "Bluetooth is off.", null)
            return
        }
        val device = try {
            adapter.getRemoteDevice(address)
        } catch (e: IllegalArgumentException) {
            result.error("BAD_ADDRESS", "Invalid speaker address: $address", null)
            return
        }
        linkedPartner = null
        if (!auto) {
            lostPartner = null
            lastUserActionAt = System.currentTimeMillis()
            synchronized(relinkTimes) { relinkTimes.clear() }
            if (ReconnectGuard.disarm(this)) log("Reconnect guard off.")
        }
        io.execute {
            session?.close(); session = null; sessionAddress = null
            // Tillbaka i bygge 23 (Niklas 2026-12-01): utan den måste ljudet kopplas i Bluetooth-inställningarna.
            // Fälttest 14:12 samma dag: telefonen fick ljudet 8 s efter anropet och musiken startade.
            if (audioConnected(device) != true) tryConnectAudio(device)
            val s = openSession(device)
            if (s == null) {
                // Ingen Bose-kanal (t.ex. Jabra): bara Androids batterinivå.
                val status = mapOf(
                    "bose" to false, "battery" to androidBattery(device), "connected" to androidConnected(device),
                    "audio" to audioConnected(device),
                )
                mainHandler.post { result.success(status) }
                return@execute
            }
            session = s
            attach(s)
            sessionAddress = address
            val status: Map<String, Any?> = try {
                if (!auto) {
                    clearOnConnect(s)
                    s.quietPrompts()
                }
                val st = statusOf(s)
                // Android anslöt inte ljudet → be högtalaren ansluta telefonen själv (bygge 30, provat 2026-12-06).
                if (audioConnected(device) == false) speakerConnectsPhone(s)
                val charging = s.charger()
                s.requestPlayback()
                // Kanalen bröts mitt i en party och partnern är inte länkad längre → länka om (räknas mot RELINK_MAX).
                val lp = lostPartner
                if (auto && lp != null && linkedPartner == null && sessionAddress?.equals(lp, ignoreCase = true) != true) {
                    lostPartner = null
                    linkedPartner = lp
                    // En återlänkning som redan väntar (tappet kom före kanalbrottet) tar den nu, med den nya sessionen.
                    if (!relinkPending) scheduleRelink(lp, "the connection dropped during the party")
                }
                st + ("charging" to charging)
            } catch (e: NoAnswer) {
                log(e.message ?: "no answer")
                mapOf("bose" to true, "firmware" to s.firmware, "battery" to -1, "partners" to emptyList<Any>())
            } catch (e: Exception) {
                // Tappad mitt i CONNECT: säg det, i stället för "battery only".
                closeAfterError(e)
                mainHandler.post { result.error("LOST", "Lost the connection to the speaker.", null) }
                return@execute
            }
            mainHandler.post { result.success(status + ("audio" to audioConnected(device))) }
        }
    }

    /** Bara med säker telefonadress (namnmatchad): 05 01 kan vara en annan telefon som spelat senast. */
    private fun speakerConnectsPhone(s: BoseSession) {
        val phone = findPhone(s, null)
        if (phone == null || !phone.sure) { log("Audio: not sure which entry is this phone – not asking the speaker."); return }
        log("Audio: asking the speaker to connect this phone's sound …")
        log(if (s.connectSource(phone.address)) "Audio: the speaker connected the phone." else "Audio: the speaker didn't connect the phone.")
    }

    /** Lyssnar på det högtalaren skickar själv (volym, laddare, låtinfo, tappad partner) och läser var 3:e s. */
    private fun attach(s: BoseSession) {
        val nowPlaying = NowPlaying()
        speakerPlayState = -1 // ett gammalt "spelar" från förra högtalaren får inte starta musiken efter party
        s.listen { f ->
            // 05 05 03 02 <max> <nivå> = volym (bekräftat 2026-11-28 med högtalarens knappar: max 0x64).
            if (f.block == 0x05 && f.func == 0x05 && f.op == BoseProtocol.OP_STATUS && f.payload.size >= 2) {
                val max = f.payload[0].toInt() and 0xFF
                val level = f.payload[1].toInt() and 0xFF
                if (max > 0) mainHandler.post { channel.invokeMethod("volume", level * 100 / max) }
            }
            // 02 05 03 01 <00|01> = laddare ur/i (00 bekräftat 2026-11-29 när laddaren drogs ur).
            if (f.block == 0x02 && f.func == 0x05 && f.op == BoseProtocol.OP_STATUS && f.payload.isNotEmpty()) {
                val on = f.payload[0].toInt() != 0
                mainHandler.post { channel.invokeMethod("charging", on) }
            }
            // 05 04 03 03 <00 stopp | 01 spelar | 02 paus> <position i s, 16 bit> (br3). Kommer bara vid ändring,
            // så Flutter räknar upp själv mellan dem.
            if (f.block == 0x05 && f.func == 0x04 && f.op == BoseProtocol.OP_STATUS && f.payload.size >= 3) {
                val state = f.payload[0].toInt() and 0xFF
                val pos = ((f.payload[1].toInt() and 0xFF) shl 8) or (f.payload[2].toInt() and 0xFF)
                // Spelade fram till nu (eller spelar) → räknas som aktivitet för tystnadsregeln.
                if (state == 0x01 || speakerPlayState == 0x01) lastPlayingAt = System.currentTimeMillis()
                speakerPlayState = state
                mainHandler.post { channel.invokeMethod("playState", mapOf("state" to state, "position" to pos)) }
            }
            // 04 0B 03 01 <01 party | 02 stereo> — svar på STEREO/PARTY, kommer också själv efter en länk.
            if (f.block == 0x04 && f.func == 0x0B && f.op == BoseProtocol.OP_STATUS && f.payload.isNotEmpty()) {
                val stereo = (f.payload[0].toInt() and 0xFF) == 0x02
                mainHandler.post { channel.invokeMethod("audioMode", stereo) }
            }
            nowPlaying.feed(f)?.let { (title, artist, album) ->
                // Ingen GET 05 04 här (bort i bygge 26): Bose Connect skickar den aldrig, den kunde gå mitt i en
                // länkning, och båda party-tappen 2026-12-02 kom strax efter den. Ny låt = klockan börjar på 0.
                mainHandler.post {
                    channel.invokeMethod("nowPlaying", mapOf("title" to title, "artist" to artist, "album" to album))
                }
            }
            watchTestPartner(f)
            watchPartner(f)
        }
        startPumping()
    }

    /**
     * Tappad partner: högtalaren meddelar 04 02 06 06 <partner> (sågs vid unlink i br3/br4) och läget 01 03 går
     * från 21 (party) till 81 (br4). Kommer något av dem medan partnern ska vara länkad → återlänka.
     */
    private fun watchPartner(f: Frame) {
        val lp = linkedPartner ?: return
        val partner = parseAddress(lp) ?: return
        val dropped = f.block == 0x04 && f.func == 0x02 && f.op == BoseProtocol.OP_RESULT && f.startsWithAddress(partner)
        val partyOff = f.block == 0x01 && f.func == 0x03 && f.op == BoseProtocol.OP_STATUS &&
            f.payload.isNotEmpty() && (f.payload[0].toInt() and 0x80) != 0
        if (!dropped && !partyOff) return
        // Noteras även under en återlänkning, så att partyFlow inte rapporterar "klart" över ett tapp.
        lastDropAt = System.currentTimeMillis()
        if (relinkPending) return
        scheduleRelink(lp, if (dropped) "speaker reported the partner gone" else "party mode ended")
    }

    private fun scheduleRelink(partner: String, why: String) {
        val now = System.currentTimeMillis()
        if (!activeRecently()) {
            // Högtalarna somnar efter sagorna — ingen återlänkning som väcker dem och ropar "party connected".
            log("Partner left after ${quietText()} without music – not relinking. Tap PARTY to link again.")
            linkedPartner = null
            mainHandler.post { channel.invokeMethod("relink", mapOf("state" to "gave_up", "partner" to partner)) }
            return
        }
        synchronized(relinkTimes) {
            relinkTimes.removeAll { now - it > RELINK_WINDOW_MS }
            if (relinkTimes.size >= RELINK_MAX) {
                log("Partner dropped ($why) – not relinking automatically again (${RELINK_MAX}x in 30 min). Tap PARTY.")
                linkedPartner = null
                mainHandler.post { channel.invokeMethod("relink", mapOf("state" to "gave_up", "partner" to partner)) }
                return
            }
            relinkTimes += now
        }
        relinkPending = true
        log("Partner dropped ($why) – relinking in 5 s …")
        mainHandler.postDelayed({
            if (linkedPartner != partner) { relinkPending = false; return@postDelayed }
            abortParty = false
            channel.invokeMethod("relink", mapOf("state" to "start", "partner" to partner))
            try {
                io.execute { runRelink(partner) }
            } catch (_: RejectedExecutionException) {
                relinkPending = false
            }
        }, 5000)
    }

    private fun runRelink(partner: String) {
        val s = session
        var ok = false
        try {
            if (s != null && linkedPartner == partner) {
                ok = partyFlow(s, parseAddress(partner)!!, auto = true)
            }
        } catch (e: NoAnswer) {
            log(e.message ?: "no answer")
        } catch (e: Exception) {
            closeAfterError(e)
        }
        linkedPartner = if (ok) partner else null
        relinkPending = false
        log(if (ok) "Relinked ✔" else "Relink failed – tap PARTY to try again.")
        mainHandler.post { channel.invokeMethod("relink", mapOf("state" to "done", "ok" to ok, "partner" to partner)) }
    }

    /** Kör [work] på I/O-tråden mot den öppna sessionen. Tappad anslutning → "disconnected" till Flutter. */
    private fun onSession(result: MethodChannel.Result, work: (BoseSession) -> Any?) {
        io.execute {
            val s = session
            if (s == null) {
                mainHandler.post { result.error("NOT_CONNECTED", "Not connected – tap CONNECT first.", null) }
                return@execute
            }
            try {
                val value = work(s)
                mainHandler.post { result.success(value) }
            } catch (e: NoAnswer) {
                // Upptagen högtalare ≠ bruten anslutning: sessionen (och party-länken) lever kvar.
                log(e.message ?: "no answer")
                mainHandler.post { result.error("NO_ANSWER", e.message, null) }
            } catch (e: Exception) {
                closeAfterError(e)
                mainHandler.post { result.error("LOST", "Lost the connection to the speaker.", null) }
            }
        }
    }

    private fun closeAfterError(e: Exception) {
        log("Connection error: ${e.message ?: e.javaClass.simpleName}")
        // Tystnadsregeln (Niklas 2026-12-17): har inget spelat på länge har högtalaren troligen somnat.
        val rescue = activeRecently()
        if (!rescue) log("No music for ${quietText()} – letting the speakers sleep (no reconnect).")
        linkedPartner?.let { if (rescue) lostPartner = it }
        linkedPartner = null
        session?.close(); session = null; sessionAddress = null
        mainHandler.post { channel.invokeMethod("disconnected", mapOf("reconnect" to rescue)) }
    }

    // ---- Vilken post i högtalarens lista är DEN HÄR telefonen? ----

    /** [sure] = matchad på telefonens eget Bluetooth-namn. Osäker adress → appen kastar inte ut någonting. */
    private class Phone(val address: ByteArray, val sure: Boolean)

    @SuppressLint("MissingPermission")
    private fun ownName(): String? = try { adapter()?.name?.trim()?.takeIf { it.isNotEmpty() } } catch (_: Exception) { null }

    private fun namesMatch(a: String, b: String): Boolean {
        val x = a.trim().lowercase()
        val y = b.trim().lowercase()
        if (x == y) return true
        // Högtalaren kan ha kapat ett långt namn.
        return minOf(x.length, y.length) >= 8 && (x.startsWith(y) || y.startsWith(x))
    }

    /**
     * Förr kom adressen ur 05 01, men det är högtalarens AKTIVA LJUDKÄLLA — har frun eller dottern spelat
     * senast blev det deras telefon, och appen kastade då ut sin egen. Nu: telefonens namn matchas mot
     * högtalarens lista (sparas som "ownPhone"); 05 01 bara som osäker reserv för länkkommandot.
     */
    private fun findPhone(s: BoseSession, paired: List<PairedDevice>?): Phone? {
        val name = ownName()
        if (name != null && paired != null) {
            val hits = paired.filter { it.known && !it.speaker && namesMatch(it.name, name) }
            if (hits.size == 1) {
                prefs.edit().putString("ownPhone", hits[0].address.toAddress()).apply()
                return Phone(hits[0].address, true)
            }
        }
        val saved = parseAddress(prefs.getString("ownPhone", null))
        if (saved != null && (paired == null || paired.any { it.address.contentEquals(saved) })) return Phone(saved, true)
        val src = s.audioSource() ?: return null
        log("Couldn't find this phone (\"${name ?: "?"}\") in the speaker's list – using its current sound source.")
        return Phone(src, false)
    }

    private fun statusOf(s: BoseSession): Map<String, Any?> {
        s.pump()
        val paired = s.paired()
        val phone = findPhone(s, paired)
        // Bara Bose-högtalare kan vara party-partner (telefoner står också i listan).
        val partners = paired.filter { it.speaker }.filterNot { phone != null && it.address.contentEquals(phone.address) }
        if (!relinkPending) linkedPartner = partners.firstOrNull { it.connected }?.address?.toAddress()
        return mapOf(
            "bose" to true,
            "firmware" to s.firmware,
            "battery" to (s.battery() ?: -1),
            "phone" to phone?.address?.toAddress(),
            "partners" to partners.map { mapOf("name" to it.name, "address" to it.address.toAddress(), "linked" to it.connected) },
        )
    }

    // ---- Party ----

    private fun userParty(s: BoseSession, partnerAddress: String?): Boolean {
        val partner = parseAddress(partnerAddress) ?: return false.also { log("Pick a partner speaker first.") }
        linkedPartner = null
        val ok = partyFlow(s, partner, auto = false)
        if (ok) linkedPartner = partner.toAddress()
        return ok
    }

    /**
     * Försök 1 = som Bose Connect: bara länkkommandot (efter att andra telefoner kastats ut från värden).
     * Misslyckas det: försök 2 — avsluta halvlänken, rensa partnern via en egen kanal och länka igen.
     * Kanalen mot partnern får den att börja ta telefonljudet (br3), så den öppnas bara när det behövs.
     */
    /** [auto] = automatisk återlänkning: ger upp i stället för att länka när telefonens ljud inte kommer tillbaka. */
    private fun partyFlow(s: BoseSession, partner: ByteArray, auto: Boolean): Boolean {
        val paired = try { s.paired() } catch (e: NoAnswer) { log("Couldn't list the speaker's devices – continuing."); null }
        if (paired?.any { it.connected && it.address.contentEquals(partner) } == true) {
            log("The partner is already linked.")
            return true
        }
        val phone = findPhone(s, paired)
            ?: return false.also { log("The speaker didn't say which phone is playing and this phone's address isn't known yet – try again in a minute.") }
        if (abortParty) return aborted()
        if (phone.sure && paired != null) makeRoom(s, "the speaker", paired, listOf(phone.address, partner))
        if (abortParty) return aborted()
        if (!ensurePhoneAudio(auto)) return false
        waitForPhoneAudio(s, phone.address)
        if (abortParty) return aborted()
        val paused = pauseMusic(s)
        if (abortParty) {
            if (paused) resumeMusic(s)
            pausedByAppAt = 0
            return aborted()
        }
        val ok = linkTwice(s, partner, phone, auto)
        // Pausade appen musiken vid ett tidigare försök (som dog) ska den också startas igen (fälttest 2026-12-17 E).
        val resume = paused || pausePending()
        if (ok) {
            // Redan nu, så att ett avbrott under väntan nedan räknas som tappad party (lostPartner → återlänkning).
            linkedPartner = partner.toAddress()
            val linkedAt = System.currentTimeMillis()
            // Låt rollbytet och partnerns ljud sätta sig innan något strömmar eller skickas igen.
            s.settle(3000)
            if (lastDropAt >= linkedAt) {
                // Ingen automatisk återlänkning ovanpå (watchPartner kan redan ha lagt en): den väntande ser
                // att linkedPartner är tömd och avstår. Du ser "failed" och väljer själv.
                linkedPartner = null
                log("The partner dropped right after linking – the link failed.")
                if (resume) log("The music stays paused – press play when the speakers are back.")
                return false
            }
            if (resume) resumeMusic(s)
        } else if (resume) {
            // Dog länken spelar telefonen annars upp i sin egen högtalare.
            log("The music stays paused – press play when the speaker is back.")
        }
        return ok
    }

    private fun linkTwice(s: BoseSession, partner: ByteArray, phone: Phone, auto: Boolean): Boolean {
        if (s.party(partner, phone.address) { abortParty }) return true
        if (abortParty) return false

        log("First try failed – clearing the partner and trying once more …")
        s.unlink(partner)
        if (abortParty) return aborted()
        clearPartner(partner, phone)
        if (abortParty) return aborted()
        if (!ensurePhoneAudio(auto)) return false
        waitForPhoneAudio(s, phone.address)
        if (abortParty) return aborted()
        return s.party(partner, phone.address) { abortParty }
    }

    /**
     * Telefonens ljud (A2DP) till värden måste vara uppe före en länk (fälttest 2026-12-17 C: ljudet var borta,
     * appen länkade ändå och musiken kom ur mobilen). Är det nere: be Android ansluta det igen.
     * false = ge upp (bara vid automatisk återlänkning; vid PARTY skyddar resumeMusic mot ljud ur mobilen).
     */
    @SuppressLint("MissingPermission")
    private fun ensurePhoneAudio(auto: Boolean): Boolean {
        val host = sessionAddress?.let { a -> try { adapter()?.getRemoteDevice(a) } catch (_: Exception) { null } } ?: return true
        if (audioConnected(host) != false) return true
        log("Your phone's sound isn't connected to the speaker – connecting it first …")
        tryConnectAudio(host) { abortParty }
        if (audioConnected(host) != false) return true
        if (auto) {
            log("The phone's sound didn't come back – not relinking automatically. Tap PARTY when the sound is back.")
            return false
        }
        log("The phone's sound still isn't connected – linking anyway, but the app won't start the music.")
        return true
    }

    /**
     * Pausar spelaren före länkning (br3/br4 2026-12-03, och Boses eget råd). När partnern anslutit byter värden
     * roll till central på telefonlänken. Android spärrar det bytet så länge ljud strömmar och släpper spärren
     * först när strömmen stängts, ca 3 s efter paus. I br3 startade strömmen 140 ms efter partnerns steg 01,
     * mitt i bytet, och hela telefonlänken dog. Returnerar true om appen pausade (då startar den också igen).
     *
     * PAUSE skickas ALLTID (bygge 29): fälttest 2026-12-05 sa Android att inget spelade (isMusicActive false),
     * högtalaren pausade då själv och startade spelaren 0,9 s efter partnerns steg 05 → tapp. Att musiken spelade
     * avgörs därför också av högtalarens eget spelläge (05 04 = 01).
     */
    private fun pauseMusic(s: BoseSession): Boolean {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val playing = am.isMusicActive || speakerPlayState == 0x01
        mediaKey(am, KeyEvent.KEYCODE_MEDIA_PAUSE)
        if (!playing) {
            log("Sent PAUSE to the player (nothing seemed to play) before linking.")
            s.settle(1000)
            return false
        }
        log("Pausing the music while the speakers link …")
        val end = System.currentTimeMillis() + 3000
        while (am.isMusicActive && System.currentTimeMillis() < end) s.settle(250)
        if (am.isMusicActive) { log("The player didn't pause – linking anyway."); return false }
        pausedByAppAt = System.currentTimeMillis()
        var left = STREAM_CLOSE_MS
        while (left > 0 && !abortParty) { s.settle(250); left -= 250 }
        return true
    }

    /**
     * Startar musiken igen — men bara om ljudet går till högtalaren (fälttest 2026-12-17 C: PLAY skickades när
     * telefonens ljud var borta och musiken kom ur mobilen). Väntar högst 10 s på att ljudvägen är klar.
     * Okänt läge räknas som klart (som förr); bara ett tydligt "nej" stoppar.
     */
    @SuppressLint("MissingPermission")
    private fun resumeMusic(s: BoseSession) {
        val host = sessionAddress?.let { a -> try { adapter()?.getRemoteDevice(a) } catch (_: Exception) { null } }
        val end = System.currentTimeMillis() + 10000
        var problem = soundProblem(host)
        while (problem != null && System.currentTimeMillis() < end && !abortParty) {
            s.settle(500)
            problem = soundProblem(host)
        }
        if (problem != null) {
            log("Not starting the music: $problem. Press play when the sound is back on the speaker.")
            return
        }
        log("Starting the music again (sound goes to ${routeText() ?: "the speaker"}).")
        mediaKey(getSystemService(Context.AUDIO_SERVICE) as AudioManager, KeyEvent.KEYCODE_MEDIA_PLAY)
        pausedByAppAt = 0
    }

    /** null = ljudet går (troligen) till högtalaren; annars orsaken. */
    private fun soundProblem(host: BluetoothDevice?): String? {
        if (host != null && audioConnected(host) == false) return "the phone's sound isn't connected to the speaker"
        val route = mediaRoute() ?: return null
        val bt = route.any { it in BT_OUTPUTS }
        if (!bt && route.contains(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)) return "Android would play it on the phone's own speaker"
        return null
    }

    /**
     * Var Android spelar media just nu (AudioManager.getAudioDevicesForAttributes, API 33). Anropas via
     * reflektion så att bygget inte beror på API-nivån; null = okänt.
     */
    private fun mediaRoute(): List<Int>? {
        if (Build.VERSION.SDK_INT < 33) return null
        return try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()
            val list = am.javaClass.getMethod("getAudioDevicesForAttributes", AudioAttributes::class.java)
                .invoke(am, attrs) as? List<*> ?: return null
            list.mapNotNull { d -> try { d?.javaClass?.getMethod("getType")?.invoke(d) as? Int } catch (_: Exception) { null } }
        } catch (_: Exception) {
            null
        }
    }

    private fun routeText(): String? {
        val route = mediaRoute() ?: return null
        return when {
            route.any { it in BT_OUTPUTS } -> "Bluetooth"
            route.contains(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) -> "the phone's speaker"
            route.isEmpty() -> null
            else -> "output type ${route.joinToString()}"
        }
    }

    private fun mediaKey(am: AudioManager, code: Int) {
        try {
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
        } catch (e: Exception) {
            log("Couldn't send the media key (${e.javaClass.simpleName}).")
        }
    }

    /** Fälttest 2026-11-30: länk skickad medan värden ännu anslöt telefonens ljud (steg 05) → fel 0B. */
    private fun waitForPhoneAudio(s: BoseSession, phone: ByteArray) {
        val step = s.deviceStep(phone)
        if (step != null && step < 0x07) {
            log("Waiting for your phone's sound to finish connecting …")
            s.awaitDeviceStep(phone, 0x07, 10000)
        }
    }

    private fun aborted(): Boolean {
        log("Aborted before the link command was sent.")
        return false
    }

    /**
     * Niklas regel 2026-11-27: Bossmans högtalare kastar alltid ut andra anslutningar.
     * Kopplar bort allt anslutet utom [keep] — men BARA enheter vars typ är känd (04 05 svarade). En okänd
     * post kan vara partnern i en pågående party och lämnas därför orörd.
     */
    private fun makeRoom(
        s: BoseSession, speaker: String, paired: List<PairedDevice>, keep: List<ByteArray>, keepSpeakers: Boolean = false,
    ) {
        for (d in paired.filter { p -> p.connected && keep.none { it.contentEquals(p.address) } }) {
            if (!d.known) { log("${d.name} is connected to $speaker but didn't say what it is – leaving it alone."); continue }
            if (keepSpeakers && d.speaker) continue
            log("${d.name} is connected to $speaker – disconnecting it …")
            if (!s.disconnectDevice(d.address)) log("${d.name} may still be connected – continuing.")
        }
    }

    /**
     * Vid manuell CONNECT: koppla bort andra telefoner från högtalaren. Behåll den här telefonen och alla
     * Bose-högtalare (en pågående party ska inte brytas). Osäker telefonadress → rör ingenting.
     */
    private fun clearOnConnect(s: BoseSession) {
        val paired = try { s.paired() } catch (e: NoAnswer) { log("Couldn't check for other devices – continuing."); return }
        val phone = findPhone(s, paired)
        if (phone == null || !phone.sure) { log("Not sure which entry is this phone – not disconnecting anything."); return }
        makeRoom(s, "the speaker", paired, listOf(phone.address), keepSpeakers = true)
    }

    /**
     * Försök 2 av party: en kort egen kanal till partnern som kopplar bort andra telefoner där (t.ex. någon som
     * spelar direkt på Lantern), och sist den här telefonen (fälttest 2026-11-30: telefonen satt kvar på Ninja
     * som partner → fel 0B/0D). Att släppa telefonen kan stänga kanalen, därför sist. Når vi inte partnern
     * länkar vi ändå.
     */
    @SuppressLint("MissingPermission")
    private fun clearPartner(partner: ByteArray, phone: Phone) {
        val primary = parseAddress(sessionAddress) ?: return
        val device = (try { adapter()?.getRemoteDevice(partner.toAddress()) } catch (_: Exception) { null }) ?: return
        log("Checking the partner speaker for other connections …")
        val p = openSession(device)
        if (p == null) { log("Couldn't reach the partner's control channel – linking anyway."); return }
        try {
            val list = try { p.paired() } catch (e: NoAnswer) { log("The partner didn't list its devices – linking anyway."); null }
            // Tysta partnern (bygge 29): den är olänkad här (0x80 satt). Före släppet av telefonen, som kan stänga kanalen.
            p.quietPrompts()
            if (list != null) {
                makeRoom(p, "the partner", list, listOf(primary, phone.address))
                if (phone.sure && list.any { it.connected && it.address.contentEquals(phone.address) }) {
                    log("Your phone is connected to the partner – releasing it …")
                    try { p.disconnectDevice(phone.address) } catch (_: Exception) { /* kanalen stängs av just detta */ }
                }
            }
        } catch (e: Exception) {
            log("Partner check stopped: ${e.message ?: e.javaClass.simpleName} – linking anyway.")
        } finally {
            p.close()
        }
        Thread.sleep(2000)
    }

    private fun unlink(s: BoseSession, partnerAddress: String?): Boolean {
        val partner = parseAddress(partnerAddress) ?: return false.also { log("Pick a partner speaker first.") }
        if (!s.unlink(partner)) return false
        s.quietPrompts()
        return true
    }

    /**
     * DISCONNECT ALL (Niklas 2026-12-05): avsluta party och släpp allt från värden, den här telefonen sist — som
     * Bose Connects Disconnect (br4: 04 02 <partner>, sedan 04 02 <telefon>). Ingen VP-skrivning mitt i party
     * (fälttest 2026-12-06 20:37: högtalaren svarade inte, kostade 2 s, meddelandet kom ändå).
     * Returnerar adresserna som telefonens ljud ska släppas från efteråt (partnern kan ta telefonen själv,
     * sågs 2026-11-29).
     */
    private fun disconnectAll(s: BoseSession): List<String> {
        log("Disconnecting everything …")
        val paired = try { s.paired() } catch (e: NoAnswer) { log("Couldn't list the speaker's devices – continuing."); null }
        val phone = findPhone(s, paired)
        val partners = paired.orEmpty().filter { it.connected && it.speaker }
        if (partners.isNotEmpty()) {
            for (p in partners) {
                log("Ending the party with ${p.name} …")
                s.unlink(p.address)
            }
        }
        s.quietPrompts()
        // Andra telefoner först: när den här telefonen släpps stänger högtalaren oftast kanalen.
        for (d in paired.orEmpty()) {
            if (!d.connected || d.speaker || !d.known || (phone != null && d.address.contentEquals(phone.address))) continue
            log("Disconnecting ${d.name} …")
            s.disconnectDevice(d.address)
        }
        if (phone != null) {
            log("Releasing your phone from the speaker …")
            try {
                if (!s.disconnectDevice(phone.address)) log("Dropping the sound from the phone's side instead.")
            } catch (e: Exception) {
                log("The speaker closed the channel (${e.message ?: e.javaClass.simpleName}) – expected.")
            }
        } else {
            log("Not sure which entry is this phone – asking Android to drop the sound instead.")
        }
        return partners.map { it.address.toAddress() }
    }

    /**
     * Släpper telefonens ljud (A2DP) mot [addresses] från telefonens sida, via dolt API (BluetoothA2dp.disconnect,
     * kan nekas). Bevakar i 8 s, eftersom partnern kan ta telefonen några sekunder efter att värden släppt den.
     */
    @SuppressLint("MissingPermission")
    private fun releaseAudio(addresses: List<String>) {
        val proxy = a2dp ?: return log("Audio: Android's audio service isn't ready – can't check the sound.")
        val devices = addresses.distinct().mapNotNull { a -> try { adapter()?.getRemoteDevice(a) } catch (_: Exception) { null } }
        val asked = mutableSetOf<String>()
        val end = System.currentTimeMillis() + 8000
        while (System.currentTimeMillis() < end) {
            for (d in devices) {
                if (audioConnected(d) != true || !asked.add(d.address)) continue
                askDropSound(proxy, d)
            }
            Thread.sleep(500)
        }
        val still = devices.filter { audioConnected(it) == true }
        log(if (still.isEmpty()) "All disconnected ✔" else "Sound still connected to ${still.joinToString { it.address }} – disconnect it in Bluetooth settings.")
    }

    private fun askDropSound(proxy: BluetoothProfile, d: BluetoothDevice) {
        try {
            val ok = proxy.javaClass.getMethod("disconnect", BluetoothDevice::class.java).invoke(proxy, d) as? Boolean
            log(if (ok == true) "Audio: asked Android to drop the sound to ${d.address} …" else "Audio: Android declined to drop the sound to ${d.address}.")
        } catch (e: java.lang.reflect.InvocationTargetException) {
            val c = e.targetException
            log("Audio: dropping the sound not allowed (${c.javaClass.simpleName}: ${c.message ?: ""}).")
        } catch (e: Exception) {
            log("Audio: dropping the sound not available (${e.javaClass.simpleName}).")
        }
    }

    // ---- AUTO TEST (Niklas 2026-12-22): mäter vad som får party att lyckas, utan hex och utan att lyssna ----
    //
    // TEST_BLOCKS block med 4 varv var. Värden växlar mellan blocken; i varje block 2 varv med musik (som vanlig
    // användning: spelar → paus → länk → PLAY efter 3 s) och 2 tysta, i slumpad ordning. Varje varv = ETT
    // länkförsök (inget försök 2, ingen återlänkning), håll i 30 s, koppla isär. Rapporten sparas efter varje varv.

    /** Logg under pågående varv (null = inget test). */
    @Volatile private var testLog: MutableList<Pair<Long, String>>? = null
    @Volatile private var testPartner: ByteArray? = null

    /** Första tecknet på att partnern försvann, och när. Bara på I/O-tråden. */
    private var testDrop: Pair<Long, String>? = null
    private val testFile by lazy { File(filesDir, "bossman-autotest.txt") }

    private class TestRound(val no: Int, val at: Long, val host: String, val music: Boolean) {
        var tried = false // länkkommandot skickades → varvet räknas
        var linkMs = -1L // tid till bekräftad länk, -1 = länken lyckades inte
        var heldMs = 0L
        var held = false
        var result = "not run"
        var trail: List<String> = emptyList() // sista loggraderna före ett fel
    }

    private fun watchTestPartner(f: Frame) {
        val p = testPartner ?: return
        if (testDrop != null) return
        val gone = f.block == 0x04 && f.func == 0x02 && f.op == BoseProtocol.OP_RESULT && f.startsWithAddress(p)
        val partyOff = f.block == 0x01 && f.func == 0x03 && f.op == BoseProtocol.OP_STATUS &&
            f.payload.isNotEmpty() && (f.payload[0].toInt() and 0x80) != 0
        if (gone) testDrop = System.currentTimeMillis() to "host reported the partner gone"
        else if (partyOff) testDrop = System.currentTimeMillis() to "host left party mode"
    }

    private fun testClose() {
        session?.let { it.listen { }; it.close() }
        session = null
        sessionAddress = null
    }

    private fun musicActive() = (getSystemService(Context.AUDIO_SERVICE) as AudioManager).isMusicActive

    /** Varför testet inte kan starta, null = klart att köra. Ändrar ingenting. */
    @SuppressLint("MissingPermission")
    private fun autoTestProblem(partnerAddress: String): String? {
        val s = session ?: return "Not connected – tap CONNECT first."
        if (parseAddress(partnerAddress) == null) return "Pick a partner speaker first."
        val bonded = try { adapter()?.bondedDevices.orEmpty() } catch (_: Exception) { emptySet<BluetoothDevice>() }
        if (bonded.none { it.address.equals(partnerAddress, ignoreCase = true) }) {
            return "The partner speaker isn't paired with this phone, so it can't be the host."
        }
        if (!musicActive() && speakerPlayState != 0x01) return "Start some music first (a playlist longer than an hour), then tap AUTO TEST."
        val paired = try { s.paired() } catch (e: NoAnswer) { return "The speaker is busy – try again in a minute." }
        if (findPhone(s, paired)?.sure != true) return "Couldn't tell which entry in the speaker's list is this phone."
        return null
    }

    private fun runAutoTest(partnerAddress: String, build: Int): String {
        val speakers = listOf(sessionAddress ?: return "Not connected.", partnerAddress)
        val adapter = adapter() ?: return "Bluetooth is off."
        val names = speakers.map { label(adapter.getRemoteDevice(it)) }
        val phone = findPhone(session ?: return "Not connected.", null)?.address ?: return "This phone's address isn't known."
        ReconnectGuard.disarm(this)
        val rounds = mutableListOf<TestRound>()
        val power = mutableListOf<String>()
        val total = TEST_BLOCKS * 4
        var end = "running"
        fun save() {
            try { testFile.writeText(testReport(rounds, power, names, build, total, end)) } catch (_: Exception) {}
        }
        log("Auto test: $total rounds.")
        try {
            blocks@ for (block in 0 until TEST_BLOCKS) {
                val h = block % 2
                for ((i, music) in listOf(true, true, false, false).shuffled().withIndex()) {
                    if (abortParty) { end = "stopped by you"; break@blocks }
                    val r = TestRound(rounds.size + 1, System.currentTimeMillis(), names[h], music)
                    val line = "Round ${r.no} of $total · ${r.host} as host · ${if (music) "music" else "silent"}"
                    log("Auto test: $line")
                    mainHandler.post { channel.invokeMethod("test", line) }
                    if (!testHost(speakers[h], speakers[1 - h], phone)) {
                        end = if (abortParty) "stopped by you" else "stopped: no contact with ${names[h]}"
                        break@blocks
                    }
                    if (i == 0) testPower(names[h])?.let { power += it }
                    rounds += r
                    testRound(r, speakers[h], speakers[1 - h], phone)
                    if (abortParty && !r.held) { r.tried = false; r.result = "stopped by you" }
                    log("Auto test: round ${r.no}: ${r.result}")
                    save()
                }
            }
            if (end == "running") end = "finished"
        } finally {
            if (end == "running") end = "stopped by an error"
            mediaKey(getSystemService(Context.AUDIO_SERVICE) as AudioManager, KeyEvent.KEYCODE_MEDIA_PAUSE)
            save()
        }
        return "Auto test $end – ${rounds.size} of $total rounds. Tap COPY RESULT."
    }

    /** Batteri och laddare för värden i blocket (laddaren är en misstänkt orsak, analysen 2026-12-17). */
    private fun testPower(name: String): String? {
        val s = session ?: return null
        return try {
            val level = s.battery()
            val charger = when (s.charger()) { true -> "charger in"; false -> "charger out"; null -> "charger ?" }
            "$name ${level ?: "?"}% $charger firmware ${s.firmware}"
        } catch (e: Exception) {
            testClose()
            null
        }
    }

    /** Ser till att [host] har kontrollkanalen och telefonens ljud, och att [other] inte har telefonen. */
    private fun testHost(host: String, other: String, phone: ByteArray): Boolean {
        val open = session
        if (open != null && sessionAddress.equals(host, ignoreCase = true)) return true
        val adapter = adapter() ?: return false
        val device = adapter.getRemoteDevice(host)
        val otherDevice = adapter.getRemoteDevice(other)
        if (open != null) {
            log("Auto test: changing host …")
            try { open.disconnectDevice(phone) } catch (_: Exception) { /* kanalen stängs av just detta */ }
        }
        testClose()
        for (attempt in 1..4) {
            if (attempt > 1) {
                log("Auto test: no contact – trying again in ${10 * (attempt - 1)} s …")
                val until = System.currentTimeMillis() + 10_000L * (attempt - 1)
                while (System.currentTimeMillis() < until && !abortParty) Thread.sleep(250)
            }
            if (abortParty) return false
            dropSoundFrom(otherDevice)
            if (audioConnected(device) != true) tryConnectAudio(device) { abortParty }
            val s = openSession(device) ?: continue
            session = s
            sessionAddress = host
            attach(s)
            try {
                clearOnConnect(s)
                s.quietPrompts()
                if (audioConnected(device) == false) speakerConnectsPhone(s)
                s.requestPlayback()
                return true
            } catch (e: Exception) {
                log("Auto test: lost the host (${e.message ?: e.javaClass.simpleName}).")
                testClose()
            }
        }
        return false
    }

    private fun dropSoundFrom(d: BluetoothDevice) {
        val proxy = a2dp ?: return
        if (audioConnected(d) != true) return
        askDropSound(proxy, d)
        val until = System.currentTimeMillis() + 5000
        while (audioConnected(d) == true && System.currentTimeMillis() < until && !abortParty) Thread.sleep(250)
    }

    private fun testRound(r: TestRound, host: String, other: String, phone: ByteArray) {
        val s = session ?: run { r.result = "connection lost before the link"; return }
        val partner = parseAddress(other) ?: return
        val adapter = adapter() ?: return
        val hostDevice = adapter.getRemoteDevice(host)
        val events = mutableListOf<Pair<Long, String>>()
        testLog = events
        testPartner = partner
        var linkedAt = 0L
        try {
            if (s.paired().any { it.connected && it.address.contentEquals(partner) }) {
                s.unlink(partner)
                s.settle(3000)
            }
            dropSoundFrom(adapter.getRemoteDevice(other))
            if (!ensurePhoneAudio(auto = true)) { r.result = "phone's sound not connected"; return }
            waitForPhoneAudio(s, phone)
            if (r.music) {
                resumeMusic(s)
                s.settle(6000)
                if (!musicActive()) { r.result = "the music didn't start"; return }
            }
            pauseMusic(s)
            if (abortParty) return

            r.tried = true
            val t0 = System.currentTimeMillis()
            if (!s.party(partner, phone) { abortParty }) {
                r.result = "LINK FAILED after ${testSeconds(System.currentTimeMillis() - t0)} s"
                return
            }
            linkedAt = System.currentTimeMillis()
            r.linkMs = linkedAt - t0
            testDrop = null
            var resumed = false
            while (System.currentTimeMillis() - linkedAt < TEST_HOLD_MS) {
                if (abortParty) return
                s.settle(250)
                val drop = testDrop
                    ?: if (audioConnected(hostDevice) == false) System.currentTimeMillis() to "phone's sound dropped" else null
                if (drop != null) {
                    r.heldMs = drop.first - linkedAt
                    r.result = "DROPPED after ${testSeconds(r.heldMs)} s: ${drop.second}"
                    return
                }
                if (r.music && !resumed && System.currentTimeMillis() - linkedAt >= 3000) {
                    resumed = true
                    resumeMusic(s)
                }
            }
            r.heldMs = TEST_HOLD_MS
            val silent = r.music && !musicActive()
            val still = try { s.paired().any { it.connected && it.address.contentEquals(partner) } } catch (e: NoAnswer) { null }
            if (still == false) {
                r.result = "DROPPED within 30 s: partner missing at the final check"
                return
            }
            r.held = true
            r.result = "held 30 s" + (if (still == null) " (host didn't answer the final check)" else "") +
                (if (silent) " (music wasn't playing at the end)" else "")
        } catch (e: NoAnswer) {
            r.result = "host busy before the link"
        } catch (e: Exception) {
            val why = "control channel lost (${e.message ?: e.javaClass.simpleName})"
            if (linkedAt > 0) r.heldMs = System.currentTimeMillis() - linkedAt
            r.result = when {
                linkedAt > 0 -> "DROPPED after ${testSeconds(r.heldMs)} s: $why"
                r.tried -> "LINK FAILED: $why"
                else -> "$why before the link"
            }
            testClose()
        } finally {
            testLog = null
            testPartner = null
            if (!r.held) {
                val stamp = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
                r.trail = synchronized(events) { events.takeLast(12).map { (t, m) -> "${stamp.format(Date(t))}  $m" } }
            }
            // Samma utgångsläge inför nästa varv: tyst, isärkopplat, 5 s vila.
            mediaKey(getSystemService(Context.AUDIO_SERVICE) as AudioManager, KeyEvent.KEYCODE_MEDIA_PAUSE)
            try {
                session?.let {
                    if (r.tried) it.unlink(partner)
                    if (!abortParty) it.settle(5000)
                }
            } catch (e: Exception) {
                log("Auto test: channel lost while unlinking (${e.message ?: e.javaClass.simpleName}).")
                testClose()
            }
        }
    }

    private fun testSeconds(ms: Long) = String.format(Locale.US, "%.1f", ms / 1000.0)

    private fun testReport(
        rounds: List<TestRound>, power: List<String>, names: List<String>, build: Int, total: Int, end: String,
    ) = buildString {
        appendLine("BOSSMAN AUTO TEST · build $build · Android ${Build.VERSION.RELEASE} · ${rounds.size} of $total rounds · $end")
        appendLine()
        appendLine("host | mode | tried | linked | held 30 s | median link time")
        for (name in names) for (music in listOf(true, false)) {
            val g = rounds.filter { it.host == name && it.music == music && it.tried }
            val times = g.filter { it.linkMs >= 0 }.map { it.linkMs }.sorted()
            val median = if (times.isEmpty()) "-" else "${testSeconds(times[times.size / 2])} s"
            appendLine("$name | ${if (music) "music" else "silent"} | ${g.size} | ${times.size} | ${g.count { it.held }} | $median")
        }
        appendLine()
        power.forEach { appendLine("Host power: $it") }
        appendLine()
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        for (r in rounds) {
            val link = if (r.linkMs >= 0) " · linked in ${testSeconds(r.linkMs)} s" else ""
            appendLine("#${r.no} ${stamp.format(Date(r.at))} ${r.host} ${if (r.music) "music" else "silent"}$link · ${r.result}")
            r.trail.forEach { appendLine("      $it") }
        }
    }

    /**
     * ROKAD (Niklas 2026-11-29: värden bars ut ur rummet, partnern skulle spela vidare). Partnern blir värd:
     * 1) öppna partnerns kanal (når vi den inte ändras ingenting), 2) avsluta party och koppla bort telefonen
     * från gamla värden, 3) byt session till partnern, kasta ut andra telefoner där, 4) vänta på att partnern
     * själv tar telefonen (sågs 2026-11-29: inom 5 s). Returnerar ny status, eller null om inget ändrades.
     */
    @SuppressLint("MissingPermission")
    private fun swap(s: BoseSession, partnerAddress: String?): Map<String, Any?>? {
        val partner = parseAddress(partnerAddress) ?: return null.also { log("Pick a partner speaker first.") }
        val paired = try { s.paired() } catch (e: NoAnswer) { null }
        val phone = findPhone(s, paired)
            ?: return null.also { log("The speaker didn't say which phone is playing and this phone's address isn't known yet – try again in a minute.") }
        val device = (try { adapter()?.getRemoteDevice(partner.toAddress()) } catch (_: Exception) { null })
            ?: return null.also { log("The partner speaker isn't paired with this phone.") }
        log("Swap: reaching the partner speaker …")
        val p = openSession(device)
            ?: return null.also { log("Couldn't reach the partner – nothing changed.") }
        log("Swap: ending the party and releasing your phone from the old host …")
        try {
            s.unlink(partner)
            s.disconnectDevice(phone.address)
        } catch (e: Exception) {
            log("Old host stopped answering (${e.message ?: e.javaClass.simpleName}) – continuing.")
        }
        s.listen { }
        s.close()
        session = p
        sessionAddress = partner.toAddress()
        attach(p)
        return try {
            val list = try { p.paired() } catch (e: NoAnswer) { null }
            if (phone.sure && list != null) makeRoom(p, "the new host", list, listOf(phone.address), keepSpeakers = true)
            log("Waiting for the new host to take your phone …")
            val step = p.awaitDeviceStep(phone.address, 0x07, 20000)
            log(
                when {
                    step == null -> "The new host didn't connect your phone – tap No audio and connect it there."
                    step >= 0x07 -> "Your phone is connected to the new host."
                    else -> "The new host is still connecting your phone (step $step)."
                }
            )
            p.quietPrompts()
            val st = statusOf(p)
            p.requestPlayback()
            st + ("audio" to audioConnected(device))
        } catch (e: NoAnswer) {
            log(e.message ?: "no answer")
            mapOf(
                "bose" to true, "firmware" to p.firmware, "battery" to -1,
                "partners" to emptyList<Any>(), "audio" to audioConnected(device),
            )
        }
    }

    companion object {
        private const val REQ_BT = 4711
        private const val ACTION_BATTERY_LEVEL_CHANGED = "android.bluetooth.device.action.BATTERY_LEVEL_CHANGED"
        private const val EXTRA_BATTERY_LEVEL = "android.bluetooth.device.extra.BATTERY_LEVEL"
        private const val LOG_MAX_BYTES = 1_000_000L
        private const val LOG_COPY_CHARS = 150_000
        private const val RELINK_MAX = 3
        private const val RELINK_WINDOW_MS = 30 * 60 * 1000L

        /** Paus → stängd ljudström tog ca 3 s i br3 (AVDTP SUSPEND); en sekunds marginal. */
        private const val STREAM_CLOSE_MS = 4000
        private const val KEEPALIVE_MS = 5 * 60 * 1000L

        /** AUTO TEST: 6 block à 4 varv, partyt hålls 30 s (tappen har kommit 3–10 s efter länken). */
        private const val TEST_BLOCKS = 6
        private const val TEST_HOLD_MS = 30_000L

        /** Tystnad längre än så här = högtalarna får somna, ingen automatik (Niklas 2026-12-17). */
        private const val QUIET_MS = 2 * 60 * 1000L

        /** Hur länge "appen pausade musiken" gäller efter ett avbrott. */
        private const val PAUSE_VALID_MS = 5 * 60 * 1000L

        /** Bluetooth-utgångar: A2DP, BLE-headset/-högtalare, BLE-broadcast. */
        private val BT_OUTPUTS = setOf(
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, 26, 27, 30,
        )
    }
}

/**
 * Vakt efter DISCONNECT ALL (Niklas 2026-12-07: Lantern blinkade blått och tog tillbaka telefonen 16 min senare).
 * I [MINUTES] min efter DISCONNECT ALL: ansluter en av de släppta högtalarna till telefonen igen (ACL_CONNECTED,
 * kommer även när appen är stängd) → släpp ljud (A2DP) och samtal (HFP) från telefonens sida, högst [MAX_DROPS]
 * gånger. CONNECT i appen stänger av vakten. Vem som tar initiativet (telefonen eller högtalaren) är obevisat.
 */
object ReconnectGuard {
    const val MINUTES = 30
    private const val MAX_DROPS = 5
    private const val PREFS = "bossman"

    fun arm(context: Context, addresses: List<String>) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong("guardUntil", System.currentTimeMillis() + MINUTES * 60_000L)
            .putString("guardDevices", addresses.joinToString(",") { it.uppercase() })
            .putInt("guardDrops", 0)
            .apply()
    }

    /** true om vakten var på. */
    fun disarm(context: Context): Boolean {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val was = p.getLong("guardUntil", 0L) > System.currentTimeMillis()
        p.edit().remove("guardUntil").remove("guardDevices").remove("guardDrops").apply()
        return was
    }

    /** Ska [address] släppas nu? Räknar upp antalet släpp. */
    fun claim(context: Context, address: String): Boolean {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (p.getLong("guardUntil", 0L) < System.currentTimeMillis()) return false
        val devices = p.getString("guardDevices", "").orEmpty().split(',')
        if (address.uppercase() !in devices) return false
        val drops = p.getInt("guardDrops", 0)
        if (drops >= MAX_DROPS) return false
        p.edit().putInt("guardDrops", drops + 1).apply()
        return true
    }

    /** Samma fil och format som appens logg (MainActivity.persist). */
    @Synchronized
    fun log(context: Context, msg: String) {
        try {
            val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
            File(context.filesDir, "bossman-log.txt").appendText("$stamp  $msg\n")
        } catch (_: Exception) {
            // Loggen får aldrig fälla något.
        }
    }
}

class GuardReceiver : BroadcastReceiver() {
    @SuppressLint("MissingPermission")
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != BluetoothDevice.ACTION_ACL_CONNECTED) return
        @Suppress("DEPRECATION")
        val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
        val app = context.applicationContext
        if (!ReconnectGuard.claim(app, device.address)) return
        ReconnectGuard.log(app, "Guard: ${device.address} connected to the phone again – dropping it …")
        val adapter = (app.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter ?: return
        val pending = goAsync()
        val handler = Handler(Looper.getMainLooper())
        val proxies = mutableMapOf<Int, BluetoothProfile>()
        var finished = false

        fun drop(profile: Int, name: String) {
            val proxy = proxies[profile] ?: return
            try {
                if (proxy.getConnectionState(device) == BluetoothProfile.STATE_DISCONNECTED) return
                val ok = proxy.javaClass.getMethod("disconnect", BluetoothDevice::class.java).invoke(proxy, device) as? Boolean
                ReconnectGuard.log(app, if (ok == true) "Guard: asked Android to drop $name." else "Guard: Android declined to drop $name.")
            } catch (e: Exception) {
                ReconnectGuard.log(app, "Guard: couldn't drop $name (${e.javaClass.simpleName}).")
            }
        }

        fun finish() {
            if (finished) return
            finished = true
            drop(BluetoothProfile.A2DP, "the sound")
            drop(BluetoothProfile.HEADSET, "calls")
            for ((profile, proxy) in proxies) try { adapter.closeProfileProxy(profile, proxy) } catch (_: Exception) {}
            pending.finish()
        }

        val listener = object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) { proxies[profile] = proxy }
            override fun onServiceDisconnected(profile: Int) { proxies.remove(profile) }
        }
        try {
            adapter.getProfileProxy(app, listener, BluetoothProfile.A2DP)
            adapter.getProfileProxy(app, listener, BluetoothProfile.HEADSET)
        } catch (e: Exception) {
            ReconnectGuard.log(app, "Guard: Android's Bluetooth services unavailable (${e.javaClass.simpleName}).")
            pending.finish()
            return
        }
        // ACL kommer före ljudet: vänta tills A2DP/HFP kopplats (högst 8 s), annars släpps inget.
        val end = SystemClock.uptimeMillis() + 8000
        handler.post(object : Runnable {
            override fun run() {
                if (finished) return
                val up = proxies.values.any { p ->
                    try { p.getConnectionState(device) == BluetoothProfile.STATE_CONNECTED } catch (_: Exception) { false }
                }
                if ((up && proxies.size == 2) || SystemClock.uptimeMillis() >= end) {
                    // Ge den andra profilen en sekund att komma upp, så att båda släpps i samma svep.
                    handler.postDelayed({ finish() }, if (up) 1000 else 0)
                    return
                }
                handler.postDelayed(this, 250)
            }
        })
    }
}

/**
 * Tom tjänst: finns bara för att Android ska kunna ge appen "Notification access", som krävs för att läsa
 * spelarens mediasession (låtens längd och position). Högtalaren skickar aldrig längden (Niklas 2026-12-01:
 * vill se tid kvar av låten/sagan). Appen läser inga notiser. Ligger i den här filen för att inte lägga
 * till en ny fil i repot.
 */
class MediaListener : NotificationListenerService() {
    companion object {
        fun component(context: Context) = ComponentName(context, MediaListener::class.java)

        fun granted(context: Context): Boolean = try {
            val enabled = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners") ?: ""
            val me = component(context)
            enabled.split(':').any { ComponentName.unflattenFromString(it) == me }
        } catch (_: Exception) {
            false
        }

        /**
         * Position och längd (ms) från appen som spelar (Spotify, Storytel …). null = ingen åtkomst eller
         * ingen spelare. En spelande session vinner, annars den senast aktiva.
         */
        fun current(context: Context): Map<String, Any?>? {
            if (!granted(context)) return null
            return try {
                val msm = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
                val sessions: List<MediaController> = msm.getActiveSessions(component(context))
                val c = sessions.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
                    ?: sessions.firstOrNull() ?: return null
                val state = c.playbackState ?: return null
                val playing = state.state == PlaybackState.STATE_PLAYING
                var pos = state.position
                if (playing && state.lastPositionUpdateTime > 0) {
                    pos += ((SystemClock.elapsedRealtime() - state.lastPositionUpdateTime) * state.playbackSpeed).toLong()
                }
                val meta = c.metadata
                val duration = meta?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
                mapOf(
                    "position" to pos.coerceAtLeast(0L),
                    "duration" to duration,
                    "playing" to playing,
                    "title" to meta?.getString(MediaMetadata.METADATA_KEY_TITLE),
                )
            } catch (_: Exception) {
                null // SecurityException om åtkomsten dragits in m.m.
            }
        }
    }
}
