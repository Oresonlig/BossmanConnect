import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import 'updater.dart';

void main() => runApp(const BossmanApp());

// ---- Palett (grafisk overhaul 2026-11-26, Niklas ja) ----
const _bgTop = Color(0xFF0E1122);
const _bgBottom = Color(0xFF070810);
const _card = Color(0xFF171B31);
const _cardBorder = Color(0x14FFFFFF);
const _muted = Color(0xFF8A90B0);
const _teal = Color(0xFF3DD9D6);
const _partyA = Color(0xFF7B5CFF);
const _partyB = Color(0xFFE8508F);
const _ok = Color(0xFF4ADE80);
const _warn = Color(0xFFFBBF24);
const _bad = Color(0xFFF87171);

class BossmanApp extends StatelessWidget {
  const BossmanApp({super.key});

  @override
  Widget build(BuildContext context) {
    final scheme = ColorScheme.fromSeed(
      seedColor: _partyA,
      brightness: Brightness.dark,
    ).copyWith(surface: _card, primary: _teal);
    return MaterialApp(
      title: 'BossmanConnect',
      debugShowCheckedModeBanner: false,
      theme: ThemeData(colorScheme: scheme, useMaterial3: true, scaffoldBackgroundColor: _bgBottom),
      home: const HomePage(),
    );
  }
}

class Speaker {
  const Speaker(this.name, this.address, {this.battery = -1, this.connected = false, this.audio});
  final String name;
  final String address;
  final int battery; // Androids nivå, -1 = okänd
  final bool connected;
  final bool? audio; // telefonens ljud (A2DP) går hit; null = okänt

  Speaker copyWith({int? battery, bool? audio}) =>
      Speaker(name, address, battery: battery ?? this.battery, connected: connected, audio: audio ?? this.audio);
  bool get looksBose {
    final n = name.toLowerCase();
    return n.contains('bose') || n.contains('ninja') || n.contains('lantern') || n.contains('soundlink');
  }
}

class Partner {
  const Partner(this.name, this.address, this.linked);
  final String name;
  final String address;
  final bool linked;
}

/// Det CONNECT gav: en Bose-session (party möjligt) eller bara batteri (t.ex. Jabra).
class Connection {
  Connection({
    required this.address,
    required this.bose,
    this.firmware,
    this.battery = -1,
    this.audio,
    this.partners = const [],
  });
  final String address;
  final bool bose;
  final String? firmware;
  int battery;
  bool? audio; // telefonens ljud (A2DP) går till högtalaren; null = okänt
  List<Partner> partners;

  /// Laddar: högtalarens laddarflagga (02 05, kommer själv när laddaren dras ur/sätts i, 2026-11-29) sätter
  /// läget direkt. Reserv: procenten stiger → laddar, sjunker → inte (Niklas 2026-11-28).
  bool charging = false;

  /// Ny avläsning; true om laddningsläget ändrades.
  bool setBattery(int level) {
    if (level < 0) return false;
    final was = charging;
    if (battery >= 0 && level > battery) charging = true;
    if (battery >= 0 && level < battery) charging = false;
    battery = level;
    return charging != was;
  }
}

class HomePage extends StatefulWidget {
  const HomePage({super.key});

  @override
  State<HomePage> createState() => _HomePageState();
}

class _HomePageState extends State<HomePage> with WidgetsBindingObserver {
  /// Kanal till Kotlin-koden i android/app/src/main/kotlin/.../MainActivity.kt
  static const _bose = MethodChannel('bossman/bose');

  // Spelad tid (Niklas 2026-12-01). Högtalaren ger position men aldrig längd (05 04, bara vid ändring);
  // med "Notification access" läses position + längd från spelarappen (MediaListener i MainActivity.kt).
  int? _spkPos; // sekunder enligt högtalaren vid _spkPosAt
  DateTime? _spkPosAt;
  bool _spkPlaying = false;
  Map<String, Object?>? _media; // position/duration i ms från spelarappen, null = okänt
  DateTime? _mediaAt; // när _media lästes
  int _mediaTicks = 0; // sekunder sedan förra frågan räknas via % 5; 0 = fråga vid nästa tick
  bool _mediaAccess = false;
  Timer? _clock;

  final _commands = TextEditingController();
  final _logScroll = ScrollController();
  final List<String> _log = [];
  List<Speaker> _speakers = [];
  String? _selected;
  String? _partner;
  bool _aborting = false;
  String? _nowPlaying; // "titel · artist" från högtalaren (05 06), null = inget känt
  int? _volume; // högtalarens volym i % (05 05), null = inget känt
  Connection? _conn;
  String? _busy; // 'connect' | 'party' | 'relink' | 'unlink' | 'swap' | 'mode' | 'send' | 'disconnect' | 'test'
  bool _stereo = false; // ljudläge under party (04 0B): false = party (samma ljud), true = stereo
  bool _showDetails = false;
  String _testLine = ''; // AUTO TEST: vilket varv som körs
  Timer? _batteryPoll;
  int _autoReconnects = 0; // automatiska återanslutningar i rad (nollas när användaren trycker CONNECT)
  bool _autoPending = false; // automatisk återanslutning väntar eller pågår → CONNECT-knappen blir STOP
  int _autoGen = 0; // ökas av STOP och av CONNECT: väntande automatiska försök släpps

  // Självuppdatering (lib/updater.dart). Kollar BARA när man trycker CHECK FOR UPDATES,
  // som MK2:s SYNC NOW (Niklas 2026-11-26) — inga automatiska nätanrop.
  final _updater = Updater();
  UpdateInfo? _update;
  String? _updateStatus;
  bool _updateCheckFailed = false;
  bool _checkingUpdate = false;
  bool _installing = false;
  DateTime? _updateCheckedAt;

  @override
  void initState() {
    super.initState();
    _bose.setMethodCallHandler((call) async {
      switch (call.method) {
        case 'log':
          _addLog(call.arguments as String, persist: false); // redan sparad av Kotlin-sidan
        case 'test':
          if (mounted) setState(() => _testLine = call.arguments as String);
        case 'relink':
          _onRelink(Map<String, Object?>.from(call.arguments as Map));
        case 'battery':
          _onBattery(Map<String, Object?>.from(call.arguments as Map));
        case 'audio':
          _onAudio(Map<String, Object?>.from(call.arguments as Map));
        case 'disconnected':
          final args = call.arguments;
          _onDisconnected(reconnect: !(args is Map && args['reconnect'] == false));
        case 'volume':
          if (mounted) setState(() => _volume = call.arguments as int);
        case 'charging':
          final plugged = call.arguments as bool;
          final conn = _conn;
          if (conn != null && conn.charging != plugged && mounted) {
            setState(() => conn.charging = plugged);
            _addLog(plugged ? 'Charger connected' : 'Charger disconnected');
          }
        case 'nowPlaying':
          final m = Map<String, Object?>.from(call.arguments as Map);
          final title = (m['title'] as String?) ?? '';
          final artist = (m['artist'] as String?) ?? '';
          // Tom titel = inget spelas (högtalarens "Not Provided").
          final text = title.isEmpty ? null : (artist.isEmpty ? title : '$title · $artist');
          if (mounted) {
            setState(() {
              // Ny låt börjar från noll (ingen positionsfråga längre, bygge 26).
              if (text != _nowPlaying) {
                _spkPos = 0;
                _spkPosAt = DateTime.now();
                _mediaTicks = 0;
              }
              _nowPlaying = text;
            });
          }
        case 'audioMode':
          if (mounted) setState(() => _stereo = call.arguments as bool);
        case 'playState':
          final m = Map<String, Object?>.from(call.arguments as Map);
          if (mounted) {
            setState(() {
              _spkPos = m['position'] as int?;
              _spkPosAt = DateTime.now();
              _spkPlaying = m['state'] == 1;
            });
          }
      }
    });
    WidgetsBinding.instance.addObserver(this);
    _checkMediaAccess();
    _clock = Timer.periodic(const Duration(seconds: 1), (_) => _tick());
    _init();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    // Tillbaka från Androids inställningar: åtkomsten kan ha slagits på.
    if (state == AppLifecycleState.resumed) _checkMediaAccess();
  }

  Future<void> _checkMediaAccess() async {
    try {
      final ok = await _bose.invokeMethod<bool>('mediaAccess') ?? false;
      if (mounted && ok != _mediaAccess) setState(() => _mediaAccess = ok);
    } on PlatformException {
      // Utan svar visas bara spelad tid.
    }
  }

  /// En gång i sekunden medan en Bose-högtalare är ansluten och något spelas.
  Future<void> _tick() async {
    final c = _conn;
    if (c == null || !c.bose || _nowPlaying == null || !mounted) return;
    if (_mediaAccess) {
      // Spelarappen frågas var 5:e sekund (och direkt vid ny låt); däremellan räknar klockan själv.
      if (_mediaTicks++ % 5 != 0) {
        setState(() {});
        return;
      }
      try {
        final raw = await _bose.invokeMethod<Map>('media');
        if (mounted) {
          setState(() {
            _media = raw == null ? null : Map<String, Object?>.from(raw);
            _mediaAt = DateTime.now();
          });
        }
      } on PlatformException {
        if (mounted) setState(() => _media = null);
      }
    } else if (_spkPlaying) {
      setState(() {});
    }
  }

  /// (spelat, längd) i sekunder; längd null = okänd. null = ingen position alls.
  (int, int?)? _progress() {
    final m = _media;
    final dur = (m?['duration'] as int?) ?? 0;
    if (m != null && dur > 0) {
      final at = _mediaAt;
      final since = m['playing'] == true && at != null ? DateTime.now().difference(at).inMilliseconds : 0;
      final pos = (((m['position'] as int?) ?? 0) + since) ~/ 1000;
      return (pos.clamp(0, dur ~/ 1000).toInt(), dur ~/ 1000);
    }
    final p = _spkPos;
    if (p == null) return null;
    final at = _spkPosAt;
    return (p + (_spkPlaying && at != null ? DateTime.now().difference(at).inSeconds : 0), null);
  }

  /// Anropas inuti setState när anslutningen byts eller tappas.
  void _resetClock() {
    _spkPos = null;
    _spkPosAt = null;
    _spkPlaying = false;
    _media = null;
    _mediaAt = null;
    _mediaTicks = 0;
  }

  /// Tunn förloppslinje + "spelat / längd" och "−kvar". Utan längd: bara spelat + länk till åtkomsten.
  List<Widget> _progressRow() {
    final p = _progress();
    if (p == null) return const [];
    final (pos, dur) = p;
    const small = TextStyle(color: _muted, fontSize: 12);
    return [
      const SizedBox(height: 6),
      if (dur != null && dur > 0)
        ClipRRect(
          borderRadius: BorderRadius.circular(2),
          child: LinearProgressIndicator(
            value: pos / dur,
            minHeight: 3,
            backgroundColor: Colors.white12,
            valueColor: const AlwaysStoppedAnimation(_teal),
          ),
        ),
      const SizedBox(height: 3),
      Row(
        children: [
          Text(dur != null ? '${_clockText(pos)} / ${_clockText(dur)}' : _clockText(pos), style: small),
          const Spacer(),
          if (dur != null)
            Text('−${_clockText(dur - pos)}', style: small)
          else if (!_mediaAccess)
            GestureDetector(
              onTap: () => _bose.invokeMethod('openMediaAccess'),
              child: const Text('Show time left', style: TextStyle(color: _teal, fontSize: 12)),
            ),
        ],
      ),
    ];
  }

  static String _clockText(int s) {
    final h = s ~/ 3600, m = (s % 3600) ~/ 60, sec = s % 60;
    String two(int n) => n.toString().padLeft(2, '0');
    return h > 0 ? '$h:${two(m)}:${two(sec)}' : '$m:${two(sec)}';
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    _clock?.cancel();
    _batteryPoll?.cancel();
    _commands.dispose();
    _logScroll.dispose();
    super.dispose();
  }

  // ---------------- Uppdatering ----------------

  Future<void> _checkUpdate() async {
    if (_checkingUpdate || _installing) return;
    setState(() => _checkingUpdate = true);
    try {
      final info = await _updater.check();
      if (!mounted) return;
      setState(() {
        _update = info;
        _updateCheckFailed = false;
        _updateCheckedAt = DateTime.now();
      });
    } on UpdateCheckFailed {
      // "Kunde inte kolla" visas som just det — aldrig som "du har senaste".
      if (mounted) setState(() => _updateCheckFailed = true);
    } finally {
      if (mounted) setState(() => _checkingUpdate = false);
    }
  }

  Future<void> _installUpdate() async {
    if (_update == null || _installing) return;
    setState(() => _installing = true);
    try {
      // Kolla version.json igen precis före nedladdningen: APK-adressen pekar alltid på senaste bygget,
      // så ett gammalt kollresultat (t.ex. build 13 när 14 redan ligger ute) gav fel kontrollsumma.
      final UpdateInfo? info;
      try {
        info = await _updater.check();
      } on UpdateCheckFailed {
        if (mounted) setState(() => _updateStatus = 'Could not check for updates – try again.');
        return;
      }
      if (!mounted) return;
      setState(() {
        _update = info;
        _updateCheckedAt = DateTime.now();
        _updateStatus = null;
      });
      if (info == null) return;
      await for (final s in _updater.install(info)) {
        if (mounted) setState(() => _updateStatus = s);
      }
    } catch (e) {
      // Annars stod det kvar på "Laddar ner …" och knappen var låst för gott (MK2-lärdom).
      if (mounted) setState(() => _updateStatus = 'Update failed: $e');
    } finally {
      if (mounted) setState(() => _installing = false);
    }
  }

  // ---------------- Högtalare ----------------

  Future<void> _init() async {
    final settings = await _bose.invokeMapMethod<String, String?>('loadSettings') ?? {};
    _commands.text = settings['commands'] ?? '';
    _selected = settings['primary'];
    _partner = settings['partner'];
    _addLog('App started · build $currentBuild');

    final granted = await _bose.invokeMethod<bool>('requestPermission') ?? false;
    if (!granted) {
      _addLog('The app needs Bluetooth permission to work.');
      return;
    }
    await _loadSpeakers();
  }

  Future<void> _loadSpeakers() async {
    try {
      final raw = await _bose.invokeListMethod<Object?>('bondedDevices') ?? [];
      final speakers = raw
          .map((e) => e as Map)
          .map((m) => Speaker(m['name'] as String, m['address'] as String,
              battery: (m['battery'] as int?) ?? -1,
              connected: (m['connected'] as bool?) ?? false,
              audio: m['audio'] as bool?))
          .toList()
        ..sort((a, b) {
          if (a.connected != b.connected) return a.connected ? -1 : 1;
          if (a.looksBose != b.looksBose) return a.looksBose ? -1 : 1;
          return a.name.compareTo(b.name);
        });
      setState(() {
        _speakers = speakers;
        if (!speakers.any((s) => s.address == _selected)) {
          // Niklas svarta högtalare heter Ninja (den vita: Lantern) — förval om inget sparat val finns.
          final ninja = speakers.where((s) => s.name.toLowerCase().contains('ninja'));
          _selected = ninja.isNotEmpty ? ninja.first.address : (speakers.isEmpty ? null : speakers.first.address);
        }
      });
      if (speakers.isEmpty) {
        _addLog("No paired devices. Pair the speaker in your phone's Bluetooth settings first.");
      }
    } on PlatformException catch (e) {
      _addLog(e.message ?? e.code);
    }
  }

  Speaker? get _selectedSpeaker {
    for (final s in _speakers) {
      if (s.address == _selected) return s;
    }
    return null;
  }

  void _onBattery(Map<String, Object?> m) {
    final address = m['address'] as String?;
    final level = (m['level'] as int?) ?? -1;
    if (address == null || !mounted) return;
    setState(() {
      _speakers = [for (final s in _speakers) s.address == address ? s.copyWith(battery: level) : s];
      final c = _conn;
      if (c != null && !c.bose && c.address == address) c.battery = level;
    });
  }

  void _onAudio(Map<String, Object?> m) {
    final address = m['address'] as String?;
    final connected = m['connected'] as bool?;
    if (address == null || connected == null || !mounted) return;
    setState(() {
      _speakers = [for (final s in _speakers) s.address == address ? s.copyWith(audio: connected) : s];
      final c = _conn;
      if (c != null && c.address == address) c.audio = connected;
    });
  }

  Future<void> _openBluetooth() async {
    try {
      await _bose.invokeMethod('openBluetoothSettings');
    } on PlatformException catch (e) {
      _addLog(e.message ?? e.code);
    }
  }

  /// [reconnect] = false: Kotlin-sidan såg ingen musik på länge (högtalarna somnar efter sagorna) → låt dem sova.
  void _onDisconnected({bool reconnect = true}) {
    _batteryPoll?.cancel();
    final address = _conn?.address;
    if (mounted) {
      setState(() {
        _conn = null;
        _nowPlaying = null;
        _volume = null;
        _resetClock();
      });
    }
    _addLog('Disconnected from the speaker.');
    // Under SWAP har sessionen redan bytts till partnern — återanslut aldrig till den gamla värden
    // (den skulle kunna ta tillbaka telefonens ljud).
    if (_busy == 'swap') return;
    if (address != null && reconnect) _scheduleReconnect(address);
  }

  /// Högtalaren kan kasta ut kontrollkanalen (fälttest 2026-11-27: "Broken pipe" efter misslyckad party).
  /// Anslut igen automatiskt, högst [_maxAutoReconnects] gånger i rad tills användaren själv trycker CONNECT,
  /// med växande paus (5, 10, 15 s): 2026-12-02 svarade Ninja inte 7 s efter tappet men gjorde det 25 s efter.
  /// Den automatiska anslutningen kastar inte ut någon.
  static const _maxAutoReconnects = 3;

  void _scheduleReconnect(String address) {
    if (_autoReconnects >= _maxAutoReconnects) {
      _setAutoPending(false);
      return;
    }
    _autoReconnects++;
    final wait = 5 * _autoReconnects;
    _addLog('Reconnecting in $wait s (attempt $_autoReconnects of $_maxAutoReconnects) …');
    _setAutoPending(true);
    _reconnectLater(address, wait, 0, _autoGen);
  }

  void _setAutoPending(bool on) {
    if (_autoPending == on) return;
    if (mounted) {
      setState(() => _autoPending = on);
    } else {
      _autoPending = on;
    }
  }

  void _reconnectLater(String address, int seconds, int tries, int gen) {
    Future.delayed(Duration(seconds: seconds), () {
      if (!mounted || gen != _autoGen) return;
      if (_selected != address || _conn != null) {
        _setAutoPending(false);
        return;
      }
      if (_busy != null) {
        if (tries < 10) {
          _reconnectLater(address, 5, tries + 1, gen);
        } else {
          _setAutoPending(false);
        }
        return;
      }
      _connect(auto: true);
    });
  }

  /// STOP (Niklas 2026-12-17): stoppar automatisk återanslutning och återlänkning tills du själv trycker
  /// CONNECT eller PARTY. Pågår en automatisk anslutning stängs den när den blir klar.
  Future<void> _stopAuto() async {
    _autoGen++;
    _autoReconnects = _maxAutoReconnects;
    setState(() => _autoPending = false);
    _addLog('Stopped – no automatic reconnect until you tap CONNECT.');
    try {
      await _bose.invokeMethod('stopAuto');
    } on PlatformException catch (e) {
      _addLog(e.message ?? e.code);
    }
  }

  Connection _parseConnection(String address, Map raw) {
    final partners = ((raw['partners'] as List?) ?? const [])
        .map((e) => e as Map)
        .map((m) => Partner(m['name'] as String, m['address'] as String, (m['linked'] as bool?) ?? false))
        .toList();
    return Connection(
      address: address,
      bose: (raw['bose'] as bool?) ?? false,
      firmware: raw['firmware'] as String?,
      battery: (raw['battery'] as int?) ?? -1,
      audio: raw['audio'] as bool?,
      partners: partners,
    );
  }

  void _pickPartner(Connection c) {
    if (c.partners.any((p) => p.address == _partner)) return;
    final linked = c.partners.where((p) => p.linked);
    final lantern = c.partners.where((p) => p.name.toLowerCase().contains('lantern'));
    _partner = linked.isNotEmpty
        ? linked.first.address
        : lantern.isNotEmpty
            ? lantern.first.address
            : (c.partners.isEmpty ? null : c.partners.first.address);
  }

  Future<void> _connect({bool auto = false}) async {
    final address = _selected;
    if (address == null || _busy != null) return;
    if (!auto) {
      _autoReconnects = 0;
      _autoGen++; // ett eget tryck tar över från väntande automatiska försök
      _autoPending = false;
    }
    final gen = _autoGen;
    // Ändras räknaren under anropet har ett nytt försök lagts i kö (direkt nedan eller via 'disconnected'),
    // eller STOP tryckts — då rör finally inte STOP-läget.
    final attemptsBefore = _autoReconnects;
    await _bose.invokeMethod('saveSettings', {'primary': address});
    _batteryPoll?.cancel();
    setState(() {
      _busy = 'connect';
      _conn = null;
      _nowPlaying = null;
      _volume = null;
      _resetClock();
    });
    try {
      final raw = await _bose.invokeMapMethod<String, Object?>('connect', {'address': address, 'auto': auto}) ?? {};
      // STOP trycktes medan den automatiska anslutningen pågick → stäng den i stället för att visa den.
      if (auto && gen != _autoGen) {
        await _bose.invokeMethod('closeSession');
        _addLog('Automatic reconnect stopped.');
        return;
      }
      final c = _parseConnection(address, raw);
      // Automatisk återanslutning där Bose-kanalen inte svarade = misslyckad, inte "bara batteri"
      // (2026-12-02 21:14:37 gav appen upp efter försök 1 och fick startas om).
      if (auto && !c.bose) {
        _addLog("The speaker's control channel didn't answer.");
        _scheduleReconnect(address);
        return;
      }
      // Laddarflaggan (02 05) läses direkt vid anslutning.
      if (raw['charging'] case final bool plugged) c.charging = plugged;
      if (c.bose && c.battery < 0) c.battery = _selectedSpeaker?.battery ?? -1;
      c.audio ??= _selectedSpeaker?.audio;
      setState(() {
        _conn = c;
        _pickPartner(c);
      });
      if (c.bose) {
        _addLog('Connected to ${_selectedSpeaker?.name ?? address}.');
        _batteryPoll = Timer.periodic(const Duration(seconds: 60), (_) => _pollBattery());
      } else {
        _addLog('No Bose control channel – showing battery only.');
      }
    } on PlatformException catch (e) {
      _addLog(e.message ?? e.code);
    } finally {
      if (mounted) {
        setState(() {
          _busy = null;
          if (_autoReconnects == attemptsBefore) _autoPending = false;
        });
      }
    }
  }

  /// DISCONNECT ALL (Niklas 2026-12-05): party, högtalaren och telefonens ljud. Ingen automatisk återanslutning.
  Future<void> _disconnectAll() async {
    if (_busy != null) return;
    _batteryPoll?.cancel();
    setState(() => _busy = 'disconnect');
    try {
      await _bose.invokeMethod('disconnectAll');
    } on PlatformException catch (e) {
      _addLog(e.message ?? e.code);
    } finally {
      if (mounted) {
        setState(() {
          _busy = null;
          _conn = null;
          _nowPlaying = null;
          _volume = null;
          _resetClock();
        });
      }
    }
  }

  Future<void> _pollBattery() async {
    final c = _conn;
    if (c == null || !c.bose || _busy != null) return;
    try {
      final level = await _bose.invokeMethod<int>('battery') ?? -1;
      if (mounted && level >= 0) {
        final before = c.battery;
        setState(() {
          if (c.setBattery(level)) {
            _addLog(c.charging ? 'Charging ($level%)' : 'Not charging ($level%)');
          } else if (before >= 0 && level != before) {
            // Själva minutfrågan loggas inte längre, så nivåändringar skrivs här.
            _addLog('Battery $level%');
          }
        });
      }
    } on PlatformException {
      // 'disconnected' kommer separat.
    }
  }

  Future<void> _refreshStatus() async {
    final c = _conn;
    if (c == null || !c.bose) return;
    try {
      final raw = await _bose.invokeMapMethod<String, Object?>('status') ?? {};
      final fresh = _parseConnection(c.address, raw);
      if (mounted) {
        setState(() {
          c.partners = fresh.partners;
          c.setBattery(fresh.battery);
        });
      }
    } on PlatformException catch (e) {
      _addLog(e.message ?? e.code);
    }
  }

  Future<void> _partyAction(String method) async {
    final partner = _partner;
    if (partner == null || _busy != null) return;
    await _bose.invokeMethod('saveSettings', {'partner': partner});
    setState(() => _busy = method);
    try {
      final ok = await _bose.invokeMethod<bool>(method, {'partner': partner}) ?? false;
      final what = method == 'party' ? 'Party mode' : 'Unlink';
      _addLog(ok ? '$what ✔' : (_aborting ? '$what aborted' : '$what failed ✘'));
      final c = _conn;
      // En ny länk startar alltid i party-läge; efter unlink finns inget läge.
      if (ok && mounted) setState(() => _stereo = false);
      if (ok && c != null && mounted) {
        // Markera direkt i stället för att fråga högtalaren: den är upptagen strax efter en
        // länkning, och en statusfråga då fällde förr hela sessionen (fälttest 2026-11-26).
        setState(() => c.partners = [
              for (final p in c.partners)
                p.address == partner ? Partner(p.name, p.address, method == 'party') : p,
            ]);
      }
      // Hämta riktig status när högtalaren har lugnat sig.
      Future.delayed(const Duration(seconds: 10), () {
        if (mounted && _busy == null) _refreshStatus();
      });
    } on PlatformException catch (e) {
      _addLog(e.message ?? e.code);
    } finally {
      if (mounted) {
        setState(() {
          _busy = null;
          _aborting = false;
        });
      }
    }
  }

  /// Exakt volym (Niklas 2026-12-17): knapparna på högtalaren tar 1 %, telefonen ca 7 %. Skickar 05 05 02 01 <%>.
  /// Under party ändras bara värden (provat 2026-12-17: hördes bara i ett rum).
  Future<void> _volumeDialog() async {
    if (_conn == null || _busy != null) return;
    final field = TextEditingController(text: _volume?.toString() ?? '');
    int? read() {
      final v = int.tryParse(field.text.trim());
      return v?.clamp(0, 100).toInt();
    }

    void step(int d) {
      final v = ((read() ?? _volume ?? 0) + d).clamp(0, 100).toInt();
      field.text = '$v';
      field.selection = TextSelection.collapsed(offset: field.text.length);
    }

    final level = await showDialog<int>(
      context: context,
      builder: (ctx) => AlertDialog(
        backgroundColor: _card,
        title: const Text('Volume', style: TextStyle(color: Colors.white)),
        content: Row(
          children: [
            IconButton(onPressed: () => step(-1), icon: const Icon(Icons.remove_rounded, color: _muted)),
            Expanded(
              child: TextField(
                controller: field,
                autofocus: true,
                textAlign: TextAlign.center,
                keyboardType: TextInputType.number,
                inputFormatters: [FilteringTextInputFormatter.digitsOnly, LengthLimitingTextInputFormatter(3)],
                style: const TextStyle(color: Colors.white, fontSize: 24, fontWeight: FontWeight.w700),
                decoration: const InputDecoration(suffixText: '%', hintText: '0–100'),
                onSubmitted: (_) => Navigator.pop(ctx, read()),
              ),
            ),
            IconButton(onPressed: () => step(1), icon: const Icon(Icons.add_rounded, color: _muted)),
          ],
        ),
        actions: [
          TextButton(onPressed: () => Navigator.pop(ctx), child: const Text('CANCEL')),
          FilledButton(onPressed: () => Navigator.pop(ctx, read()), child: const Text('OK')),
        ],
      ),
    );
    // Ingen dispose här: dialogens stängningsanimation använder fältet en stund till.
    if (level == null || !mounted || _conn == null || _busy != null) return;
    setState(() => _busy = 'send');
    try {
      final now = await _bose.invokeMethod<int>('setVolume', {'level': level});
      if (now != null && mounted) setState(() => _volume = now);
      _addLog(now != null ? 'Volume $now%' : 'Volume change failed ✘');
    } on PlatformException catch (e) {
      _addLog(e.message ?? e.code);
    } finally {
      if (mounted) setState(() => _busy = null);
    }
  }

  /// STEREO/PARTY (Niklas 2026-12-05): växlar ljudläget medan partnern är länkad. Högtalaren ropar ut läget.
  Future<void> _toggleAudioMode() async {
    if (_conn == null || _busy != null) return;
    final stereo = !_stereo;
    setState(() => _busy = 'mode');
    try {
      final ok = await _bose.invokeMethod<bool>('audioMode', {'stereo': stereo}) ?? false;
      if (ok && mounted) setState(() => _stereo = stereo);
      _addLog(ok ? (stereo ? 'Stereo ✔' : 'Party sound ✔') : 'Audio mode change failed ✘');
    } on PlatformException catch (e) {
      _addLog(e.message ?? e.code);
    } finally {
      if (mounted) setState(() => _busy = null);
    }
  }

  /// SWAP (rokad, Niklas 2026-11-29): partnern blir värd och spelar vidare, gamla värden släpps.
  Future<void> _swap() async {
    final c = _conn;
    final partner = _partner;
    if (c == null || partner == null || _busy != null) return;
    final oldHost = c.address;
    setState(() => _busy = 'swap');
    _batteryPoll?.cancel();
    try {
      final raw = await _bose.invokeMapMethod<String, Object?>('swap', {'partner': partner});
      if (raw == null) {
        _addLog('Swap failed ✘ – nothing changed.');
        if (_conn != null) _batteryPoll = Timer.periodic(const Duration(seconds: 60), (_) => _pollBattery());
        return;
      }
      final nc = _parseConnection(partner, raw);
      await _bose.invokeMethod('saveSettings', {'primary': partner, 'partner': oldHost});
      if (!mounted) return;
      setState(() {
        _selected = partner;
        _partner = oldHost;
        _conn = nc;
        _nowPlaying = null;
        _volume = null;
        _resetClock();
        _pickPartner(nc);
      });
      _addLog('Swap ✔ – ${_selectedSpeaker?.name ?? partner} is now the host.');
      _batteryPoll = Timer.periodic(const Duration(seconds: 60), (_) => _pollBattery());
    } on PlatformException catch (e) {
      _addLog(e.message ?? e.code);
    } finally {
      if (mounted) setState(() => _busy = null);
    }
  }

  /// ABORT under LINKING (Niklas 2026-11-28). Native-sidan avbryter vid nästa kontrollpunkt.
  Future<void> _abortParty() async {
    if ((_busy != 'party' && _busy != 'relink' && _busy != 'test') || _aborting) return;
    setState(() => _aborting = true);
    _addLog('Aborting …');
    try {
      await _bose.invokeMethod('abort');
    } on PlatformException catch (e) {
      _addLog(e.message ?? e.code);
    }
  }

  /// AUTO TEST (Niklas 2026-12-22): Kotlin-sidan länkar 24 gånger på egen hand och skriver en rapport.
  Future<void> _autoTest() async {
    final partner = _partner;
    if (_conn == null || partner == null || _busy != null) return;
    final go = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        backgroundColor: _card,
        title: const Text('Auto test', style: TextStyle(color: Colors.white)),
        content: const Text(
          'Links and unlinks the speakers 24 times, about 30–45 minutes. The speakers will announce party mode '
          'every time.\n\n'
          'Start a playlist longer than an hour first. Leave the app open – the screen stays on – and keep '
          'other phones away from the speakers.',
          style: TextStyle(color: Colors.white70),
        ),
        actions: [
          TextButton(onPressed: () => Navigator.pop(ctx, false), child: const Text('CANCEL')),
          FilledButton(onPressed: () => Navigator.pop(ctx, true), child: const Text('START')),
        ],
      ),
    );
    if (go != true || !mounted || _conn == null || _busy != null) return;
    _batteryPoll?.cancel();
    setState(() {
      _busy = 'test';
      _testLine = 'Starting …';
    });
    try {
      await _bose.invokeMethod('saveSettings', {'partner': partner});
      final raw =
          await _bose.invokeMapMethod<String, Object?>('autoTest', {'partner': partner, 'build': currentBuild}) ?? {};
      final message = (raw['message'] as String?) ?? 'Auto test ended.';
      _addLog(message);
      if (!mounted) return;
      ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text(message)));
      if (raw['closed'] == true) {
        // Testet byter värd och stänger kanalen när det är klart: CONNECT för att fortsätta.
        setState(() {
          _conn = null;
          _nowPlaying = null;
          _volume = null;
          _resetClock();
        });
      } else {
        _batteryPoll = Timer.periodic(const Duration(seconds: 60), (_) => _pollBattery());
      }
    } on PlatformException catch (e) {
      _addLog(e.message ?? e.code);
    } finally {
      if (mounted) {
        setState(() {
          _busy = null;
          _aborting = false;
        });
      }
    }
  }

  Future<void> _copyTest() async {
    String text = '';
    try {
      text = await _bose.invokeMethod<String>('testReport') ?? '';
    } on PlatformException {
      // visas som "inget resultat"
    }
    if (text.isNotEmpty) await Clipboard.setData(ClipboardData(text: text));
    if (!mounted) return;
    ScaffoldMessenger.of(context)
        .showSnackBar(SnackBar(content: Text(text.isEmpty ? 'No test result yet' : 'Test result copied')));
  }

  /// Automatisk återlänkning när partnern tappats under spelning (Kotlin-sidan sköter själva länken).
  void _onRelink(Map<String, Object?> m) {
    if (!mounted) return;
    final state = m['state'] as String?;
    final partner = m['partner'] as String?;
    if (state == 'start') {
      if (_busy == null) setState(() => _busy = 'relink');
      return;
    }
    final ok = state == 'done' && m['ok'] == true;
    setState(() {
      if (_busy == 'relink') _busy = null;
      _aborting = false;
      final c = _conn;
      if (c != null && partner != null) {
        c.partners = [for (final p in c.partners) p.address == partner ? Partner(p.name, p.address, ok) : p];
      }
    });
  }

  Future<void> _sendRaw() async {
    if (_busy != null) return;
    await _bose.invokeMethod('saveSettings', {'commands': _commands.text});
    setState(() => _busy = 'send');
    try {
      await _bose.invokeMethod('sendRaw', {'commands': _commands.text});
    } on PlatformException catch (e) {
      _addLog(e.message ?? e.code);
    } finally {
      if (mounted) setState(() => _busy = null);
    }
  }

  /// [persist] = spara i loggfilen (Niklas 2026-12-01). Rader från Kotlin-sidan är redan sparade.
  void _addLog(String msg, {bool persist = true}) {
    if (persist) _bose.invokeMethod('writeLog', msg).catchError((_) => null);
    if (!mounted) return;
    final now = DateTime.now();
    String two(int n) => n.toString().padLeft(2, '0');
    setState(() => _log.add('${two(now.hour)}:${two(now.minute)}:${two(now.second)}  $msg'));
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (_logScroll.hasClients) _logScroll.jumpTo(_logScroll.position.maxScrollExtent);
    });
  }

  /// Kopierar den SPARADE loggen (överlever omstart, senaste ca 1–2 dygnen) — skärmens logg om filen saknas.
  Future<void> _copyLog() async {
    String text = '';
    try {
      text = await _bose.invokeMethod<String>('savedLog') ?? '';
    } on PlatformException {
      // faller tillbaka på skärmens logg
    }
    if (text.isEmpty) text = _log.join('\n');
    await Clipboard.setData(ClipboardData(text: text));
    if (!mounted) return;
    ScaffoldMessenger.of(context).showSnackBar(const SnackBar(content: Text('Saved log copied')));
  }

  // ---------------- UI ----------------

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      body: Container(
        decoration: const BoxDecoration(
          gradient: LinearGradient(begin: Alignment.topCenter, end: Alignment.bottomCenter, colors: [_bgTop, _bgBottom]),
        ),
        child: SafeArea(
          child: LayoutBuilder(builder: (context, box) {
            final cards = <Widget>[
              _header(),
              const SizedBox(height: 14),
              _speakerCard(),
              if (_conn?.bose ?? false) ...[
                const SizedBox(height: 10),
                _partyCard(_conn!),
              ],
              const SizedBox(height: 10),
              _detailsCard(),
            ];
            const pad = EdgeInsets.fromLTRB(16, 10, 16, 6);
            // Details öppen: vanlig scroll. Stängd: allt ryms på skärmen utan scroll (Niklas 2026-11-26) —
            // FittedBox krymper vid behov i stället för att låta innehållet rinna över.
            if (_showDetails) {
              return ListView(padding: pad, children: [...cards, _updateRow()]);
            }
            return Padding(
              padding: pad,
              child: Column(
                children: [
                  Expanded(
                    child: FittedBox(
                      fit: BoxFit.scaleDown,
                      alignment: Alignment.topCenter,
                      child: SizedBox(
                        width: box.maxWidth - pad.horizontal,
                        child: Column(
                          mainAxisSize: MainAxisSize.min,
                          crossAxisAlignment: CrossAxisAlignment.stretch,
                          children: cards,
                        ),
                      ),
                    ),
                  ),
                  _updateRow(),
                ],
              ),
            );
          }),
        ),
      ),
    );
  }

  Widget _header() {
    final text = Theme.of(context).textTheme;
    return Row(
      children: [
        // Appikonen (assets/icon.webp). Bilden har en svart kant runt plattan
        // (plattan = ca 89 % av bilden), så den skalas upp 1,13 och klipps till plattans rundning.
        Container(
          width: 42,
          height: 42,
          decoration: BoxDecoration(
            borderRadius: BorderRadius.circular(9),
            boxShadow: [BoxShadow(color: _partyA.withValues(alpha: 0.35), blurRadius: 16)],
          ),
          child: ClipRRect(
            borderRadius: BorderRadius.circular(9),
            child: Transform.scale(
              scale: 1.13,
              child: Image.asset('assets/icon.webp', fit: BoxFit.cover, cacheWidth: 192, filterQuality: FilterQuality.medium),
            ),
          ),
        ),
        const SizedBox(width: 14),
        Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Text('BossmanConnect',
                style: text.titleLarge?.copyWith(fontWeight: FontWeight.w800, letterSpacing: 0.3, color: Colors.white)),
            Text('Speakers · battery · party mode', style: text.bodySmall?.copyWith(color: _muted)),
          ],
        ),
      ],
    );
  }

  Widget _panel({required String title, required Widget child, Widget? trailing}) {
    return Container(
      padding: const EdgeInsets.fromLTRB(14, 10, 14, 14),
      decoration: BoxDecoration(
        color: _card,
        borderRadius: BorderRadius.circular(22),
        border: Border.all(color: _cardBorder),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          SizedBox(
            height: 36,
            child: Row(
            children: [
              Text(title,
                  style: Theme.of(context)
                      .textTheme
                      .labelMedium
                      ?.copyWith(color: _muted, letterSpacing: 1.6, fontWeight: FontWeight.w700)),
              const Spacer(),
              if (trailing != null) trailing,
            ],
          ),
          ),
          const SizedBox(height: 6),
          child,
        ],
      ),
    );
  }

  Widget _dropdown<T>({
    required T? value,
    required List<DropdownMenuItem<T>> items,
    required ValueChanged<T?>? onChanged,
    required String hint,
  }) {
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 12),
      decoration: BoxDecoration(
        color: Colors.white.withValues(alpha: 0.04),
        borderRadius: BorderRadius.circular(14),
        border: Border.all(color: _cardBorder),
      ),
      child: DropdownButtonHideUnderline(
        child: DropdownButton<T>(
          isExpanded: true,
          value: value,
          hint: Text(hint, style: const TextStyle(color: _muted)),
          dropdownColor: _card,
          borderRadius: BorderRadius.circular(14),
          items: items,
          onChanged: onChanged,
        ),
      ),
    );
  }

  Widget _speakerCard() {
    final c = _conn;
    final sp = _selectedSpeaker;
    final connecting = _busy == 'connect';
    return _panel(
      title: 'SPEAKER',
      trailing: IconButton(
        tooltip: 'Refresh list',
        visualDensity: VisualDensity.compact,
        icon: const Icon(Icons.refresh_rounded, color: _muted),
        onPressed: _busy != null ? null : _loadSpeakers,
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          _dropdown<String>(
            value: _selected,
            hint: 'No paired devices',
            items: [
              for (final s in _speakers)
                DropdownMenuItem(
                  value: s.address,
                  child: Row(
                    children: [
                      Icon(s.looksBose ? Icons.speaker_rounded : Icons.bluetooth_audio_rounded,
                          size: 20, color: s.connected ? _teal : _muted),
                      const SizedBox(width: 10),
                      Expanded(child: Text(s.name, overflow: TextOverflow.ellipsis)),
                      if (s.battery >= 0) _BatteryChip(level: s.battery),
                    ],
                  ),
                ),
            ],
            onChanged: _busy != null
                ? null
                : (v) => setState(() {
                      _selected = v;
                      if (_conn?.address != v) {
                        _conn = null;
                        _batteryPoll?.cancel();
                      }
                    }),
          ),
          const SizedBox(height: 10),
          if (c != null && c.address == _selected)
            Row(
              children: [
                _BatteryRing(level: c.battery, charging: c.charging),
                const SizedBox(width: 16),
                Expanded(
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Row(
                        children: [
                          Expanded(
                            child: Text(sp?.name ?? c.address,
                                maxLines: 1,
                                overflow: TextOverflow.ellipsis,
                                style: const TextStyle(fontSize: 18, fontWeight: FontWeight.w700, color: Colors.white)),
                          ),
                          // Häruppe, långt från volymen (Niklas 2026-12-22: tryckte disconnect i stället för ljud).
                          if (c.bose)
                            IconButton(
                              tooltip: 'Disconnect everything (party, speaker and sound)',
                              padding: EdgeInsets.zero,
                              constraints: const BoxConstraints.tightFor(width: 44, height: 36),
                              style: const ButtonStyle(tapTargetSize: MaterialTapTargetSize.shrinkWrap),
                              icon: _busy == 'disconnect'
                                  ? const SizedBox(
                                      width: 18, height: 18, child: CircularProgressIndicator(strokeWidth: 2))
                                  : const Icon(Icons.link_off_rounded, color: _muted),
                              onPressed: _busy != null ? null : _disconnectAll,
                            ),
                        ],
                      ),
                      Row(
                        children: [
                          Flexible(
                            child: Text(
                              c.bose ? 'Bose · firmware ${c.firmware ?? '?'}' : 'Battery only · no party mode',
                              maxLines: 1,
                              overflow: TextOverflow.ellipsis,
                              style: const TextStyle(color: _muted, fontSize: 13),
                            ),
                          ),
                          if (c.charging) ...[
                            const Text(' · ', style: TextStyle(color: _muted, fontSize: 13)),
                            _Pulse(
                              child: Text('charging',
                                  style: TextStyle(
                                      color: _batteryColor(c.battery), fontSize: 13, fontWeight: FontWeight.w700)),
                            ),
                          ],
                        ],
                      ),
                      if (c.bose) ...[
                        const SizedBox(height: 4),
                        Row(
                          children: [
                            if (_nowPlaying != null) ...[
                              const Icon(Icons.music_note_rounded, size: 14, color: _muted),
                              const SizedBox(width: 4),
                              Expanded(
                                child: Text(_nowPlaying!,
                                    maxLines: 1,
                                    overflow: TextOverflow.ellipsis,
                                    style: const TextStyle(color: Colors.white70, fontSize: 13)),
                              ),
                            ] else
                              const Spacer(),
                            // Tryck = skriv in exakt volym (Niklas 2026-12-17). Okänd volym visas som "–%".
                            const SizedBox(width: 8),
                            // Turkos pill så att det syns att det är en knapp (Niklas 2026-12-22).
                            GestureDetector(
                              behavior: HitTestBehavior.opaque,
                              onTap: _busy != null ? null : _volumeDialog,
                              child: Container(
                                padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 7),
                                decoration: BoxDecoration(
                                  color: _teal.withValues(alpha: 0.14),
                                  borderRadius: BorderRadius.circular(99),
                                  border: Border.all(color: _teal.withValues(alpha: 0.45)),
                                ),
                                child: Row(
                                  mainAxisSize: MainAxisSize.min,
                                  children: [
                                    const Icon(Icons.volume_up_rounded, size: 18, color: _teal),
                                    const SizedBox(width: 5),
                                    Text('${_volume ?? '–'}%',
                                        style: const TextStyle(
                                            color: _teal, fontSize: 14, fontWeight: FontWeight.w700)),
                                  ],
                                ),
                              ),
                            ),
                          ],
                        ),
                        if (_nowPlaying != null) ..._progressRow(),
                      ],
                      const SizedBox(height: 6),
                      // Två skilda anslutningar: appens kontrollkanal och telefonens ljud (A2DP).
                      Wrap(
                        spacing: 6,
                        runSpacing: 6,
                        children: [
                          if (c.bose) const _StatusPill(label: 'Control', color: _ok),
                          // Utan ljud är pillen en genväg till Bluetooth-inställningarna (Android låter inte
                          // appar slå på ljudanslutningen). Ersätter hjälptext + OPEN BLUETOOTH (appen krympte).
                          _StatusPill(
                            label: switch (c.audio) { true => 'Audio', false => 'No audio', null => 'Audio ?' },
                            color: switch (c.audio) { true => _ok, false => _warn, null => _muted },
                            onTap: c.audio == true ? null : _openBluetooth,
                          ),
                        ],
                      ),
                    ],
                  ),
                ),
              ],
            )
          else
            SizedBox(
              height: 52,
              child: FilledButton.tonalIcon(
                style: FilledButton.styleFrom(
                  backgroundColor: _teal.withValues(alpha: 0.14),
                  foregroundColor: _teal,
                  shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(16)),
                ),
                // Under automatisk återanslutning blir knappen STOP (Niklas 2026-12-17: nattens "party connected"-rop).
                onPressed: _autoPending ? _stopAuto : (_selected == null || _busy != null ? null : _connect),
                icon: connecting || _autoPending
                    ? const SizedBox(width: 18, height: 18, child: CircularProgressIndicator(strokeWidth: 2))
                    : const Icon(Icons.bluetooth_connected_rounded),
                label: Text(
                    _autoPending
                        ? 'RECONNECTING … TAP TO STOP'
                        : connecting
                            ? 'CONNECTING …'
                            : 'CONNECT',
                    style: const TextStyle(fontWeight: FontWeight.w700, letterSpacing: 1.2)),
              ),
            ),
        ],
      ),
    );
  }

  Widget _partyCard(Connection c) {
    Partner? linkedPartner;
    for (final p in c.partners) {
      if (p.linked) linkedPartner = p;
    }
    final partying = _busy == 'party' || _busy == 'relink';
    final unlinking = _busy == 'unlink';
    final swapping = _busy == 'swap';
    final switching = _busy == 'mode';
    return _panel(
      title: 'PARTY MODE',
      trailing: _StatusPill(
        label: linkedPartner != null ? 'Linked · ${linkedPartner.name}' : 'Not linked',
        color: linkedPartner != null ? _ok : _muted,
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          _dropdown<String>(
            value: c.partners.any((p) => p.address == _partner) ? _partner : null,
            hint: 'No partner speakers',
            items: [
              for (final p in c.partners)
                DropdownMenuItem(
                  value: p.address,
                  child: Row(
                    children: [
                      Icon(Icons.speaker_outlined, size: 20, color: p.linked ? _ok : _muted),
                      const SizedBox(width: 10),
                      Expanded(child: Text(p.name, overflow: TextOverflow.ellipsis)),
                      if (p.linked) const Text('linked', style: TextStyle(color: _ok, fontSize: 12)),
                    ],
                  ),
                ),
            ],
            onChanged: _busy != null ? null : (v) => setState(() => _partner = v),
          ),
          const SizedBox(height: 10),
          _PartyButton(
            busy: partying,
            active: linkedPartner != null,
            onPressed: _partner == null || _busy != null ? null : () => _partyAction('party'),
          ),
          const SizedBox(height: 2),
          // Under LINKING blir UNLINK-raden en ABORT-knapp (samma plats, ingen ny layout).
          if (partying)
            TextButton.icon(
              style: TextButton.styleFrom(foregroundColor: _muted),
              onPressed: _aborting ? null : _abortParty,
              icon: const Icon(Icons.close_rounded, size: 18),
              label: Text(_aborting ? 'ABORTING …' : 'ABORT', style: const TextStyle(letterSpacing: 1.2)),
            )
          else
            // Wrap: med tre knappar på en smal skärm hamnar den sista på en egen rad i stället för att flöda över.
            Wrap(
              alignment: WrapAlignment.center,
              children: [
                TextButton.icon(
                  style: TextButton.styleFrom(foregroundColor: _muted),
                  onPressed: _partner == null || _busy != null ? null : () => _partyAction('unlink'),
                  icon: unlinking
                      ? const SizedBox(width: 16, height: 16, child: CircularProgressIndicator(strokeWidth: 2))
                      : const Icon(Icons.call_split_rounded, size: 18),
                  label: Text(unlinking ? 'UNLINKING …' : 'UNLINK', style: const TextStyle(letterSpacing: 1.2)),
                ),
                // Rokad: bara när partnern är länkad (då spelar den redan samma musik).
                if (linkedPartner != null && linkedPartner.address == _partner)
                  TextButton.icon(
                    style: TextButton.styleFrom(foregroundColor: _muted),
                    onPressed: _busy != null ? null : _swap,
                    icon: swapping
                        ? const SizedBox(width: 16, height: 16, child: CircularProgressIndicator(strokeWidth: 2))
                        : const Icon(Icons.swap_horiz_rounded, size: 18),
                    label: Text(swapping ? 'SWAPPING …' : 'SWAP HOST', style: const TextStyle(letterSpacing: 1.2)),
                  ),
                // Ljudläge: knappen visar läget man byter TILL.
                if (linkedPartner != null && linkedPartner.address == _partner)
                  TextButton.icon(
                    style: TextButton.styleFrom(foregroundColor: _muted),
                    onPressed: _busy != null ? null : _toggleAudioMode,
                    icon: switching
                        ? const SizedBox(width: 16, height: 16, child: CircularProgressIndicator(strokeWidth: 2))
                        : Icon(_stereo ? Icons.speaker_group_rounded : Icons.surround_sound_rounded, size: 18),
                    label: Text(switching ? 'SWITCHING …' : (_stereo ? 'PARTY' : 'STEREO'),
                        style: const TextStyle(letterSpacing: 1.2)),
                  ),
              ],
            ),
        ],
      ),
    );
  }

  Widget _detailsCard() {
    const mono = TextStyle(fontFamily: 'monospace', fontSize: 11.5, color: Color(0xFFB8BED8));
    return _panel(
      title: 'DETAILS',
      trailing: IconButton(
        visualDensity: VisualDensity.compact,
        icon: Icon(_showDetails ? Icons.expand_less_rounded : Icons.expand_more_rounded, color: _muted),
        onPressed: () => setState(() => _showDetails = !_showDetails),
      ),
      child: !_showDetails
          ? GestureDetector(
              onTap: () => setState(() => _showDetails = true),
              child: Text(_log.isEmpty ? 'Log and raw commands' : _log.last,
                  maxLines: 1, overflow: TextOverflow.ellipsis, style: mono),
            )
          : Column(
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                GestureDetector(
                  onLongPress: _copyLog,
                  child: Container(
                    height: 220,
                    padding: const EdgeInsets.all(10),
                    decoration: BoxDecoration(
                      color: Colors.black.withValues(alpha: 0.35),
                      borderRadius: BorderRadius.circular(12),
                    ),
                    child: ListView.builder(
                      controller: _logScroll,
                      itemCount: _log.length,
                      itemBuilder: (_, i) => Text(_log[i], style: mono),
                    ),
                  ),
                ),
                Row(
                  children: [
                    const Expanded(
                      child: Text('Long-press the log to copy it.', style: TextStyle(color: _muted, fontSize: 12)),
                    ),
                    TextButton(
                      style: TextButton.styleFrom(foregroundColor: _muted),
                      // Tömmer även den sparade loggen, annars kopierade långtrycket allt igen (Niklas 2026-12-01).
                      onPressed: _log.isEmpty
                          ? null
                          : () {
                              setState(_log.clear);
                              _bose.invokeMethod('clearLog');
                            },
                      child: const Text('CLEAR'),
                    ),
                  ],
                ),
                if (_busy == 'test') ...[
                  Text(_testLine, style: const TextStyle(color: Colors.white, fontSize: 13)),
                  TextButton.icon(
                    style: TextButton.styleFrom(foregroundColor: _warn),
                    onPressed: _aborting ? null : _abortParty,
                    icon: const Icon(Icons.close_rounded, size: 18),
                    label: Text(_aborting ? 'STOPPING …' : 'STOP TEST'),
                  ),
                ] else
                  Row(
                    children: [
                      Expanded(
                        child: OutlinedButton(
                          onPressed: (_conn?.bose ?? false) && _partner != null && _busy == null ? _autoTest : null,
                          child: const Text('AUTO TEST'),
                        ),
                      ),
                      const SizedBox(width: 8),
                      Expanded(child: OutlinedButton(onPressed: _copyTest, child: const Text('COPY RESULT'))),
                    ],
                  ),
                if (_conn?.bose ?? false) ...[
                  const SizedBox(height: 12),
                  TextField(
                    controller: _commands,
                    minLines: 2,
                    maxLines: 5,
                    style: mono.copyWith(fontSize: 13),
                    autocorrect: false,
                    enableSuggestions: false,
                    decoration: InputDecoration(
                      labelText: 'Raw commands (hex), one per line',
                      hintText: '02 02 01 00  # battery',
                      border: OutlineInputBorder(borderRadius: BorderRadius.circular(12)),
                    ),
                  ),
                  const SizedBox(height: 8),
                  Align(
                    alignment: Alignment.centerRight,
                    child: OutlinedButton(
                      onPressed: _busy != null ? null : _sendRaw,
                      child: const Text('SEND'),
                    ),
                  ),
                ],
              ],
            ),
    );
  }

  /// Liten rad längst ner, som MK2: status + CHECK FOR UPDATES, eller UPDATE när ett nyare bygge finns.
  Widget _updateRow() {
    final small = Theme.of(context).textTheme.bodySmall?.copyWith(color: _muted);
    final info = _update;
    String two(int n) => n.toString().padLeft(2, '0');
    final String line;
    if (info != null) {
      line = 'Build ${info.build} ready';
    } else if (_checkingUpdate) {
      line = 'Checking for updates…';
    } else if (_updateCheckFailed) {
      line = 'Could not check for updates';
    } else if (_updateCheckedAt case final t?) {
      line = 'Up to date · build $currentBuild · checked ${two(t.hour)}:${two(t.minute)}';
    } else {
      line = 'Build $currentBuild';
    }
    return Padding(
      padding: const EdgeInsets.only(top: 10),
      child: Row(
        children: [
          Expanded(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(line, style: small),
                if (info != null && _updateStatus != null) Text(_updateStatus!, style: small),
              ],
            ),
          ),
          if (info != null) ...[
            // Niklas 2026-11-28: kolla om utan att behöva starta om appen.
            IconButton(
              tooltip: 'Check again',
              onPressed: _installing || _checkingUpdate ? null : _checkUpdate,
              icon: const Icon(Icons.refresh_rounded),
            ),
            FilledButton(
              onPressed: _installing ? null : _installUpdate,
              child: const Text('UPDATE'),
            ),
          ] else
            TextButton(
              onPressed: _checkingUpdate ? null : _checkUpdate,
              child: const Text('CHECK FOR UPDATES'),
            ),
        ],
      ),
    );
  }
}

Color _batteryColor(int level) => level < 0
    ? _muted
    : level <= 20
        ? _bad
        : level <= 50
            ? _warn
            : _ok;

class _BatteryRing extends StatelessWidget {
  const _BatteryRing({required this.level, this.charging = false});
  final int level;
  final bool charging;

  @override
  Widget build(BuildContext context) {
    final color = _batteryColor(level);
    return SizedBox(
      width: 66,
      height: 66,
      child: Stack(
        alignment: Alignment.center,
        children: [
          SizedBox.expand(
            child: CircularProgressIndicator(
              value: 1,
              strokeWidth: 7,
              color: Colors.white.withValues(alpha: 0.08),
            ),
          ),
          SizedBox.expand(
            child: _Pulse(
              enabled: charging,
              child: CircularProgressIndicator(
                value: level < 0 ? 0 : level / 100,
                strokeWidth: 7,
                strokeCap: StrokeCap.round,
                color: color,
              ),
            ),
          ),
          Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              Text(level < 0 ? '–' : '$level%',
                  style: const TextStyle(fontSize: 17, fontWeight: FontWeight.w800, color: Colors.white)),
              _Pulse(
                enabled: charging,
                child: Icon(charging ? Icons.bolt_rounded : Icons.battery_std_rounded,
                    size: charging ? 14 : 12, color: color),
              ),
            ],
          ),
        ],
      ),
    );
  }
}

/// Lugn, tydlig pulsering (opacitet 1 → 0.35 → 1, ca 2.8 s per varv) för laddningsläget.
class _Pulse extends StatefulWidget {
  const _Pulse({required this.child, this.enabled = true});
  final Widget child;
  final bool enabled;

  @override
  State<_Pulse> createState() => _PulseState();
}

class _PulseState extends State<_Pulse> with SingleTickerProviderStateMixin {
  late final AnimationController _ctl =
      AnimationController(vsync: this, duration: const Duration(milliseconds: 1400));
  late final Animation<double> _opacity =
      Tween(begin: 1.0, end: 0.35).animate(CurvedAnimation(parent: _ctl, curve: Curves.easeInOut));

  @override
  void initState() {
    super.initState();
    _sync();
  }

  @override
  void didUpdateWidget(_Pulse old) {
    super.didUpdateWidget(old);
    if (old.enabled != widget.enabled) _sync();
  }

  void _sync() {
    if (widget.enabled) {
      _ctl.repeat(reverse: true);
    } else {
      _ctl.stop();
      _ctl.value = 0;
    }
  }

  @override
  void dispose() {
    _ctl.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => FadeTransition(opacity: _opacity, child: widget.child);
}

class _BatteryChip extends StatelessWidget {
  const _BatteryChip({required this.level});
  final int level;

  @override
  Widget build(BuildContext context) {
    final color = _batteryColor(level);
    return Row(
      mainAxisSize: MainAxisSize.min,
      children: [
        Icon(Icons.battery_std_rounded, size: 14, color: color),
        const SizedBox(width: 2),
        Text('$level%', style: TextStyle(fontSize: 12, color: color)),
      ],
    );
  }
}

class _StatusPill extends StatelessWidget {
  const _StatusPill({required this.label, required this.color, this.onTap});
  final String label;
  final Color color;

  /// Tryckbar pill: visar en liten pil så att det syns att den går att trycka på.
  final VoidCallback? onTap;

  @override
  Widget build(BuildContext context) {
    final pill = Container(
      padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 4),
      decoration: BoxDecoration(
        color: color.withValues(alpha: 0.12),
        borderRadius: BorderRadius.circular(99),
        border: Border.all(color: color.withValues(alpha: 0.35)),
      ),
      child: Row(
        mainAxisSize: MainAxisSize.min,
        children: [
          Container(width: 6, height: 6, decoration: BoxDecoration(color: color, shape: BoxShape.circle)),
          const SizedBox(width: 6),
          Text(label, style: TextStyle(color: color, fontSize: 12, fontWeight: FontWeight.w600)),
          if (onTap != null) ...[
            const SizedBox(width: 2),
            Icon(Icons.chevron_right_rounded, size: 14, color: color),
          ],
        ],
      ),
    );
    if (onTap == null) return pill;
    return GestureDetector(behavior: HitTestBehavior.opaque, onTap: onTap, child: pill);
  }
}

/// Stor party-knapp med gradient. Mättad men inte skrikig (Niklas tyckte den gamla var för ljus).
/// Visar om ett party är aktivt (Niklas 2026-12-06). Inget party = dämpad gradient utan glöd;
/// aktivt = full gradient, "PARTY ON" och en långsamt pulserande glöd (samma puls som laddningen).
class _PartyButton extends StatelessWidget {
  const _PartyButton({required this.busy, required this.active, required this.onPressed});
  final bool busy;
  final bool active;
  final VoidCallback? onPressed;

  @override
  Widget build(BuildContext context) {
    final enabled = onPressed != null;
    final lit = active || busy;
    final radius = BorderRadius.circular(20);
    return Opacity(
      opacity: enabled || busy ? 1 : 0.45,
      child: Stack(
        children: [
          if (active)
            Positioned.fill(
              child: _Pulse(
                child: DecoratedBox(
                  decoration: BoxDecoration(
                    borderRadius: radius,
                    boxShadow: [
                      BoxShadow(color: _partyA.withValues(alpha: 0.55), blurRadius: 26, spreadRadius: 2),
                      BoxShadow(color: _partyB.withValues(alpha: 0.55), blurRadius: 26, spreadRadius: 2),
                    ],
                  ),
                ),
              ),
            ),
          _face(lit, radius),
        ],
      ),
    );
  }

  Widget _face(bool lit, BorderRadius radius) {
    return DecoratedBox(
        decoration: BoxDecoration(
          borderRadius: radius,
          gradient: LinearGradient(colors: [
            _partyA.withValues(alpha: lit ? 0.95 : 0.45),
            _partyB.withValues(alpha: lit ? 0.95 : 0.45),
          ]),
          boxShadow: lit
              ? null
              : [BoxShadow(color: _partyB.withValues(alpha: 0.12), blurRadius: 16, offset: const Offset(0, 6))],
        ),
        child: Material(
          type: MaterialType.transparency,
          child: InkWell(
            borderRadius: radius,
            onTap: onPressed,
            child: SizedBox(
              height: 64,
              child: Center(
                child: busy
                    ? const Row(
                        mainAxisSize: MainAxisSize.min,
                        children: [
                          SizedBox(
                              width: 20,
                              height: 20,
                              child: CircularProgressIndicator(strokeWidth: 2.5, color: Colors.white)),
                          SizedBox(width: 12),
                          Text('LINKING …',
                              style: TextStyle(
                                  fontSize: 20, fontWeight: FontWeight.w800, letterSpacing: 2, color: Colors.white)),
                        ],
                      )
                    : Row(
                        mainAxisSize: MainAxisSize.min,
                        children: [
                          Icon(active ? Icons.check_circle_rounded : Icons.celebration_rounded, color: Colors.white),
                          const SizedBox(width: 12),
                          Text(active ? 'PARTY ON' : 'PARTY',
                              style: const TextStyle(
                                  fontSize: 22, fontWeight: FontWeight.w800, letterSpacing: 3, color: Colors.white)),
                        ],
                      ),
              ),
            ),
          ),
        ),
    );
  }
}
