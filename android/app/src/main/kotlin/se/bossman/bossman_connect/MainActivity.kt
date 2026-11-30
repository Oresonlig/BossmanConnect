package se.bossman.bossman_connect

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel
import java.io.File
import java.util.concurrent.Executors

/** Bryggan mellan Flutter-gränssnittet (lib/main.dart) och Bluetooth (BoseLink.kt). */
class MainActivity : FlutterActivity() {

    private lateinit var channel: MethodChannel
    private var pendingPermission: MethodChannel.Result? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("bossman", Context.MODE_PRIVATE) }

    /** All Bluetooth-I/O på EN tråd, så att sessionen aldrig används från två håll samtidigt. */
    private val io = Executors.newSingleThreadExecutor()
    private var session: BoseSession? = null
    private var sessionAddress: String? = null

    /**
     * Högtalaren skickar låtbyten m.m. själv, men de lästes förr bara vid nästa anrop (batteri var 60:e s).
     * Var 3:e s läses det som väntar (bara läsning, inga kommandon). Hoppar över om förra läsningen inte körts.
     */
    private val pumpQueued = java.util.concurrent.atomic.AtomicBoolean(false)
    private var pumping = false
    private val pumpTick = object : Runnable {
        override fun run() {
            if (session == null) { pumping = false; return }
            if (!pumpQueued.getAndSet(true)) {
                try {
                    io.execute {
                        try {
                            session?.pump()
                        } catch (e: Exception) {
                            closeAfterError(e)
                        } finally {
                            pumpQueued.set(false)
                        }
                    }
                } catch (_: java.util.concurrent.RejectedExecutionException) {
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
    private var a2dp: BluetoothProfile? = null

    /** ABORT under pågående PARTY (Niklas 2026-11-28: dottern tryckte PARTY mot fel enhet och det gick inte att stoppa). */
    @Volatile private var abortParty = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        removeOldUpdateFiles()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(pumpTick)
        batteryReceiver?.let { try { unregisterReceiver(it) } catch (_: Exception) {} }
        audioReceiver?.let { try { unregisterReceiver(it) } catch (_: Exception) {} }
        a2dp?.let { p -> try { adapter()?.closeProfileProxy(BluetoothProfile.A2DP, p) } catch (_: Exception) {} }
        io.execute { session?.close(); session = null }
        io.shutdown()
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

    private fun log(msg: String) {
        mainHandler.post { channel.invokeMethod("log", msg) }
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
                        "voicePrompts" to if (prefs.getBoolean("voicePrompts", false)) "1" else "0",
                    )
                )
                // Sparas alltid; skickas direkt till högtalaren om en session är öppen.
                "setVoicePrompts" -> {
                    val on = call.argument<Boolean>("on") ?: false
                    prefs.edit().putBoolean("voicePrompts", on).apply()
                    io.execute {
                        val s = session
                        val ok = s?.let { applyVoicePrompts(it) }
                        mainHandler.post { result.success(ok) }
                    }
                }
                "saveSettings" -> {
                    val e = prefs.edit()
                    for (key in listOf("primary", "partner", "commands")) {
                        if (call.hasArgument(key)) e.putString(key, call.argument<String>(key))
                    }
                    e.apply()
                    result.success(null)
                }
                "connect" -> connect(call.argument<String>("address") ?: "", result)
                "status" -> onSession(result) { s -> statusOf(s) }
                "battery" -> onSession(result) { s -> s.battery() ?: -1 }
                "party" -> {
                    abortParty = false
                    onSession(result) { s -> party(s, call.argument<String>("partner")) }
                }
                // Körs på huvudtråden (I/O-tråden är upptagen med party): sätter bara flaggan som party() läser.
                "abort" -> {
                    abortParty = true
                    result.success(true)
                }
                "unlink" -> onSession(result) { s -> unlink(s, call.argument<String>("partner")) }
                "swap" -> onSession(result) { s -> swap(s, call.argument<String>("partner")) }
                "sendRaw" -> {
                    val cmds = try {
                        BoseProtocol.parseCommands(call.argument<String>("commands") ?: "")
                    } catch (e: IllegalArgumentException) {
                        result.error("BAD_COMMANDS", e.message, null)
                        return@setMethodCallHandler
                    }
                    onSession(result) { s -> cmds.forEach { s.sendRaw(it) }; true }
                }
                "disconnect" -> io.execute {
                    session?.close(); session = null; sessionAddress = null
                    mainHandler.post { result.success(null) }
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

    private fun listenForAudio() {
        if (audioReceiver != null) return
        val r = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                @Suppress("DEPRECATION")
                val d = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
                val state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)
                if (state != BluetoothProfile.STATE_CONNECTED && state != BluetoothProfile.STATE_DISCONNECTED) return
                channel.invokeMethod(
                    "audio",
                    mapOf("address" to d.address, "connected" to (state == BluetoothProfile.STATE_CONNECTED)),
                )
            }
        }
        try {
            // Systemets broadcast — kräver ingen exported-flagga, men Android 13+ vill ha en uttrycklig.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(r, IntentFilter(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED), Context.RECEIVER_EXPORTED)
            } else {
                registerReceiver(r, IntentFilter(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED))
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

    private fun connect(address: String, result: MethodChannel.Result) {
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
        io.execute {
            session?.close(); session = null; sessionAddress = null
            if (audioConnected(device) != true) tryConnectAudio(device)
            val s = BoseSession.open(device, ::log)
            val status: Map<String, Any?> = if (s == null) {
                // Ingen Bose-kanal (t.ex. Jabra): bara Androids batterinivå.
                mapOf("bose" to false, "battery" to androidBattery(device), "connected" to androidConnected(device))
            } else {
                session = s
                attach(s)
                sessionAddress = address
                try {
                    clearOnConnect(s)
                    applyVoicePrompts(s)
                    statusOf(s)
                } catch (e: NoAnswer) {
                    log(e.message ?: "no answer")
                    mapOf("bose" to true, "firmware" to s.firmware, "battery" to -1, "partners" to emptyList<Any>())
                } catch (e: Exception) {
                    closeAfterError(e); null
                } ?: mapOf("bose" to false)
            }
            mainHandler.post { result.success(status + ("audio" to audioConnected(device))) }
        }
    }

    /** Lyssnar på det högtalaren skickar själv (volym, laddare, låtinfo) och börjar läsa var 3:e s. */
    private fun attach(s: BoseSession) {
        val nowPlaying = NowPlaying()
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
            nowPlaying.feed(f)?.let { (title, artist, album) ->
                mainHandler.post {
                    channel.invokeMethod("nowPlaying", mapOf("title" to title, "artist" to artist, "album" to album))
                }
            }
        }
        startPumping()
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
        session?.close(); session = null; sessionAddress = null
        mainHandler.post { channel.invokeMethod("disconnected", null) }
    }

    private fun statusOf(s: BoseSession): Map<String, Any?> {
        s.pump()
        val phone = s.phone()?.also { prefs.edit().putString("phone", it.toAddress()).apply() }
            ?: parseAddress(prefs.getString("phone", null))
        val paired = s.paired()
        return mapOf(
            "bose" to true,
            "firmware" to s.firmware,
            "battery" to (s.battery() ?: -1),
            "phone" to phone?.toAddress(),
            // Bara Bose-högtalare kan vara party-partner (telefoner står också i listan).
            "partners" to paired
                .filter { it.speaker }
                .filterNot { phone != null && it.address.contentEquals(phone) }
                .map { mapOf("name" to it.name, "address" to it.address.toAddress(), "linked" to it.connected) },
        )
    }

    private fun party(s: BoseSession, partnerAddress: String?): Boolean {
        val partner = parseAddress(partnerAddress) ?: return false.also { log("Pick a partner speaker first.") }
        val phone = s.phone()?.also { prefs.edit().putString("phone", it.toAddress()).apply() }
            ?: parseAddress(prefs.getString("phone", null))?.also { log("Speaker is busy – using the saved phone address") }
            ?: return false.also { log("Speaker is busy and the phone address isn't known yet – try again in a minute.") }
        if (abortParty) return aborted()
        val paired = makeRoom(s, "the speaker", listOf(phone, partner))
        if (abortParty) return aborted()
        val partnerLinked = paired?.any { it.connected && it.address.contentEquals(partner) } == true
        if (!partnerLinked) clearPartner(partner)
        if (abortParty) return aborted()
        // Fälttest 2026-11-30: länk skickad medan värden ännu anslöt telefonens ljud (steg 05, 07 kom 2 s senare)
        // → fel 0B. Vänta tills ljudet är klart.
        val step = s.deviceStep(phone)
        if (step != null && step < 0x07) {
            log("Waiting for your phone's sound to finish connecting …")
            s.awaitDeviceStep(phone, 0x07, 10000)
        }
        if (abortParty) return aborted()
        val ok = s.party(partner, phone) { abortParty }
        // Länken slår själv på voice prompts (br4: 81 → 21) — stäng av igen om användaren vill ha tyst.
        if (ok) {
            try {
                applyVoicePrompts(s)
            } catch (e: Exception) {
                log("Voice prompt check stopped: ${e.message ?: e.javaClass.simpleName}")
            }
        }
        return ok
    }

    /** Sätter högtalarens voice prompts enligt appens val (standard AV). Loggar bara när något ändras. */
    private fun applyVoicePrompts(s: BoseSession): Boolean {
        val want = prefs.getBoolean("voicePrompts", false)
        val now = s.voicePrompts() ?: return false.also { log("Couldn't read the voice prompt setting.") }
        if ((now and 0x20 != 0) == want) return true
        log("Turning voice prompts ${if (want) "on" else "off"} …")
        val ok = s.setVoicePrompts(want, now)
        log(if (ok) "Voice prompts ${if (want) "on" else "off"}." else "Voice prompt setting didn't stick.")
        return ok
    }

    /**
     * Försök starta telefonens ljud (A2DP) mot högtalaren, som Bose Connect gör (br4: telefonen öppnar A2DP
     * före Bose-kanalen). Dolt API (BluetoothA2dp.connect) — Android 13+ kräver troligen systembehörighet,
     * så det kan nekas. Utfallet loggas; OPEN BLUETOOTH finns kvar som reserv.
     */
    private fun tryConnectAudio(device: BluetoothDevice) {
        val proxy = a2dp ?: return log("Audio: Android's audio service isn't ready – skipping auto-connect.")
        try {
            val ok = proxy.javaClass.getMethod("connect", BluetoothDevice::class.java).invoke(proxy, device) as? Boolean
            log(if (ok == true) "Audio: asked Android to connect the speaker's sound …" else "Audio: Android declined to connect the sound.")
            // Bose Connect öppnade sin kanal ca 0,3 s efter ljudet; ge länken en stund att komma upp.
            if (ok == true) Thread.sleep(1500)
        } catch (e: java.lang.reflect.InvocationTargetException) {
            val c = e.targetException
            log("Audio: auto-connect not allowed (${c.javaClass.simpleName}: ${c.message ?: ""}).")
        } catch (e: Exception) {
            log("Audio: auto-connect not available (${e.javaClass.simpleName}).")
        }
    }

    private fun aborted(): Boolean {
        log("Aborted before the link command was sent.")
        return false
    }

    /**
     * Niklas regel 2026-11-27: Bossmans högtalare kastar alltid ut andra anslutningar.
     * Fälttest samma dag: med en annan telefon ansluten till Ninja kom partnern aldrig och Ninja kastade ut
     * kontrollkanalen. Kopplar bort allt anslutet utom [keep]. Returnerar listan (null om högtalaren är upptagen).
     */
    private fun makeRoom(
        s: BoseSession, speaker: String, keep: List<ByteArray>, keepSpeakers: Boolean = false,
    ): List<PairedDevice>? {
        val paired = try {
            s.paired()
        } catch (e: NoAnswer) {
            log("Couldn't check for other devices on $speaker – continuing.")
            return null
        }
        for (d in paired.filter { p ->
            p.connected && !(keepSpeakers && p.speaker) && keep.none { it.contentEquals(p.address) }
        }) {
            log("${d.name} is connected to $speaker – disconnecting it …")
            if (!s.disconnectDevice(d.address)) log("Couldn't disconnect ${d.name} – continuing.")
        }
        return paired
    }

    /**
     * Före party: en kort egen kanal till partnern som kopplar bort andra telefoner där (t.ex. någon som
     * spelar direkt på Lantern), stängs sedan. Bara när partnern INTE redan är länkad — en andra kanal
     * under pågående party kan störa länken. Når vi inte partnern länkar vi ändå.
     */
    /**
     * Vid CONNECT: koppla bort andra enheter från högtalaren. Behåll den här telefonen och alla Bose-högtalare
     * (en pågående party ska inte brytas, oavsett vilken högtalare som är värd). Okänd telefon → rör ingenting.
     */
    private fun clearOnConnect(s: BoseSession) {
        val phone = s.phone()?.also { prefs.edit().putString("phone", it.toAddress()).apply() }
            ?: parseAddress(prefs.getString("phone", null))
            ?: return
        makeRoom(s, "the speaker", listOf(phone), keepSpeakers = true)
    }

    @SuppressLint("MissingPermission")
    private fun clearPartner(partner: ByteArray) {
        val primary = parseAddress(sessionAddress) ?: return
        val device = (try { adapter()?.getRemoteDevice(partner.toAddress()) } catch (_: Exception) { null }) ?: return
        log("Checking the partner speaker for other connections …")
        val p = BoseSession.open(device, ::log)
        if (p == null) { log("Couldn't reach the partner's control channel – linking anyway."); return }
        try {
            // Även telefonen ut (fälttest 2026-11-30: telefonen satt kvar på Ninja som partner → fel 0B/0D och
            // Ninja föll ur direkt efter länk). Partnern ska bara ha värden.
            makeRoom(p, "the partner", listOf(primary))
        } catch (e: Exception) {
            log("Partner check stopped: ${e.message ?: e.javaClass.simpleName} – linking anyway.")
        } finally {
            p.close()
        }
        Thread.sleep(1000)
    }

    private fun unlink(s: BoseSession, partnerAddress: String?): Boolean {
        val partner = parseAddress(partnerAddress) ?: return false.also { log("Pick a partner speaker first.") }
        return s.unlink(partner)
    }

    /**
     * ROKAD (Niklas 2026-11-29: värden bars ut ur rummet, partnern skulle spela vidare). Partnern blir värd:
     * 1) öppna partnerns kanal (når vi den inte ändras ingenting), 2) avsluta party och koppla bort telefonen
     * från gamla värden, 3) byt session till partnern, kasta ut andra telefoner där, 4) vänta på att partnern
     * själv tar telefonen (sågs 2026-11-29: inom 5 s). Ett kommando för att BE den ansluta telefonen är inte
     * fångat än (br4). Returnerar ny status, eller null om inget ändrades.
     */
    @SuppressLint("MissingPermission")
    private fun swap(s: BoseSession, partnerAddress: String?): Map<String, Any?>? {
        val partner = parseAddress(partnerAddress) ?: return null.also { log("Pick a partner speaker first.") }
        val phone = s.phone()?.also { prefs.edit().putString("phone", it.toAddress()).apply() }
            ?: parseAddress(prefs.getString("phone", null))
            ?: return null.also { log("Speaker is busy and the phone address isn't known yet – try again in a minute.") }
        val device = (try { adapter()?.getRemoteDevice(partner.toAddress()) } catch (_: Exception) { null })
            ?: return null.also { log("The partner speaker isn't paired with this phone.") }
        log("Swap: reaching the partner speaker …")
        val p = BoseSession.open(device, ::log)
            ?: return null.also { log("Couldn't reach the partner – nothing changed.") }
        log("Swap: ending the party and releasing your phone from the old host …")
        try {
            s.unlink(partner)
            s.disconnectDevice(phone)
        } catch (e: Exception) {
            log("Old host stopped answering (${e.message ?: e.javaClass.simpleName}) – continuing.")
        }
        s.listen { }
        s.close()
        session = p
        sessionAddress = partner.toAddress()
        attach(p)
        return try {
            makeRoom(p, "the new host", listOf(phone), keepSpeakers = true)
            log("Waiting for the new host to take your phone …")
            val step = p.awaitDeviceStep(phone, 0x07, 20000)
            log(
                when {
                    step == null -> "The new host didn't connect your phone – tap OPEN BLUETOOTH and connect it there."
                    step >= 0x07 -> "Your phone is connected to the new host."
                    else -> "The new host is still connecting your phone (step $step)."
                }
            )
            statusOf(p) + ("audio" to audioConnected(device))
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
    }
}
