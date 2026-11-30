package se.bossman.bossman_connect

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

internal fun ByteArray.toHex(): String = joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }

internal fun ByteArray.toAddress(): String = joinToString(":") { "%02X".format(it.toInt() and 0xFF) }

internal fun parseAddress(s: String?): ByteArray? {
    val parts = s?.split(':') ?: return null
    if (parts.size != 6) return null
    return try { ByteArray(6) { parts[it].toInt(16).toByte() } } catch (_: NumberFormatException) { null }
}

/**
 * Boses kontrollprotokoll (RFCOMM via SPP), avläst ur en btsnoop-logg av Bose Connect (2026-11-26):
 *   ramar = [block] [funktion] [operation] [längd] [payload]
 *   operation: 01 GET, 05 START, 03 STATUS, 07 RESULT, 06 PROCESSING, 04 ERROR
 * Högtalaren säger ingenting förrän telefonen skickar något.
 *
 * Observerat:
 *   00 01  firmware            → 00 01 03 05 "1.0.4"
 *   02 02  batteri             → 02 02 03 01 <procent>   (0x50 = 80 %, stämde med HFP-nivån)
 *   02 05  laddare             → 02 05 03 01 00 kom spontant när laddaren drogs ur (2026-11-29); 01 = laddar (antaget)
 *   05 01  ljudkälla           → 05 01 03 09 00 02 01 <telefon>   (ERROR 05 01 04 01 06 en stund efter länk)
 *   04 04  parade enheter      → 04 04 03 <n> <bitmask anslutna> <adr>…
 *   04 05  info om en enhet    → 04 05 03 <n> <adr> <3 byte> <namn>
 *   04 01  party link          → 04 01 05 0D 90 <partner> <telefon>; klar när 04 01 06 07 <partner> 01 kommer
 *   04 02  unlink/koppla bort  → 04 02 05 06 <adr>   (partner eller annan ansluten enhet)
 *   05 06  låtinfo             → 05 06 03 <n> <00 titel | 01 artist | 02 album?> <text>
 *   01 03  voice prompts       → 01 03 03 05 <b> 00 04 CF DE (b & 0x20 = på); sätts med 01 03 02 01 <b>
 */
object BoseProtocol {
    val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

    /** Kanalen Bose Connect använde båda gångerna. Ninja har två SPP-poster, så UUID kan ge fel kanal. */
    const val BOSE_CHANNEL = 8

    const val OP_GET = 0x01
    const val OP_STATUS = 0x03
    const val OP_ERROR = 0x04
    const val OP_START = 0x05
    const val OP_PROCESSING = 0x06
    const val OP_RESULT = 0x07

    /** Party mode-flaggan Bose Connect skickade vid länkning. */
    const val PARTY_MODE = 0x90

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
            (op == BoseProtocol.OP_STATUS || op == BoseProtocol.OP_RESULT || op == BoseProtocol.OP_ERROR)

    override fun toString() =
        byteArrayOf(block.toByte(), func.toByte(), op.toByte(), payload.size.toByte()).toHex() +
            (if (payload.isEmpty()) "" else " " + payload.toHex())
}

/** Läser Bose-ramar ur strömmen; tål att flera ramar kommer i samma paket. */
internal class FrameReader(private val input: InputStream, private val log: (String) -> Unit) {
    private var buf = ByteArray(0)

    /** Får varje inläst ram (t.ex. låtinfo som högtalaren skickar på eget initiativ). */
    var onFrame: ((Frame) -> Unit)? = null

    /** Senaste anslutningssteg per enhet (04 01 06 07 <adr> <steg>), även om ramen lästes av ett annat anrop. */
    val deviceSteps = mutableMapOf<String, Int>()

    /** Väntar på en ram som matchar [match]; loggar allt som kommer. null vid timeout. */
    fun await(millis: Long, match: (Frame) -> Boolean): Frame? {
        val end = System.currentTimeMillis() + millis
        while (true) {
            while (true) {
                val f = next() ?: break
                log("← $f")
                if (f.block == 0x04 && f.func == 0x01 && f.op == BoseProtocol.OP_PROCESSING && f.payload.size >= 7) {
                    deviceSteps[f.payload.copyOfRange(0, 6).toAddress()] = f.payload[6].toInt() and 0xFF
                }
                try { onFrame?.invoke(f) } catch (_: Exception) {}
                if (match(f)) return f
            }
            val n = input.available()
            if (n > 0) {
                val chunk = ByteArray(minOf(n, 1024))
                val r = input.read(chunk)
                if (r < 0) throw IOException("speaker closed the connection")
                if (r > 0) buf += chunk.copyOf(r)
            } else {
                if (System.currentTimeMillis() >= end) return null
                Thread.sleep(30)
            }
        }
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
 * [speaker] = Bose-högtalare. Fälttest 2026-11-28: i 04 05-svaret är byten efter adressen C4/C5 för
 * Ninja och Lantern (0x80 satt, följt av 40 11 + en byte till) men 00/02/03 för telefoner (följt av 02 03).
 * Utan filtret valde appen fruns telefon som partner och skickade party-kommandot till den.
 */
/**
 * Låtinfo som högtalaren skickar själv (fälttest 2026-11-28, fyra låtar):
 *   05 06 07 00                 början
 *   05 06 03 <len> 00 <text>    titel
 *   05 06 03 <len> 01 <text>    artist
 *   05 06 03 <len> 02 <text>    album (högtalaren kapar långa namn)
 *   05 06 06 00                 slut
 */
class NowPlaying {
    private val parts = arrayOfNulls<String>(3)

    /** Matar in en ram; returnerar (titel, artist, album) när en hel låt kommit, annars null. */
    fun feed(f: Frame): Triple<String, String, String>? {
        if (f.block != 0x05 || f.func != 0x06) return null
        when (f.op) {
            BoseProtocol.OP_RESULT -> parts.fill(null)
            BoseProtocol.OP_STATUS -> if (f.payload.isNotEmpty()) {
                val i = f.payload[0].toInt() and 0xFF
                if (i in 0..2) parts[i] = String(f.payload, 1, f.payload.size - 1, Charsets.UTF_8)
            }
            BoseProtocol.OP_PROCESSING -> {
                val title = parts[0] ?: return null
                return Triple(title, parts[1] ?: "", parts[2] ?: "")
            }
        }
        return null
    }
}

class PairedDevice(val address: ByteArray, val name: String, val connected: Boolean, val speaker: Boolean)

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
) : AutoCloseable {
    private val out: OutputStream = socket.outputStream

    val isOpen: Boolean get() = socket.isConnected

    private fun send(vararg bytes: Int) {
        val b = ByteArray(bytes.size) { bytes[it].toByte() }
        log("→ ${b.toHex()}")
        out.write(b)
        out.flush()
    }

    private fun ByteArray.ints() = map { it.toInt() and 0xFF }.toIntArray()

    /** Läser in det högtalaren skickat på eget initiativ (loggas). */
    fun pump() { reader.await(0) { false } }

    /** Lyssnar på alla inlästa ramar. */
    fun listen(cb: (Frame) -> Unit) { reader.onFrame = cb }

    /** Batteri i procent, eller null om högtalaren inte svarar. */
    fun battery(): Int? {
        send(0x02, 0x02, BoseProtocol.OP_GET, 0x00)
        val f = reader.await(2500) { it.isReply(0x02, 0x02) } ?: return null
        if (f.op != BoseProtocol.OP_STATUS || f.payload.isEmpty()) return null
        return (f.payload[0].toInt() and 0xFF).takeIf { it in 0..100 }
    }

    /** Telefonens adress enligt högtalaren; null om den är upptagen. */
    fun phone(): ByteArray? {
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
            send(0x04, 0x05, BoseProtocol.OP_GET, 0x06, *addr.ints())
            val info = reader.await(3000) {
                it.isReply(0x04, 0x05) && it.payload.size >= 6 && it.payload.copyOfRange(0, 6).contentEquals(addr)
            }
            val ok = info != null && info.op == BoseProtocol.OP_STATUS && info.payload.size > 9
            val speaker = ok && (info!!.payload[6].toInt() and 0x80) != 0
            // Bose-poster har en byte mer före namnet än telefonposter (annars blir namnet "\u0003Ninja").
            val nameStart = if (speaker) 10 else 9
            val name = if (ok && info!!.payload.size > nameStart)
                String(info.payload, nameStart, info.payload.size - nameStart, Charsets.UTF_8) else addr.toAddress()
            result += PairedDevice(addr, name, (mask shr index) and 1 == 1, speaker)
            index++
            i += 6
        }
        return result
    }

    /**
     * Party link med [partner]. Väntar tills högtalaren bekräftar att partnern anslutit.
     * [aborted] läses var 250:e ms. Avbryts efter länkkommandot skickas 04 02 <partner> (samma som unlink),
     * så att högtalaren slutar försöka. EJ fälttestat att 04 02 stoppar ett pågående länkförsök.
     */
    fun party(partner: ByteArray, phone: ByteArray, aborted: () -> Boolean = { false }): Boolean {
        send(0x04, 0x01, BoseProtocol.OP_START, 0x0D, BoseProtocol.PARTY_MODE, *partner.ints(), *phone.ints())
        val res = awaitUnlessAborted(15000, aborted) { it.isReply(0x04, 0x01) }
        if (aborted()) return abortLink(partner)
        if (res == null) { log("No answer to the link command."); return false }
        if (res.op == BoseProtocol.OP_ERROR) { log("Speaker refused the link command."); return false }
        // 2–6 s efter RESULT i Bose Connects logg.
        log("Waiting for the partner speaker to connect …")
        val ok = awaitUnlessAborted(25000, aborted) {
            it.block == 0x04 && it.func == 0x01 && it.op == BoseProtocol.OP_PROCESSING && it.payload.size >= 7 &&
                it.payload.copyOfRange(0, 6).contentEquals(partner) && it.payload[6].toInt() == 0x01
        }
        if (ok == null && aborted()) return abortLink(partner)
        log(if (ok != null) "Partner connected." else "Partner never confirmed the connection.")
        return ok != null
    }

    private fun awaitUnlessAborted(millis: Long, aborted: () -> Boolean, match: (Frame) -> Boolean): Frame? {
        val end = System.currentTimeMillis() + millis
        while (System.currentTimeMillis() < end) {
            reader.await(250, match)?.let { return it }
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
     */
    fun disconnectDevice(address: ByteArray): Boolean {
        send(0x04, 0x02, BoseProtocol.OP_START, 0x06, *address.ints())
        val res = reader.await(8000) { it.isReply(0x04, 0x02) }
        if (res == null) { log("No answer to the disconnect command."); return false }
        if (res.op == BoseProtocol.OP_ERROR) { log("Speaker refused the disconnect command."); return false }
        reader.await(5000) {
            it.block == 0x04 && it.func == 0x02 && it.op == BoseProtocol.OP_PROCESSING && it.payload.size >= 6 &&
                it.payload.copyOfRange(0, 6).contentEquals(address)
        }
        reader.await(1000) { false }
        return true
    }

    /**
     * Väntar på att högtalaren SJÄLV ansluter [device]: 04 01 06 07 <adr> <steg>, där steg 01 → 05 → 07
     * (07 = klart). Fälttest 2026-11-29: när värden försvann tog Lantern telefonen inom 5 s.
     * Returnerar senaste steget som kom, null = inget alls.
     */
    /** Senaste kända anslutningssteg för [device] (01/05/07), null = inget sett på den här kanalen. */
    fun deviceStep(device: ByteArray): Int? = reader.deviceSteps[device.toAddress()]

    fun awaitDeviceStep(device: ByteArray, step: Int, millis: Long): Int? {
        val key = device.toAddress()
        if ((reader.deviceSteps[key] ?: -1) < step) {
            reader.await(millis) { (reader.deviceSteps[key] ?: -1) >= step }
        }
        return reader.deviceSteps[key]
    }

    /**
     * Voice prompts (br4 2026-11-30): läsning 01 03 03 05 <b> 00 04 CF DE, där b & 0x20 = på och 0x80 = ej
     * party. Bose Connect satte med 01 03 02 01 <b> (21 = på, 01 = av), utan 0x80. Party-länken slår själv
     * PÅ 0x20 (81 → 21) trots att prompts var avstängda. null = inget svar.
     */
    fun voicePrompts(): Int? {
        send(0x01, 0x03, BoseProtocol.OP_GET, 0x00)
        val f = reader.await(2500) { it.isReply(0x01, 0x03) } ?: return null
        if (f.op != BoseProtocol.OP_STATUS || f.payload.isEmpty()) return null
        return f.payload[0].toInt() and 0xFF
    }

    /**
     * Sätter voice prompts på/av och behåller övriga bitar (troligen språk) ur [current] = senaste läsning.
     * true = högtalaren bekräftade.
     */
    fun setVoicePrompts(on: Boolean, current: Int): Boolean {
        val b = (current and 0x1F) or (if (on) 0x20 else 0)
        send(0x01, 0x03, 0x02, 0x01, b)
        val f = reader.await(2500) { it.isReply(0x01, 0x03) } ?: return false.also { log("No answer to the voice prompt setting.") }
        if (f.op == BoseProtocol.OP_ERROR || f.payload.isEmpty()) return false.also { log("Speaker refused the voice prompt setting.") }
        return (f.payload[0].toInt() and 0x20 != 0) == on
    }

    fun sendRaw(cmd: ByteArray) {
        log("→ ${cmd.toHex()}")
        out.write(cmd)
        out.flush()
        reader.await(900) { false }
    }

    override fun close() { try { socket.close() } catch (_: IOException) {} }

    companion object {
        /**
         * Öppnar en kanal och kontrollerar att det är Boses kontrollkanal: frågar efter firmware
         * (00 01 01 00) och kräver svaret 00 01 03 …. null = ingen Bose-kanal (t.ex. Jabra).
         */
        @SuppressLint("MissingPermission")
        fun open(device: BluetoothDevice, log: (String) -> Unit): BoseSession? {
            val ways = listOf<Pair<String, () -> BluetoothSocket>>(
                "SPP" to { device.createRfcommSocketToServiceRecord(BoseProtocol.SPP_UUID) },
                "channel ${BoseProtocol.BOSE_CHANNEL}" to {
                    device.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
                        .invoke(device, BoseProtocol.BOSE_CHANNEL) as BluetoothSocket
                },
            )
            for ((name, make) in ways) {
                var socket: BluetoothSocket? = null
                try {
                    log("Connecting via $name …")
                    socket = make()
                    socket.connect()
                    val reader = FrameReader(socket.inputStream, log)
                    val b = byteArrayOf(0x00, 0x01, BoseProtocol.OP_GET.toByte(), 0x00)
                    log("→ ${b.toHex()}")
                    socket.outputStream.write(b)
                    socket.outputStream.flush()
                    val fw = reader.await(2000) { it.block == 0x00 && it.func == 0x01 }
                    if (fw != null && fw.op == BoseProtocol.OP_STATUS) {
                        val version = String(fw.payload, Charsets.US_ASCII)
                        log("Bose control channel OK (firmware $version)")
                        return BoseSession(socket, reader, log, version)
                    }
                    log("  not the Bose control channel")
                    socket.close()
                } catch (e: Exception) {
                    log("  didn't work: ${e.message ?: e.javaClass.simpleName}")
                    try { socket?.close() } catch (_: IOException) {}
                }
            }
            return null
        }
    }
}
