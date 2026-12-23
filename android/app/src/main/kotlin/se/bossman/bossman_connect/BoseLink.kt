package se.bossman.bossman_connect

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

internal fun ByteArray.toHex(): String = joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }

internal fun ByteArray.toAddress(): String = joinToString(":") { "%02X".format(it.toInt() and 0xFF) }

internal fun parseAddress(s: String?): ByteArray? {
    val parts = s?.split(':') ?: return null
    if (parts.size != 6) return null
    return try { ByteArray(6) { parts[it].toInt(16).toByte() } } catch (_: NumberFormatException) { null }
}

/**
 * Boses kontrollprotokoll (RFCOMM via SPP), avläst ur btsnoop-loggar av Bose Connect (br3 2026-11-27, br4 2026-11-30):
 *   ramar = [block] [funktion] [operation] [längd] [payload]
 *   operation: 01 GET, 02 SET, 05 START, 03 STATUS, 07 PROCESSING (kvitto direkt), 06 RESULT (klart), 04 ERROR
 *   (namnen enligt Bose egen app; före 2026-12-03 hade koden 06/07 omvänt, samma bytes)
 *   ERROR-payload börjar med en felkod, se [BoseProtocol.errorName].
 * Högtalaren säger ingenting förrän telefonen skickar något.
 *
 * Från andras avlyssning av närbesläktade modeller (EJ provat på Revolve+, används inte av appen än):
 *   01 04 02 01 <min>   auto-avstängning
 *   (Provade och fungerar: 05 05 02 01 <nivå> sätt volym 2026-12-03; 04 0b 02 01 <01 party | 02 stereo> 2026-12-05,
 *   [BoseSession.setAudioMode]; 04 01 05 07 00 <adr> anslut en parad källa 2026-12-06, [BoseSession.connectSource];
 *   05 03 05 01 01 play 2026-12-06)
 *
 * Observerat:
 *   00 01  protokollversion?   → 00 01 03 05 "1.0.4" på båda högtalarna
 *   00 05  firmware            → 00 05 03 05 "3.1.1" (Ninja, br3/br4)   (00 07 = serienummer, 00 03 = 40 11 03 modell/färg)
 *   01 01  START = hämta allt i block 01 (01 02 namn "00 Ninja", 01 03, 01 04 = 05 okänt)
 *   01 03  läge: 81 = ingen party + voice prompts av, A1 = ingen party + på, 21 = PARTY (oavsett prompts).
 *          SET 01 03 02 01 <b utan 0x80> (br4: 21 på, 01 av). Appen stänger av dem bara utanför party
 *          (0x80 satt, [BoseSession.quietPrompts]): under party betyder 0x20 inte "på" (br4), och Bose Connect
 *          skriver den aldrig då. Undantag: DISCONNECT ALL skriver 01 före unlink (test, party rivs ändå).
 *   02 02  batteri             → 02 02 03 01 <procent>
 *   02 05  laddare             → 02 05 03 01 00 (GET 02 05 01 00 fungerar; kommer också själv). 01 = laddar (ej sett).
 *   05 01  aktiv ljudkälla     → 05 01 03 09 00 02 01 <adr>. OBS: kan vara en ANNAN telefon som spelat senast.
 *   05 02  START = hämta allt i block 05 (05 03, 05 04, 05 05 volym, 05 06 07)
 *   05 03  uppspelning: START 05 03 05 01 01 = play (paus → spelar, br3)
 *   05 04  spelläge            → 05 04 03 03 <00 stopp | 01 spelar | 02 paus> <position i s, 16 bit>
 *   05 05  volym               → 05 05 03 02 <max 64> <nivå>
 *   05 06  låtinfo; START 05 06 05 00 = skicka aktuell låt (05 06 04 01 0C = inget spelas)
 *   04 04  parade enheter      → 04 04 03 <n> <bitmask anslutna> <adr>…
 *   04 05  info om en enhet    → 04 05 03 <n> <adr> <3–4 byte> <namn>
 *   04 01  party link          → 04 01 05 0D 90 <partner> <telefon>; klar när 04 01 06 07 <partner> 01 kommer.
 *          Direkt efter steg 01 byter värden roll till central på telefonlänken (br3/br4, HCI). Misslyckas
 *          bytet dör hela telefonlänken efter 5 s — det är "connection lost". Android spärrar bytet medan
 *          ljud strömmar, så musiken pausas före länkning (MainActivity.pauseMusic).
 *   04 02  unlink/koppla bort  → 04 02 05 06 <adr>; högtalaren bekräftar med 04 02 06 06 <adr>
 */
object BoseProtocol {
    val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

    /** Kanalen Bose Connect använde varje gång (dlci 16). Ninja har två SPP-poster, så UUID kan ge fel kanal. */
    const val BOSE_CHANNEL = 8

    const val OP_GET = 0x01
    const val OP_STATUS = 0x03
    const val OP_ERROR = 0x04
    const val OP_START = 0x05
    const val OP_RESULT = 0x06
    const val OP_PROCESSING = 0x07

    /** Party mode-flaggan Bose Connect skickade vid länkning. */
    const val PARTY_MODE = 0x90

    /** Felkoden först i en ERROR-ram, enligt Bose egen app (stämmer med det vi sett: 0B, 0D, 04). */
    fun errorName(code: Int): String = when (code) {
        0x01 -> "wrong length"
        0x03 -> "block not supported"
        0x04 -> "function not supported"
        0x05 -> "operation not supported"
        0x06 -> "invalid data"
        0x07 -> "no data available"
        0x08 -> "runtime error"
        0x09 -> "timeout"
        0x0A -> "invalid state"
        0x0B -> "device not found"
        0x0C -> "busy"
        0x0D -> "the other device didn't answer"
        0x0E -> "no connection key"
        else -> "error 0x%02X".format(code)
    }

    /** En rad per kommando. Allt efter '#' är kommentar. Mellanslag/kolon/komma ignoreras. */
    fun parseCommands(text: String): List<ByteArray> =
        text.lines()
            .map { it.substringBefore('#').replace(Regex("[\\s:,]"), "") }
            .filter { it.isNotEmpty() }
            .map { hex ->
                require(hex.matches(Regex("[0-9A-Fa-f]+"))) { "Invalid characters in command: $hex" }
                require(hex.length % 2 == 0) { "Odd number of hex digits in command: $hex" }
                ByteArray(hex.length / 2) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
            }
}

/**
 * Högtalaren svarade inte i tid — anslutningen är INTE bruten. Får aldrig stänga sessionen:
 * det kopplade bort party-partnern (fälttest 2026-11-26, Ninja svarade inte på 04 04 direkt efter länk).
 */
class NoAnswer(what: String) : Exception("no answer to '$what' (speaker busy?)")

class Frame(val block: Int, val func: Int, val op: Int, val payload: ByteArray) {
    fun isReply(block: Int, func: Int) =
        this.block == block && this.func == func &&
            (op == BoseProtocol.OP_STATUS || op == BoseProtocol.OP_PROCESSING || op == BoseProtocol.OP_ERROR)

    fun startsWithAddress(addr: ByteArray) = payload.size >= 6 && payload.copyOfRange(0, 6).contentEquals(addr)

    override fun toString() =
        byteArrayOf(block.toByte(), func.toByte(), op.toByte(), payload.size.toByte()).toHex() +
            (if (payload.isEmpty()) "" else " " + payload.toHex()) +
            (if (op == BoseProtocol.OP_ERROR && payload.isNotEmpty()) {
                "  (" + BoseProtocol.errorName(payload[0].toInt() and 0xFF) + ")"
            } else "")
}

/**
 * Läser Bose-ramar ur strömmen; tål att flera ramar kommer i samma paket.
 *
 * En egen tråd läser blockerande (bygge 35). Förr frågade appen input.available(), som svarar 0 både när
 * högtalaren är tyst och när kanalen är död — ett avbrott syntes först vid nästa skrivning (fälttest
 * 2026-12-17: 25 s och 8 s väntan på en redan död kanal). Nu märks slutet direkt och await() kastar IOException.
 */
internal class FrameReader(private val input: InputStream, private val log: (String) -> Unit) {
    private var buf = ByteArray(0)
    private val chunks = LinkedBlockingQueue<ByteArray>()
    @Volatile private var ended: String? = null
    @Volatile private var closing = false

    /** Får varje inläst ram (t.ex. låtinfo som högtalaren skickar på eget initiativ). */
    var onFrame: ((Frame) -> Unit)? = null

    /** Senaste anslutningssteg per enhet (04 01 06 07 <adr> <steg>), även om ramen lästes av ett annat anrop. */
    val deviceSteps = mutableMapOf<String, Int>()

    init {
        Thread({
            val b = ByteArray(1024)
            var why = "speaker closed the connection"
            try {
                while (true) {
                    val r = input.read(b)
                    if (r < 0) break
                    if (r > 0) chunks.put(b.copyOf(r))
                }
            } catch (e: IOException) {
                why = e.message ?: "connection lost"
            }
            ended = why
            // Tidpunkten för avbrottet (saknades i loggarna 2026-12-17). Inte när appen själv stänger.
            if (!closing) log("Control channel ended ($why).")
            chunks.put(END)
        }, "bose-reader").apply { isDaemon = true; start() }
    }

    /** Appen stänger själv: tråden avslutas utan loggrad. */
    fun close() { closing = true }

    /**
     * Väntar på en ram som matchar [match]; loggar allt som kommer utom ramar som matchar [quiet]
     * (batterifrågan varje minut — Niklas 2026-12-01: loggen blev milslång). null vid timeout.
     * IOException när kanalen är slut — först efter att allt som redan kommit har lämnats ut.
     */
    fun await(millis: Long, quiet: ((Frame) -> Boolean)? = null, match: (Frame) -> Boolean): Frame? {
        val end = System.currentTimeMillis() + millis
        while (true) {
            while (true) {
                val f = next() ?: break
                if (quiet?.invoke(f) != true) log("← $f")
                if (f.block == 0x04 && f.func == 0x01 && f.op == BoseProtocol.OP_RESULT && f.payload.size >= 7) {
                    deviceSteps[f.payload.copyOfRange(0, 6).toAddress()] = f.payload[6].toInt() and 0xFF
                }
                // 04 02 06 06 <adr> = enheten bortkopplad: ett gammalt steg 07 får inte längre räknas som anslutet.
                if (f.block == 0x04 && f.func == 0x02 && f.op == BoseProtocol.OP_RESULT && f.payload.size >= 6) {
                    deviceSteps.remove(f.payload.copyOfRange(0, 6).toAddress())
                }
                try { onFrame?.invoke(f) } catch (_: Exception) {}
                if (match(f)) return f
            }
            val left = end - System.currentTimeMillis()
            val chunk = (if (left > 0) chunks.poll(left, TimeUnit.MILLISECONDS) else chunks.poll()) ?: return null
            if (chunk === END) {
                chunks.put(END) // nästa await ska också se slutet
                throw IOException(ended ?: "connection lost")
            }
            buf += chunk
        }
    }

    private companion object {
        val END = ByteArray(0)
    }

    private fun next(): Frame? {
        if (buf.size < 4) return null
        val len = buf[3].toInt() and 0xFF
        if (buf.size < 4 + len) return null
        val f = Frame(buf[0].toInt() and 0xFF, buf[1].toInt() and 0xFF, buf[2].toInt() and 0xFF, buf.copyOfRange(4, 4 + len))
        buf = buf.copyOfRange(4 + len, buf.size)
        return f
    }
}

/**
 * Låtinfo som högtalaren skickar själv (fälttest 2026-11-28, fyra låtar):
 *   05 06 07 00                 början
 *   05 06 03 <len> 00 <text>    titel
 *   05 06 03 <len> 01 <text>    artist
 *   05 06 03 <len> 02 <text>    album (högtalaren kapar långa namn)
 *   05 06 06 00                 slut
 * Utan låt skickar högtalaren titeln "Not Provided" (br3) — den blir tom titel.
 */
class NowPlaying {
    private val parts = arrayOfNulls<String>(3)

    /** Matar in en ram; returnerar (titel, artist, album) när en hel låt kommit, annars null. */
    fun feed(f: Frame): Triple<String, String, String>? {
        if (f.block != 0x05 || f.func != 0x06) return null
        when (f.op) {
            BoseProtocol.OP_PROCESSING -> parts.fill(null)
            BoseProtocol.OP_STATUS -> if (f.payload.isNotEmpty()) {
                val i = f.payload[0].toInt() and 0xFF
                if (i in 0..2) parts[i] = String(f.payload, 1, f.payload.size - 1, Charsets.UTF_8)
            }
            BoseProtocol.OP_RESULT -> {
                val title = parts[0] ?: return null
                if (title == "Not Provided") return Triple("", "", "")
                return Triple(title, parts[1] ?: "", parts[2] ?: "")
            }
        }
        return null
    }
}

/**
 * En post i högtalarens lista. [known] = 04 05-svaret kom, så [speaker] och [name] är säkra.
 * [speaker] = Bose-högtalare: i 04 05-svaret är byten efter adressen C4/C5 för Ninja och Lantern (0x80 satt,
 * följt av 40 11 + en byte till) men 00/02/03 för telefoner (fälttest 2026-11-28). Okänd typ får ALDRIG
 * behandlas som telefon och kastas ut — det kan vara partnern i en pågående party.
 */
class PairedDevice(val address: ByteArray, val name: String, val connected: Boolean, val speaker: Boolean, val known: Boolean)

/**
 * En öppen kontrollkanal mot en Bose-högtalare. Hålls öppen så länge appen vill (Bose Connect
 * gjorde likadant) — att stänga för tidigt avbröt party-länken ("connection lost", 2026-11-26).
 * Alla anrop görs från EN bakgrundstråd (MainActivity:s executor).
 */
class BoseSession internal constructor(
    private val socket: BluetoothSocket,
    private val reader: FrameReader,
    private val log: (String) -> Unit,
    val firmware: String,
    /** "spp" eller "ch8" — vägen som fungerade, så att nästa öppning provar den först. */
    val route: String,
) : AutoCloseable {
    private val out: OutputStream = socket.outputStream

    /** Namn och typ per adress (04 05) — ändras inte under en session, så frågas bara en gång. */
    private val infoCache = mutableMapOf<String, Pair<String, Boolean>>()

    val isOpen: Boolean get() = socket.isConnected

    /**
     * När appen senast skickade något. Högtalaren stänger kanalen efter 20 min utan kommandon (natten 2026-12-06:
     * Lantern bröt exakt 20 min efter senaste kommandot, fyra gånger i rad) → MainActivity skickar en tyst
     * batterifråga när det gått för länge.
     */
    @Volatile var lastSent = System.currentTimeMillis()
        private set

    private fun send(vararg bytes: Int) = send(false, *bytes)

    private fun send(quiet: Boolean, vararg bytes: Int) {
        val b = ByteArray(bytes.size) { bytes[it].toByte() }
        if (!quiet) log("→ ${b.toHex()}")
        out.write(b)
        out.flush()
        lastSent = System.currentTimeMillis()
    }

    private fun ByteArray.ints() = map { it.toInt() and 0xFF }.toIntArray()

    /** Läser in det högtalaren skickat på eget initiativ (loggas). */
    fun pump() { reader.await(0) { false } }

    /** Väntar [millis] utan att skicka något; det högtalaren säger under tiden läses in och loggas. */
    fun settle(millis: Long) { reader.await(millis) { false } }

    /** Lyssnar på alla inlästa ramar. */
    fun listen(cb: (Frame) -> Unit) { reader.onFrame = cb }

    /**
     * Batteri i procent, eller null om högtalaren inte svarar. [quiet] = minutfrågan: varken frågan eller
     * ett vanligt svar loggas (andra ramar som kommer samtidigt loggas som vanligt).
     */
    fun battery(quiet: Boolean = false): Int? {
        send(quiet, 0x02, 0x02, BoseProtocol.OP_GET, 0x00)
        val hush: ((Frame) -> Boolean)? = if (quiet) { f -> f.isReply(0x02, 0x02) && f.op == BoseProtocol.OP_STATUS } else null
        val f = reader.await(2500, hush) { it.isReply(0x02, 0x02) } ?: return null
        if (f.op != BoseProtocol.OP_STATUS || f.payload.isEmpty()) return null
        return (f.payload[0].toInt() and 0xFF).takeIf { it in 0..100 }
    }

    /** Laddaren i (true) / ur (false), null = inget svar. Svaret går också till lyssnaren. */
    fun charger(): Boolean? {
        send(0x02, 0x05, BoseProtocol.OP_GET, 0x00)
        val f = reader.await(2000) { it.isReply(0x02, 0x05) } ?: return null
        if (f.op != BoseProtocol.OP_STATUS || f.payload.isEmpty()) return null
        return f.payload[0].toInt() != 0
    }

    /**
     * Som Bose Connect vid varje anslutning: 05 02 05 00 (volym, spelläge) och 05 06 05 00 (aktuell låt).
     * Svaren går till lyssnaren, så volym och låt syns direkt i stället för först vid nästa ändring.
     */
    fun requestPlayback() {
        send(0x05, 0x02, BoseProtocol.OP_START, 0x00)
        reader.await(1500) { it.block == 0x05 && it.func == 0x02 && (it.op == BoseProtocol.OP_RESULT || it.op == BoseProtocol.OP_ERROR) }
        send(0x05, 0x06, BoseProtocol.OP_START, 0x00)
        reader.await(1500) { it.block == 0x05 && it.func == 0x06 && (it.op == BoseProtocol.OP_RESULT || it.op == BoseProtocol.OP_ERROR) }
    }

    /** Läget 01 03 (81 / A1 / 21 …), null = inget svar eller fel. */
    fun promptState(): Int? {
        send(0x01, 0x03, BoseProtocol.OP_GET, 0x00)
        val f = reader.await(2000) { it.isReply(0x01, 0x03) } ?: return null
        if (f.op != BoseProtocol.OP_STATUS || f.payload.isEmpty()) return null
        return f.payload[0].toInt() and 0xFF
    }

    /** SET 01 03 02 01 <b>. true = högtalaren svarade utan fel. */
    fun setPrompts(value: Int): Boolean {
        send(0x01, 0x03, 0x02, 0x01, value)
        val f = reader.await(2000) { it.isReply(0x01, 0x03) }
        if (f == null) { log("No answer to the voice prompt setting."); return false }
        if (f.op == BoseProtocol.OP_ERROR) { log("Speaker refused the voice prompt setting."); return false }
        return true
    }

    /**
     * Stänger av röstmeddelandena om de är på (Niklas 2026-12-05: "högtalarna varnar för allt"). Rör dem bara
     * utanför party (0x80 satt) — skrivningen mitt i party var huvudmisstänkt för tappen 2026-11-30.
     * Övriga bitar behålls (de låga är troligen språk).
     */
    fun quietPrompts() {
        val b = promptState() ?: return log("Voice prompts: no answer – leaving them as they are.")
        when {
            (b and 0x80) == 0 -> log("Voice prompts: party mode – leaving them alone.")
            (b and 0x20) == 0 -> log("Voice prompts are off.")
            else -> {
                log("Voice prompts are on – turning them off …")
                if (setPrompts(b and 0x5F)) log("Voice prompts off.")
            }
        }
    }

    /** Aktiv ljudkälla enligt högtalaren (05 01) — kan vara en annan telefon. null om den inte svarar eller svarar med fel. */
    fun audioSource(): ByteArray? {
        send(0x05, 0x01, BoseProtocol.OP_GET, 0x00)
        val f = reader.await(2500) { it.isReply(0x05, 0x01) } ?: return null
        if (f.op != BoseProtocol.OP_STATUS || f.payload.size < 9) return null
        return f.payload.copyOfRange(3, 9)
    }

    /** Högtalarens parade enheter med namn och om de är anslutna just nu. */
    fun paired(): List<PairedDevice> {
        send(0x04, 0x04, BoseProtocol.OP_GET, 0x00)
        val list = reader.await(3000) { it.isReply(0x04, 0x04) } ?: throw NoAnswer("paired devices")
        if (list.op != BoseProtocol.OP_STATUS || list.payload.isEmpty()) throw NoAnswer("paired devices: $list")
        val mask = list.payload[0].toInt() and 0xFF
        val result = mutableListOf<PairedDevice>()
        var index = 0
        var i = 1
        while (i + 6 <= list.payload.size) {
            val addr = list.payload.copyOfRange(i, i + 6)
            val key = addr.toAddress()
            val info = infoCache[key] ?: info(addr)?.also { infoCache[key] = it }
            result += PairedDevice(
                addr, info?.first ?: key, (mask shr index) and 1 == 1, info?.second ?: false, info != null,
            )
            index++
            i += 6
        }
        return result
    }

    /** (namn, är Bose-högtalare) ur 04 05, null om högtalaren inte svarade. */
    private fun info(addr: ByteArray): Pair<String, Boolean>? {
        send(0x04, 0x05, BoseProtocol.OP_GET, 0x06, *addr.ints())
        val f = reader.await(3000) { it.isReply(0x04, 0x05) && it.startsWithAddress(addr) } ?: return null
        if (f.op != BoseProtocol.OP_STATUS || f.payload.size <= 9) return null
        val speaker = (f.payload[6].toInt() and 0x80) != 0
        // Bose-poster har en byte mer före namnet än telefonposter (annars blir namnet "\u0003Ninja").
        val nameStart = if (speaker) 10 else 9
        if (f.payload.size <= nameStart) return null
        return String(f.payload, nameStart, f.payload.size - nameStart, Charsets.UTF_8) to speaker
    }

    /**
     * Party link med [partner]. Väntar tills högtalaren bekräftar att partnern anslutit.
     * [aborted] läses var 250:e ms. Avbryts efter länkkommandot skickas 04 02 <partner> (samma som unlink),
     * så att högtalaren slutar försöka.
     */
    fun party(partner: ByteArray, phone: ByteArray, aborted: () -> Boolean = { false }): Boolean {
        // Ett steg 05/07 från en tidigare länk får inte räknas som att partnerns ljud är uppe nu.
        reader.deviceSteps.remove(partner.toAddress())
        send(0x04, 0x01, BoseProtocol.OP_START, 0x0D, BoseProtocol.PARTY_MODE, *partner.ints(), *phone.ints())
        val res = awaitUnlessAborted(15000, aborted) { it.isReply(0x04, 0x01) }
        if (aborted()) return abortLink(partner)
        if (res == null) { log("No answer to the link command."); return false }
        if (res.op == BoseProtocol.OP_ERROR) { log("Speaker refused the link command."); return false }
        // 2–6 s efter RESULT i Bose Connects logg.
        log("Waiting for the partner speaker to connect …")
        // ERROR efter PROCESSING (04 01 04 07 <kod> <partner>) = länken misslyckades. Fälttest 2026-12-05: 0D kom
        // direkt men appen väntade 25 s.
        // Fälttest 2026-12-06 20:41: misslyckat UTAN ERROR-ram — högtalaren skickade 04 02 06 06 <partner> och
        // 01 03 81 (0x80 = inte i party), och appen väntade 18 s i onödan. Båda räknas nu som misslyckat direkt.
        val ok = awaitUnlessAborted(25000, aborted) {
            (it.block == 0x04 && it.func == 0x01 && it.op == BoseProtocol.OP_ERROR) ||
                (it.block == 0x04 && it.func == 0x01 && it.op == BoseProtocol.OP_RESULT && it.payload.size >= 7 &&
                    it.startsWithAddress(partner) && it.payload[6].toInt() == 0x01) ||
                (it.block == 0x04 && it.func == 0x02 && it.op == BoseProtocol.OP_RESULT && it.startsWithAddress(partner)) ||
                (it.block == 0x01 && it.func == 0x03 && it.op == BoseProtocol.OP_STATUS && it.payload.isNotEmpty() &&
                    (it.payload[0].toInt() and 0x80) != 0)
        }
        if (ok == null && aborted()) return abortLink(partner)
        if (ok == null) { log("Partner never confirmed the connection."); return false }
        if (ok.op == BoseProtocol.OP_ERROR) { log("The link failed: $ok"); return false }
        if (ok.block == 0x04 && ok.func == 0x02) { log("The speaker dropped the partner – the link failed."); return false }
        if (ok.block == 0x01) { log("The speaker left party mode – the link failed."); return false }
        log("Partner connected – waiting for its sound …")
        // Steg 05 = partnerns ljud. Fälttest 2026-12-02: när party höll kom 05 inom 0,2–3 s; när Ninja släppte
        // allt 5–10 s senare kom 05 aldrig. Steg 01 räcker alltså inte som "klart".
        val key = partner.toAddress()
        // Ett tapp under väntan på steg 05 räknas (bygge 35: ignorerades förr, och appen kunde säga "klart").
        val dropped = { f: Frame ->
            (f.block == 0x04 && f.func == 0x02 && f.op == BoseProtocol.OP_RESULT && f.startsWithAddress(partner)) ||
                (f.block == 0x01 && f.func == 0x03 && f.op == BoseProtocol.OP_STATUS && f.payload.isNotEmpty() &&
                    (f.payload[0].toInt() and 0x80) != 0)
        }
        var gone = false
        val sound = (reader.deviceSteps[key] ?: -1) >= 0x05 ||
            awaitUnlessAborted(8000, aborted) {
                if (dropped(it)) gone = true
                gone || (reader.deviceSteps[key] ?: -1) >= 0x05
            }?.let { !gone } == true
        if (gone) { log("The partner dropped before its sound started – the link failed."); return false }
        if (sound) { log("Partner's sound is up."); return true }
        if (aborted()) return abortLink(partner)
        // Inget steg 05: fråga listan innan vi river något — är partnern kvar behåller vi den.
        val still = try { paired().any { it.connected && it.address.contentEquals(partner) } } catch (e: NoAnswer) { null }
        return when (still) {
            false -> { log("The partner fell off before its sound started."); false }
            true -> { log("No sound step from the partner, but it is still linked – keeping it."); true }
            null -> { log("No sound step from the partner and the speaker is busy – keeping the link."); true }
        }
    }

    /**
     * Exakt volym: 05 05 02 01 <procent> (provat 2026-12-03 och 2026-12-17). Under party ändras bara värden
     * (Niklas 2026-12-17: hördes bara i ett rum). Returnerar nivån högtalaren bekräftade, null = inget svar/fel.
     */
    fun setVolume(percent: Int): Int? {
        val level = percent.coerceIn(0, 100)
        send(0x05, 0x05, 0x02, 0x01, level)
        val f = reader.await(3000) { it.isReply(0x05, 0x05) } ?: return null.also { log("No answer to the volume command.") }
        if (f.op != BoseProtocol.OP_STATUS || f.payload.size < 2) return null.also { log("Speaker refused the volume command.") }
        val max = f.payload[0].toInt() and 0xFF
        val now = f.payload[1].toInt() and 0xFF
        return if (max > 0) now * 100 / max else null
    }

    /**
     * Ljudläge under party: 04 0B 02 01 <01 party | 02 stereo> (Niklas bekräftade båda 2026-12-05; högtalaren
     * ropar ut läget). true = högtalaren svarade utan fel.
     */
    fun setAudioMode(stereo: Boolean): Boolean {
        send(0x04, 0x0B, 0x02, 0x01, if (stereo) 0x02 else 0x01)
        val f = reader.await(3000) { it.isReply(0x04, 0x0B) }
        if (f == null) { log("No answer to the audio mode command."); return false }
        if (f.op == BoseProtocol.OP_ERROR) { log("Speaker refused the audio mode command."); return false }
        return true
    }

    private fun awaitUnlessAborted(millis: Long, aborted: () -> Boolean, match: (Frame) -> Boolean): Frame? {
        val end = System.currentTimeMillis() + millis
        while (System.currentTimeMillis() < end) {
            reader.await(250, match = match)?.let { return it }
            if (aborted()) return null
        }
        return null
    }

    private fun abortLink(partner: ByteArray): Boolean {
        log("Aborted – telling the speaker to drop the link attempt …")
        unlink(partner)
        return false
    }

    fun unlink(partner: ByteArray): Boolean {
        send(0x04, 0x02, BoseProtocol.OP_START, 0x06, *partner.ints())
        val res = reader.await(8000) { it.isReply(0x04, 0x02) }
        if (res == null) { log("No answer to the unlink command."); return false }
        if (res.op == BoseProtocol.OP_ERROR) { log("Speaker refused the unlink command."); return false }
        reader.await(1500) { false }
        return true
    }

    /**
     * Kopplar bort en annan enhet (t.ex. en telefon) från högtalaren. Samma kommando som unlink (04 02).
     * Fälttest 2026-11-27: Ninja bekräftade bortkopplingen av en telefon med 04 02 06 <adr> 3 s efter RESULT.
     * true = högtalaren bekräftade (04 02 06 06 <adr>). 2026-12-07 22:38 kom bara kvittot (07), aldrig 06 06,
     * och Lantern tog tillbaka telefonen 16 min senare — ett kvitto räknas därför inte som klart.
     */
    fun disconnectDevice(address: ByteArray): Boolean {
        send(0x04, 0x02, BoseProtocol.OP_START, 0x06, *address.ints())
        val res = reader.await(8000) { it.isReply(0x04, 0x02) }
        if (res == null) { log("No answer to the disconnect command."); return false }
        if (res.op == BoseProtocol.OP_ERROR) { log("Speaker refused the disconnect command."); return false }
        val done = reader.await(5000) {
            it.block == 0x04 && it.func == 0x02 && it.op == BoseProtocol.OP_RESULT && it.startsWithAddress(address)
        } != null
        reader.await(1000) { false }
        if (!done) log("The speaker never confirmed the disconnect.")
        return done
    }

    /**
     * Ber högtalaren ansluta en parad källa själv: 04 01 05 07 00 <adr> (provat 2026-12-06 i Raw commands: Ninja
     * svarade 04 01 07 06 <adr> och anslöt S21 med steg 01/05/07 efter 6 s). Returnerar true när steg 07 kommit.
     */
    fun connectSource(device: ByteArray): Boolean {
        reader.deviceSteps.remove(device.toAddress()) // ett gammalt 07 från tidigare på kanalen gäller inte
        send(0x04, 0x01, BoseProtocol.OP_START, 0x07, 0x00, *device.ints())
        val res = reader.await(3000) { it.isReply(0x04, 0x01) }
        if (res == null) { log("No answer to the connect request."); return false }
        if (res.op == BoseProtocol.OP_ERROR) { log("Speaker refused to connect the phone: $res"); return false }
        return (awaitDeviceStep(device, 0x07, 12000) ?: -1) >= 0x07
    }

    /** Senaste kända anslutningssteg för [device] (01/05/07), null = inget sett på den här kanalen. */
    fun deviceStep(device: ByteArray): Int? = reader.deviceSteps[device.toAddress()]

    /**
     * Väntar på att högtalaren SJÄLV ansluter [device]: 04 01 06 07 <adr> <steg>, där steg 01 → 05 → 07
     * (07 = klart). Fälttest 2026-11-29: när värden försvann tog Lantern telefonen inom 5 s.
     * Returnerar senaste steget som kom, null = inget alls.
     */
    fun awaitDeviceStep(device: ByteArray, step: Int, millis: Long): Int? {
        val key = device.toAddress()
        if ((reader.deviceSteps[key] ?: -1) < step) {
            reader.await(millis) { (reader.deviceSteps[key] ?: -1) >= step }
        }
        return reader.deviceSteps[key]
    }

    fun sendRaw(cmd: ByteArray) {
        log("→ ${cmd.toHex()}")
        out.write(cmd)
        out.flush()
        lastSent = System.currentTimeMillis()
        reader.await(900) { false }
    }

    override fun close() {
        reader.close()
        try { socket.close() } catch (_: IOException) {}
    }

    companion object {
        /**
         * Öppnar en kanal och kontrollerar att det är Boses kontrollkanal: frågar efter firmware
         * (00 01 01 00) och kräver svaret 00 01 03 …. null = ingen Bose-kanal (t.ex. Jabra).
         * [preferred] = vägen som fungerade förra gången ("spp"/"ch8") provas först — fel SPP-post kostade 2 s.
         */
        @SuppressLint("MissingPermission")
        fun open(device: BluetoothDevice, log: (String) -> Unit, preferred: String? = null): BoseSession? {
            val spp: Pair<String, () -> BluetoothSocket> = "spp" to { device.createRfcommSocketToServiceRecord(BoseProtocol.SPP_UUID) }
            val ch8: Pair<String, () -> BluetoothSocket> = "ch8" to {
                device.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
                    .invoke(device, BoseProtocol.BOSE_CHANNEL) as BluetoothSocket
            }
            val ways = if (preferred == "ch8") listOf(ch8, spp) else listOf(spp, ch8)
            for ((name, make) in ways) {
                var socket: BluetoothSocket? = null
                var reader: FrameReader? = null
                try {
                    log("Connecting via ${if (name == "spp") "SPP" else "channel ${BoseProtocol.BOSE_CHANNEL}"} …")
                    socket = make()
                    socket.connect()
                    reader = FrameReader(socket.inputStream, log)
                    val b = byteArrayOf(0x00, 0x01, BoseProtocol.OP_GET.toByte(), 0x00)
                    log("→ ${b.toHex()}")
                    socket.outputStream.write(b)
                    socket.outputStream.flush()
                    val fw = reader.await(2000) { it.block == 0x00 && it.func == 0x01 }
                    if (fw != null && fw.op == BoseProtocol.OP_STATUS) {
                        // 00 01 = "1.0.4" på båda högtalarna = troligen protokollversionen. Den riktiga firmwaren
                        // är 00 05 (br3/br4: Ninja "3.1.1"), som Bose Connect frågar efter vid varje anslutning.
                        val protocol = String(fw.payload, Charsets.US_ASCII)
                        val q = byteArrayOf(0x00, 0x05, BoseProtocol.OP_GET.toByte(), 0x00)
                        log("→ ${q.toHex()}")
                        socket.outputStream.write(q)
                        socket.outputStream.flush()
                        val real = reader.await(2000) { it.block == 0x00 && it.func == 0x05 }
                            ?.takeIf { it.op == BoseProtocol.OP_STATUS && it.payload.isNotEmpty() }
                            ?.let { String(it.payload, Charsets.US_ASCII) }
                        log("Bose control channel OK (firmware ${real ?: "?"}, protocol $protocol)")
                        return BoseSession(socket, reader, log, real ?: protocol, name)
                    }
                    log("  not the Bose control channel")
                    reader.close()
                    socket.close()
                } catch (e: Exception) {
                    log("  didn't work: ${e.message ?: e.javaClass.simpleName}")
                    reader?.close()
                    try { socket?.close() } catch (_: IOException) {}
                }
            }
            return null
        }
    }
}
