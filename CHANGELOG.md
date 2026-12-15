## 4.1.107

### Bug Fixes

* **ios:** a start that iOS refuses in the background falls back to a mixable audio session. iOS makes a non-mixable
  session active from the background only for the Now Playing app ("cannot interrupt others"). When a song played by
  a web page in the same app came first, the page's WebKit process held Now Playing, so the local file that followed
  with the app in the background loaded and stayed silent at 0:00 until the app was opened. The fallback applies only
  while the app is not active and no other audio (a call, another app) is playing; the player takes the configured
  session back, and with it Now Playing, as soon as the app is active again.
* **ios:** after a song played by a web page of the app, iOS can refuse in the background even the category change
  (`setCategory` fails with -12981 "Invalid parameter", reported as -50), so the start stopped before any activation
  and the fallback above was never reached. A refused category change in the background now goes to the mixable
  session too. When the app leaves the foreground while someone else's non-mixable audio plays (such as that page) and
  the player wants none, the idle session gets the mixable category right away, while iOS still accepts the change.
  The category is no longer set again in the background when it is already in place. Each refused call is logged
  with its name and error code.

## 4.1.103

### Bug Fixes

* **android:** under the strict focus contract (`android.strictAudioFocus`) only the real call modes (ringtone, in
  call, in communication, call screening, call redirect, communication redirect) refuse a start while the focus is
  lent out. The assistant's conversation mode (7, `MODE_ASSISTANT_CONVERSATION`) used to count as a call: a song the
  driver asked Gemini for in Android Auto loaded but stayed PAUSED, Gemini answered "Something went wrong" after
  10 s, and the song started only when Gemini released the focus (about 19 s after the request).

## 4.1.101

### Bug Fixes

* **android:** the placeholder player that `MusicService.onCreate` builds for the MediaSession gets one
  `MetadataRenderer` instead of the default renderers (MediaCodec audio and video, the video frame-release helper and
  its VSync thread, text, image, camera motion). Building those on the main thread of a cold start that no JS asked
  for (a controller bind, a media button) ran low-end Android TV boxes out of time ("Executing service
  MusicService" ANRs inside `ExoPlayer.Builder.build()`).
* **android:** until `setupPlayer()` the session refuses media a controller hands over with a URI
  (`onAddMediaItems`): the placeholder renders nothing, and the player swap dropped it anyway. The play request still
  reaches JS (`onSetMediaItems` records it first).

## 4.1.100

### Features

* **android, ios:** `prepareUpcomingTrack(track, expectedOutgoingMediaId, expectedOutgoingUrl)` prepares the next track
  silently on the idle crossfade player (AVPlayer wrapper on iOS, ExoPlayer on Android), `promotePreparedTrack(id,
  expectedIncomingMediaId, expectedIncomingUrl)` makes it the current track, held paused, when everything it was staged
  against still holds, and `cancelUpcomingTrack(id)` drops it. Every failed check answers "not staged" / "not promoted"
  and the caller loads as before. Requires the `crossfade` player option (two players). On Android a promotion leaves
  the notification heart to the app (`updateOptions` `heartState`). Measured on Android in Android Auto (Pixel 6a):
  skip to sound 0.43-0.74 s, was 1.1-1.8 s. Until now shipped only as the apps' patch-package patch.

### Bug Fixes

* **android:** a request to play that comes before JS can hear it (a car or a headset with the app closed) is kept
  until JS claims it.
* **android:** a metadata repaint of the current track (`updateNowPlayingMetadata`) keeps its mediaId; it came out with
  a random one until the next load.

## 4.1.98

### Bug Fixes

* **ios:** while no video view is on screen (in a window, with the app in the foreground) both players hold an HLS stream
  to a 427×427 box through `preferredMaximumResolution`, so a master whose every variant carries video is not fetched at
  full video size in audio mode or in the background: a song that left video mode used to keep its 720p (2.6 Mbit/s).
  The box is the 240p rung in any orientation, where the ~128 kbit/s AAC audio group starts; the 144p variants carry
  only the ~48 kbit/s HE-AAC group. A limit on resolution, not on bit rate, so an audio-only master keeps its best audio.
  A video view coming on screen lifts the hold on the current and the preloaded item. A view that is mounted but hidden
  counts as on screen: unmount it when no video is shown (124ckhdfxrp).

## 4.1.97

### Bug Fixes

* **android:** without `android.strictAudioFocus`, READY asks for the audio focus whatever `playWhenReady`, exactly as
  4.1.95. 4.1.96 made a track prepared paused not ask on every contract; an app preparing this player paused for a
  handover from another output (Lyra's warm handover from the embed WebView) reads that output stopping after READY as
  this player having taken the focus, so a stop by another app was read that way too and the handover's play took the
  audio back from it. Under the strict contract a track prepared paused still does not take the focus (124ckhdfyqe).
* **android:** `getPlaybackState()` also returns `audioFocus` ("held", "lent" during a transient loss, "none"), so an
  app can tell whether the player holds the focus (124ckhdfyqe).

## 4.1.96

### Bug Fixes

* **android:** `android.strictAudioFocus` (updateOptions, opt-in, with autoHandleInterruptions off): a start while a
  call is up does not happen. The focus request was refused and ignored, and the music came out over the call; now the
  player stays paused and emits `RemoteDuck` with `denied: true`. The request accepts a delayed gain (Android 8+), so
  the call ends with `AUDIOFOCUS_GAIN` (`paused: false`) even after an error or a stop took the player out of the focus
  stack; `permanent` is true only when nothing will come back. Outside a call a refused request still starts (Android
  15 refuses the focus to a background app before media3 promotes its service), and a start while a transient loss has
  the focus lent out never asks for it, so an automatic start cannot take it from a voice note (124ckhdfyqe).
* **android:** with `strictAudioFocus`, a transient loss pauses a track meant to play also while it is still buffering
  (`isPlaying` false): it used to start over the call as soon as its data arrived. `RemoteDuck` carries
  `playWhenReady`, read before the pause, so the app can resume after the call a track that was still loading
  (124ckhdfyqe).
* **android:** READY asks for the focus only when the player is about to play: a track prepared paused (restored at
  launch, loaded behind a pause) no longer stops whatever else was playing (124ckhdfyqe).

## 4.1.95

### Bug Fixes

* **android:** Play after a permanent audio-focus loss (another music app, a video, an ad) asks for the focus again.
  The focus was requested only on the way into READY, which a resume from pause never goes through, so the app played
  without the focus, over every other app, and never paused for one again. With autoHandleInterruptions off, entering
  PLAYING without the focus now requests it; stop() gives it back like IDLE and ERROR; whatever ends the focus also
  ends a duck, which a permanent loss, a stop, or a transient loss on top of a duck used to leave at a fifth of the
  volume (124ckhdfxy6).

## 4.1.94

### Bug Fixes

* **android:** with no video on screen the player holds a stream to its smallest video rendition. A stream that is an
  HLS master whose every variant carries video played at its best variant in audio mode (~4.8 Mbit/s for a song on a
  Pixel 6a), so a mobile link that could not keep up stopped to buffer again and again; it now takes ~131 kbit/s.
  The cap lifts when the video view comes on screen, without restarting the audio. The surface moves to the player
  that takes over at a crossfade, a hidden window (Home, lock screen) counts as off screen, and a rebuilt player gets
  the views back (124ckhdfxrp).

## 4.1.93

### Bug Fixes

* **equalizer:** a change of level or preset (EQ bands, bass boost, loudness) moves the filters sample by sample over
  ~3 ms, carried across buffers, instead of in one step at the start of each buffer. On iOS a large jump left a step
  of ~27 LSB at every buffer boundary (up to ~19,800 LSB when loudness went back to 0, ~6,600 on an EQ +12 → −12
  preset change); on Android the coefficients moved 0.8% per buffer, so a slider took ~3 s to be heard in full and
  small buffers clicked. A 0 dB filter is now an exact pass-through, so smoothing toward it no longer sweeps the
  filter through odd shapes. All of these are now at the level of the music (124ckhdfxr6).
* **equalizer (iOS):** balance smooths each channel's gain instead of the balance value, so moving it across the
  centre no longer leaves a residual at the corner of the pan law; the gain for any balance is unchanged. A level or
  preset change no longer allocates memory on the render thread (124ckhdfxr6).
* **equalizer (Android):** the audio thread reads each effect's target once per buffer, so both channels follow
  the same change when a slider moves mid-buffer (124ckhdfxr6).

## 4.1.92

### Bug Fixes

* **equalizer (Android):** switching one effect (EQ, bass boost, loudness, virtualizer) on or off while others keep
  playing fades it over ~10 ms instead of cutting its filter in or out at a buffer boundary (up to ~1,900 LSB of
  second difference on a bass-heavy test signal, now at the level of the music). An effect switched back on fades in
  at the level its slider shows, not from the coefficients it was last left with. The virtualizer level follows its
  slider smoothly. The per-effect fades and the 4.1.91 bypass crossfade use an S-curve (124ckhdfxr6).
* **equalizer (iOS):** the same fixes as Android 4.1.91 and above. At the end of the bypass tail the chain is
  crossfaded into the dry signal instead of switched, switching an effect on from bypass fades the chain in, and
  each effect fades when it is switched while others play (up to ~3,100 LSB before). The virtualizer level and the
  balance follow their settings smoothly (a balance step jumped by up to ~3,900 LSB). The render callback no longer
  allocates memory (it did at least once per callback) or waits for the parameter lock (124ckhdfxr6).

## 4.1.91

### Bug Fixes

* **equalizer:** turning every effect off no longer ends with a step: at the end of the ~100 ms tail the chain's
  output is crossfaded into the dry signal over ~10 ms (across buffers, whatever their size) instead of switching at
  once, and switching an effect on from bypass, or back on halfway through, fades the chain back in the same way.
  Before, the switch jumped by whatever the chain still changed (up to ~2,700 LSB on a 20 Hz tone) (124ckhdfxr6).

## 4.1.90

4.1.89 was never published on npm: its changes arrive with this version.

### Bug Fixes

* **android:** after a `startForegroundService()` from the background, the placeholder fallback stays armed until
  media3 has actually promoted the service. It used to be cancelled at the first `onUpdateNotification`, but media3
  exits without promoting when there is nothing to show yet (content still loading) and otherwise promotes later:
  the system then killed the app with "Context.startForegroundService() did not then call
  Service.startForeground()" (124ckhdfxr3). The fallback is armed once per start (keeping the first deadline),
  stands down as soon as the promotion is seen, and is also armed for play keys while the app is in the
  foreground. A host app that starts the service with `startForegroundService()` (e.g. a widget) should use
  `MusicService.ACTION_FOREGROUND_START` (`com.doublesymmetry.trackplayer.FOREGROUND_START`) as the intent action.
* **equalizer:** the ~3 ms fade after a flush is applied before the limiter's look-ahead (before, it ran out on
  zeros and the first sample came out at 50-100%). A flush right after a drain (speed or skip-silence change,
  same-format reconfiguration) no longer resets anything and doesn't cut audio. The new format is applied at the
  `flush()`, as the media3 contract requires. Bass boost and loudness are recomputed for the new sample rate even
  while off, and turning them on ramps in gradually (124ckhdfxr6).

## 4.1.89

### Bug Fixes

* **android:** `MusicService` si promuove a foreground service anche dal background quando un
  altro foreground service dell'app tiene gia' il processo (caso 3c di `onUpdateNotification`).
  Android lo consente (capability BFSL a `PROCESS_STATE_FOREGROUND_SERVICE`); serve al passaggio
  embed -> direct a schermo spento, dove il servizio media dell'embed tiene il processo finche'
  TrackPlayer non ha il suo. Prima il servizio non poteva mai prendere il foreground e Android
  congelava l'app ("la musica si ferma dopo una o due canzoni a schermo spento"). L'importanza
  del processo si legge solo quando media3 chiede il foreground (86cb7db4z).
* **android:** sui TV (leanback) niente risveglio dell'activity alla connessione di un controller.
* **equalizer:** reset dello stato a ogni flush (niente "tsk" a inizio brano, fade-in di ~3 ms);
  bass boost 0-12 dB invece di 6-24 dB.

## 4.1.88

### Bug Fixes

* **android:** ogni MediaSession ricostruita dopo la prima ha un id proprio (`trackplayer.<n>`).
  media3 registra l'id prima di costruire la sessione e non lo libera se la costruzione fallisce;
  un rebuild fallito dentro `onGetSession` (che media3 inghiotte) lasciava occupato l'id "" e il
  `MusicService.onCreate` successivo moriva con "Session ID must be unique" (Lyra vc 78).
  I rebuild falliti sono distanziati (2 s) e abbandonati dopo 3 fallimenti per istanza del
  servizio; nel frattempo `onGetSession` risponde null invece di una sessione rilasciata.
* **android:** i placeholder ExoPlayer condividono un solo thread di playback (un
  `PlaybackLooperProvider` a conteggio di riferimenti, che si chiude con l'ultimo): un
  placeholder sopravvissuto al servizio non costa piu' un thread (OOM in pthread_create sui box
  Android TV di eSound, vc 836-843). Timber pianta il DebugTree una sola volta per processo.

## 4.1.87

### Features

* **crossfade:** curve equal-power al posto delle rampe lineari, su iOS e Android. Il volume e'
  un'ampiezza lineare e due brani diversi si sommano in potenza: con 1-t e t a meta' dissolvenza
  restava meta' della potenza, un calo di ~3 dB udibile in ogni transizione. Con cos/sin la
  potenza resta costante per tutta la dissolvenza.
* **crossfade:** nuovo `getTrailingSilenceMs()`: da quanti ms l'audio del brano in riproduzione e'
  in silenzio continuo (picco sotto -48 dBFS), -1 se non si sa. Misurato sul PCM decodificato,
  prima del guadagno di normalizzazione: Android nel `GainAudioProcessor` (vale per ogni
  sorgente, HLS compreso), iOS nel tap di processing, azzerato a ogni seek. Serve a far partire
  il crossfade dove la musica finisce davvero, non N secondi prima della fine del file.

### Bug Fixes

* **android:** il placeholder ExoPlayer viene rilasciato anche quando il servizio muore senza
  essere mai stato configurato (bind in background, la maggior parte degli avvii su Android TV).
  Prima ognuno lasciava un thread "ExoPlayer:Playback": le build TV di eSound morivano con
  OutOfMemoryError a ~240 thread. (Era gia' in 4.1.86, mai pubblicata.)

## 4.1.86

### Bug Fixes

* **android:** il play/pausa della notifica funziona a ogni tocco, non solo al primo. I pulsanti
  della notifica di media3 (`DefaultActionFactory`) mandano `KeyEvent(ACTION_DOWN, keyCode)`, con
  `downTime` ed `eventTime` a 0 su ogni tocco: il filtro dei doppioni della 4.1.82 li confrontava
  con la pressione precedente e scartava ogni tocco dopo il primo, finche' il servizio non
  ripartiva. Colpiti Android 7-12, dove i controlli multimediali di sistema usano i pulsanti della
  notifica, e le skin OEM che fanno lo stesso piu' in alto; successiva e precedente funzionavano
  perche' mandano keycode dedicati. Ora una pressione senza timestamp fa play/pausa subito, come
  fa media3 col suo controller della notifica, e l'unico doppione possibile (lo stesso Intent che
  il primo `super.onStartCommand` passa alla sessione) si riconosce dall'istanza del KeyEvent.
  Auricolari e Bluetooth restano come prima: filtro sui timestamp e conteggio dei tocchi.

## 4.1.85

### Bug Fixes

* **android:** Android Auto non resta piu' su "No items" dopo un avvio a freddo. `onGetChildren`
  rispondeva subito col nodo in memoria, ma quando e' l'auto ad avviare l'app il nodo lo costruisce
  il JS, che parte dopo, e l'evento di browse emesso in quel momento non ha listener: l'auto teneva
  la lista vuota per sempre (motivo del rifiuto Play "the content of your application is not able
  to load"). Un nodo non ancora costruito resta in attesa di `setBrowseTree` (al massimo 15s) e
  l'evento viene riemesso quando il JS ascolta, poi a 2,5s e 6s, e a 12s con `final: true`: con l'app
  avviata dall'auto i timer JS non girano, quindi i tentativi li deve fare il servizio.
* **android:** nuovo `setBrowseError(code, message, actionLabel)`: l'errore di piattaforma che
  Android Auto mostra al posto dell'albero (`authenticationExpired` / `premiumAccountRequired`),
  con l'azione che apre l'app sul telefono. Vale solo finche' un'auto e' collegata, perche' Android
  Auto legge la sessione di piattaforma, condivisa col telefono.
* **android:** niente crash su una lista di media item vuota; `setSearchResults` rifiuta prima che
  il servizio sia collegato.

## 4.1.84

### Bug Fixes

* **android:** fermare il servizio mentre il sistema aspetta ancora la sua `startForeground()` non
  e' un timeout, e' un crash — e finora lo era. In AOSP (`ActiveServices.bringDownServiceLocked`)
  un servizio portato giu' con `fgRequired` ancora vero manda `SERVICE_FOREGROUND_CRASH_MSG`:
  su Android 8-11 arriva come `RemoteServiceException` nuda da `ActivityThread$H.handleMessage`
  ("Context.startForegroundService() did not then call Service.startForeground()"), da Android 12
  come `ForegroundServiceDidNotStartInTimeException`. Il timeout vero e proprio, invece, e' solo un
  ANR: il crash e' sempre uno stop arrivato prima. A fermarci presto sono chiamanti ordinari — il
  task headless che finisce, `onTaskRemoved`, e il `pauseAllPlayersAndStopSelf()` di media3 — e il
  segnaposto della 4.1.80 non copriva nessuno dei tre, perche' arriva dopo 3s mentre la decisione la
  prende system_server nel momento dello stop (quindi `onDestroy` e' gia' tardi). Ora il servizio
  tiene il conto di una promozione dovuta e la salda prima di ogni stop: `startForeground()` col
  segnaposto e subito `stopForeground(REMOVE)`, invisibile all'utente e legale su ogni versione
  perche' e' il sistema ad averla chiesta. `Service.stopSelf()` e' final, quindi l'aggancio sta sui
  chiamanti: il nuovo hook `onBeforeStopSelf()` di `HeadlessJsMediaService`, l'override di
  `pauseAllPlayersAndStopSelf()` e la riga in `onTaskRemoved`.

## 4.1.83

### Bug Fixes

* **android:** Android Auto non mette piu' in pausa la musica a meta' brano cinque minuti dopo
  l'ultimo tocco sullo schermo dell'auto. Android Auto manda i comandi di trasporto dal percorso
  legacy di MediaSessionCompat, e media3 tiene un controller legacy solo fino a 5 minuti dopo il suo
  ultimo comando (`DEFAULT_CONNECTION_TIMEOUT_MS` in `MediaSessionLegacyStub`): poi lo scarta e
  chiama `onDisconnected`, con l'auto ancora collegata. Dalla 4.1.73 quel callback veniva inoltrato a
  JS come disconnessione dell'auto, e l'app metteva in pausa; premendo play si armavano altri cinque
  minuti. Ora il callback cede a `AutoConnectionDetector`: finche' il rilevatore vede l'auto, un
  controller che se ne va non e' una disconnessione. Il paracadute resta dove serve, cioe' quando il
  rilevatore non sta osservando nulla.

## 4.1.82

### Bug Fixes

* **android:** il pulsante di un auricolare cablato (e di quasi ogni earbud Bluetooth) torna a
  funzionare quando l'app non tiene l'audio dentro questo player. `KEYCODE_MEDIA_PLAY_PAUSE` e
  `KEYCODE_HEADSETHOOK` venivano lasciati non consumati apposta, perche' fosse media3 ad applicare
  la sua traduzione 1/2/3 tap in play-pause / successiva / precedente. Quella delega pero' regge
  solo se a suonare e' il player di media3: un'app che tiene la riproduzione altrove — una WebView
  con la sua media session, per dire — lascia questo ExoPlayer fermo su una timeline vuota, dove
  `COMMAND_SEEK_TO_NEXT` non e' disponibile e il comando viene scartato senza un suono. Risultato
  misurato su un Pixel 6a: i tasti dedicati arrivavano, il pulsante dell'auricolare non faceva
  assolutamente niente, ne' singolo ne' doppio. Ora i tap li conta il servizio ed emette gli stessi
  eventi JS dei tasti dedicati, cosi' l'azione arriva dove la riproduzione sta davvero. La finestra
  e' quella di media3, quindi al tatto non cambia nulla, e su leanback non si conta — come non
  conta media3.

## 4.1.81

### Bug Fixes

* **android:** il segnaposto non si ritira piu' mentre la musica sta suonando. La guardia di
  `retirePlaceholder`, introdotta in 4.1.80, non chiedeva quello che il suo commento dichiarava:
  `isPlaybackOngoing()` non significa "sta suonando", legge
  `MediaNotificationManager.isStartedInForeground` di media3, cioe' "media3 ha promosso il
  servizio". Le due domande divergono esattamente nel caso per cui questo meccanismo esiste —
  media3 che RIFIUTA di promuovere con l'app in background: li' l'audio esce sotto il nostro
  segnaposto con il flag di media3 ancora falso, e dieci secondi dopo il segnaposto si ritirava a
  meta' canzone. Un servizio in background che perde lo stato di foreground e' un servizio che il
  sistema puo' uccidere: l'utente sente la riproduzione fermarsi e deve ripremere play. La guardia
  ora interroga anche il player, con `playWhenReady` accanto a `isPlaying` perche' fra due tracce
  il player bufferizza e non e' ancora "playing" mentre l'intenzione di suonare non e' cambiata —
  col solo `isPlaying` una normale transizione verrebbe letta come silenzio.

## 4.1.80

### Bug Fixes

* **android:** il servizio ora onora la scadenza di startForeground() per QUALSIASI avvio, non
  solo per i tasti multimediali. Il sistema apre la finestra di 5s a ogni
  `Context.startForegroundService()`, e il tasto multimediale e' solo uno dei chiamanti: la usano
  anche il `MediaNotificationManager` di media3, la connessione di un controller e il codice
  dell'app ospite (un widget, un task headless). Il watchdog si armava soltanto su
  `ACTION_MEDIA_BUTTON`, quindi per tutti gli altri non veniva chiamato `startForeground()` e il
  sistema segnalava "Context.startForegroundService() did not then call Service.startForeground()"
  — il singolo ANR piu' grosso dell'app maggiore che usa questo modulo: 3.709 utenti in 7 giorni,
  col main thread fermo in `nativePollOnce`, non bloccato: mai sollecitato a promuovere.
  Riprodotto e verificato su Pixel 6a (Android 17) con
  `am start-foreground-service`: prima `startForegroundCount=0`, dopo promozione a +3,0s e
  `startForegroundCount=1`.
* **android:** il placeholder si ritira da solo. Esiste solo per soddisfare la scadenza del
  sistema; se dopo 10s non e' partito nulla viene rimosso, invece di lasciare una notifica
  perenne per un player che non suona. Tocca solo il placeholder che abbiamo messo noi
  (`placeholderStanding`), mai una notifica di media3 — che ne mostra una anche a player fermo.

## 4.1.79

### Bug Fixes

* **android:** l'aggiornamento della copertina non uccide piu' l'app in
  background. media3 carica l'artwork della notifica in modo asincrono e, quando
  il bitmap arriva, chiama `Context.startForegroundService()` da un callback
  differito sul main looper. Quella strada NON passa da `onUpdateNotification`,
  quindi il try/catch che c'era non l'ha mai vista, e media3 1.8.0 non la
  protegge ne' la instrada su `onForegroundServiceStartNotAllowedException`. Se
  l'app era passata in background tra la richiesta dell'artwork e il suo arrivo,
  la promozione e' illegale e il processo muore — per un aggiornamento di
  copertina. Ora il provider della notifica e' avvolto da
  `ForegroundSafeNotificationProvider`, che assorbe il rifiuto e lascia la
  notifica non promossa: e' lo stato su cui il sistema ha appena insistito. E'
  il caso 3b descritto da tempo nel commento di `onUpdateNotification`, che
  finora era diagnosticato ma non chiuso.
* **android:** `onServiceConnected` non fa piu' un cast duro del binder. Se il
  pacchetto viene sostituito sotto un processo vivo il sistema puo' restituire
  un proxy al servizio uscente, che non e' un `MusicBinder`: il cast lanciava
  `ClassCastException` dentro la coroutine, dove niente la prendeva. Ora
  `setupPlayer` fallisce in modo pulito e l'app puo' riprovare.

## 4.1.78

### Bug Fixes

* **ios:** `pauseAtEndOfMediaItems` si chiede, non si eredita aggiornando. La
  4.1.77 lo ha acceso di default su iOS; e' il comportamento giusto (lo stesso
  di Android) ma sposta su iOS la responsabilita' della transizione sul JS, e se
  il JS manca la fine di un item la coda si ferma invece di essere coperta
  dall'avanzamento nativo. Finche' non e' stato guardato su un dispositivo, il
  default torna `false` e l'app lo chiede esplicitamente con
  `setupPlayer({ pauseAtEndOfMediaItems: true })`. Acceso, si comporta come la
  4.1.77. Restano attivi `notPlayableTrackActive` (4.1.76) e
  `pausedBecauseReachedEnd` quando la pausa e' davvero la fine di un item.

## 4.1.77

### Bug Fixes

* **ios:** il player non avanza piu' da solo a fine brano, come su Android.
  Su Android `pauseAtEndOfMediaItems` e' acceso e ogni transizione appartiene al
  JS, che risolve la sorgente del prossimo item e la ripassa con un `load()`; su
  iOS `AVWrapperItemDidPlayToEndTime` faceva `queue.next()` per conto suo. La
  finestra di coda nativa e' sincronizzata su entrambe le piattaforme, quindi il
  player camminava avanti da solo — a volte su un item la cui sorgente non e'
  ancora risolta, e sempre senza dirlo a core, che riconcilia un cambio di
  traccia nativo solo per Android Auto: la canzone sbagliata sotto i metadata
  giusti e una coda che non corrisponde piu' a cio' che suona. Ora si ferma
  sull'item finito e la pausa porta con se' `pausedBecauseReachedEnd: true`, il
  gemello di quello che media3 manda su Android — inviato SOLO quando e' vero,
  cosi' nessun'altra pausa cambia significato. Repeat-one tiene il suo loop
  nativo; il crossfade e' pilotato dal JS e non passa dalla fine dell'item.

## 4.1.76

### Bug Fixes

* **ios:** un item senza sorgente ferma la coda invece di avvisare il JS.
  `notPlayableTrackActive` su iOS non veniva emesso da nessuna parte: c'erano
  l'evento, l'helper `isTrackNotPlayable` e il listener, ma nessun punto che lo
  alzasse (solo il percorso manuale `setTrackPlayable`). Quando la coda nativa
  avanzava su un item che il JS non ha ancora risolto — `notPlayable`, url
  vuoto — l'item finiva dritto in AVPlayer, che non ha nulla da caricare, e la
  riproduzione moriva li' in silenzio: il JS ingoia apposta `playback-error` su
  una traccia senza sorgente, perche' il recupero deve arrivare da questo
  evento. Su Android l'evento e' alzato dai tre punti in cui un item non
  risolto puo' diventare corrente e il JS risponde con un `load()` della
  sorgente vera; qui bastava il punto in cui la coda cambia item corrente.
  Morde solo con l'app in background — in primo piano la sorgente viene
  risolta prima della transizione. Niente pause o stop, a differenza
  dell'auto-transition Android: l'item appena finito ha gia' fermato il
  wrapper, e lasciare intatto lo stato evita un `playWhenReady: false` spurio
  che il JS leggerebbe come fine di un item, avanzando la coda in corsa con
  l'evento stesso.

## 4.1.74

### Bug Fixes

* **android:** a reconnect resume no longer restarts the track from 0. `load()`
  unconditionally reset the active wrapper to this item's default position
  (`TIME_UNSET`) whenever the queue already held something at this index —
  correct for a genuine skip to a new track, wrong for the other caller of the
  same path: resuming after a network drop reloads the SAME track with a
  freshly re-resolved URL, and that reset raced the caller's own
  `seekTo(resumePosition)` with no guarantee the later call would win. `mediaId`
  is the stable content identity (never derived from the URL), so it tells the
  two cases apart; when it matches the item already at this index, the
  wrapper's own current position is captured before touching anything and
  reasserted in the same call that used to zero it. Measured on a Pixel 6a
  (eSound): a track that lost its connection at 93s came back playing from ~0
  before this fix, and from ~93s after it.

## 4.1.73

### Bug Fixes

* **android:** keep watching the car connection when there is no Activity. `AutoConnectionDetector`
  is the only thing that tells JS Android Auto went away (media3's `onDisconnected` fires far too
  late), and it observed `CarConnection.type` against `currentActivity as? LifecycleOwner`, from a
  throwaway instance built once in `MusicModule.initialize()`. With the service started headless by
  a controller connect there is no Activity, so nothing registered and nothing retried; once an
  Activity was destroyed, LiveData dropped the observer. The disconnect then never reached JS,
  nothing paused, and playback carried on rerouted to the phone speaker after every drive. The
  detector is now process-scoped and uses `observeForever`, with the React context refreshed on
  each install.
* **android:** re-enable `MediaLibrarySession.onDisconnected` as a late backstop for the above,
  restricted to Android Auto / Automotive controllers so the constant connect-disconnect churn of
  system UI and notification controllers cannot tear down a live car session.
* **android:** report `pausedBecauseBecameNoisy` on `PlaybackPlayWhenReadyChanged` — media3's
  `PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY`. The audio route disappearing is the one
  pause after which an audio-focus gain must not resume playback, and JS had no way to tell it
  apart from a call. Android counterpart of the iOS route-change handling added in 4.1.45.
* **ios:** tag the route-change duck with `routeLost: true`. The permanent duck raised for
  `.oldDeviceUnavailable` (4.1.45) was indistinguishable from the permanent duck of another app
  or Siri taking the audio for good, and the two call for opposite things on reconnect: playback
  the route interrupted may be resumed, playback somebody else took over may not. Same
  distinction `pausedBecauseBecameNoisy` draws on Android.

## 4.1.50

### Bug Fixes

* **android:** stop the MediaSession zombie-rebuild that pinned the CPU after task removal. When
  `appKilledPlaybackBehavior = StopPlaybackAndRemoveNotification` (or on onDestroy), a system
  MediaController reconnecting mid-teardown called `onGetSession()`, which rebuilt a released
  session on the fakePlayer in a dying service; controllers kept re-poking it, spinning the CPU
  (reported by Samsung AQA as "Excessive CPU", ticket P260630-07089). Added an `isShuttingDown`
  guard so `ensureMediaSession()` never resurrects the session during deliberate teardown, while
  keeping the 4.1.49 cold-start notification-recovery intact.

# [4.1.47](https://github.com/Spicy-Sparks/react-native-track-player/compare/v4.1.46...v4.1.47) (2026-06-19)

- **android:** fix headphone/earbud media buttons not skipping (and inconsistent double-tap-to-skip) on the single multifunction button. `MusicService.onMediaKeyEvent` used to consume `KEYCODE_MEDIA_PLAY_PAUSE` (returning `true`), which bypassed media3's built-in single/double/triple-tap → playPause/seekToNext/seekToPrevious detection — so any earbud/AVRCP device that sends `PLAY_PAUSE` (instead of dedicated `MEDIA_NEXT`/`MEDIA_PREVIOUS`) could not skip by double-tapping. `KEYCODE_MEDIA_PLAY_PAUSE` and `KEYCODE_HEADSETHOOK` are now passed through to `super.onMediaButtonEvent` so media3 applies the standard multi-tap mapping; the resulting play/next/previous still route back to JS via the forwarding player. Dedicated NEXT/PREVIOUS keys remain handled directly. iOS is unaffected (separate `MPRemoteCommandCenter` path).

# [4.1.45](https://github.com/Spicy-Sparks/react-native-track-player/compare/v4.1.44...v4.1.45) (2026-06-14)

- **ios:** pause playback when the active audio output disconnects (CarPlay / Bluetooth / headphones). For an output going away iOS posts an `AVAudioSession` route change with reason `.oldDeviceUnavailable` — not an interruption — so playback used to keep running on the built-in speaker (often muted when the phone is silenced), draining the battery and skipping through the queued tracks. It now pauses, mirroring Apple's guidance and the Android `AUDIOFOCUS_LOSS` behavior. Emitted as a permanent duck so JS pauses without auto-resuming on interruption-end. Auto-resume on reconnect is preserved — it flows through the separate `.newDeviceAvailable` → `RemotePlay(autoResume)` window, which is unchanged.

# [4.1.41](https://github.com/Spicy-Sparks/react-native-track-player/compare/v4.1.40...v4.1.41) (2026-06-04)

- **equalizer:** bypass the DC blocker and true-peak limiter when no effect actually modifies the signal (Android + iOS). The limiter (threshold −1 dBFS) used to run on every buffer whenever the EQ flag was on — and on iOS the native flag defaulted to `true` — so loud-mastered tracks were audibly compressed/distorted even with a flat EQ curve, most noticeably on full-range outputs (AirPods/headphones). A flat curve is now a bit-perfect passthrough; the limiter only engages when EQ gains, bass boost, loudness or virtualizer are really active.
- **equalizer (ios):** a short (~100 ms) smoothing tail keeps the chain processing after effects turn off so coefficients ramp to unity click-free before hard bypass; filter state is reset so the next activation starts clean. Same logic on Android.

# [4.1.40](https://github.com/Spicy-Sparks/react-native-track-player/compare/v4.1.39...v4.1.40) (2026-06-02)

- **crossfade:** finalize in-flight fade on pause/stop (Android + iOS) — a pause/stop during a crossfade now snaps the fade to its end state (incoming wrapper full volume + active, outgoing wrapper silenced + paused) instead of stopping only the active wrapper or freezing volumes mid-fade. Fixes "two songs play, pause stops only one".
- **crossfade (ios):** route togglePlaying() through class-level pause()/play() so lockscreen/headset/Control Center toggles during a crossfade stop all audio.
- **crossfade (ios):** pause the outgoing wrapper when the fade-out completes (was left at ~0 volume but still playing = second active player).
- **crossfade:** finalize in-flight fade on seek()/seekBy() (Android + iOS) so a mid-crossfade seek acts on a single coherent active wrapper.

# [4.1.1](https://github.com/doublesymmetry/react-native-track-player/compare/v4.1.0...v4.1.1) (2024-03-26)

- **RN:** Fixes an issue when using local assets in release builds

# [4.1.0](https://github.com/doublesymmetry/react-native-track-player/compare/v4.0.1...v4.1.0) (2024-03-25)

- **web:** First beta version of RNTP for web
- **RN:** Massively reduce npm package size
- **android:** Fix: add namespace to support gradle 8
- **android:** Improvement: add http headers to notification artwork request
- **android:** Improvement: use http data source for local urls
- **android:** Improvement: use SVGs for notification icons
- **android:** Improvement: specify key when returning key error
- **ios:** Improvement: improve internal use of playWhenReady to avoid issue where we'd load two tracks at once
- **ios:** Fix: return correct already intialized error code
- **ios:** Fix: avoid emitting empty common metadata
- **ios:** Fix: occasional crash due to attaching metadata output
- **ios:** Fix: sometimes progress bar would be broken after repeat

# [4.0.1](https://github.com/doublesymmetry/react-native-track-player/compare/v4.0.0...v4.0.1) (2023-10-31)

- **android:** Fix: notification dissapearing in background
- **android:** Allow overriding notification channel name and description

# [4.0.0](https://github.com/doublesymmetry/react-native-track-player/compare/v4.0.0-rc09...v4.0.0) (2023-10-20)

- **RN:** New metadata events have a new `metadata` property that contains the metadata that was received
- **android:** Fix: allow updating duration in notification metadata
- **ios:** Avoid prematurely activating audio session
- **android:** Fix: don't emit both PlaybackTrackChanged when queue ends (parity with iOS)
- **android:** Fix: allow progressUpdateEventInterval to be set to a decimal value (partial seconds)
- **android:** Support for setting grace period before stopForeground (defaults to 5 seconds)
- **ios:** Fix: updating rate will immediately reflect in control center
- **android** Fix: issue where loading a new track after end required seek to start
- **ios:** Fix: crash adding output when load is called too fast

# [4.0.0-rc09](https://github.com/doublesymmetry/react-native-track-player/compare/v4.0.0-rc08...v4.0.0-rc09) (2023-09-22)

- **RN:** useIsPlaying hook now takes into account `none` state
- **ios:** Fixes issue where rate was being reset to 1 on play
- **ios:** Deactivates session before activating on play to avoid issues when losing focus in some scenarios
- **RN:** Deprecated `Event.PlaybackMetadataReceived` and introduces three new events: [`Event.AudioChapterMetadataReceived`, `Event.AudioTimedMetadataReceived`, `Event.AudioCommonMetadataReceived`]
- **ios:** Change default pitch algorithm to `timeDomain` instead of `lowQualityZeroLatency`
- **android:** Fixes progress in notification for HLS audio

# [4.0.0-rc08](https://github.com/doublesymmetry/react-native-track-player/compare/v4.0.0-rc07...v4.0.0-rc08) (2023-09-07)

- **RN:** Undeprecate updateNowPlayingMetadata
- **android:** Restore notification image caching
- **RN:** Fix issue with updateOptions and local images
- **ios:** Activate session on play to avoid issues with background audio
- **ios:** Second fix for repeat mode
- **ios:** Correctly update control center progress when pausing/playing

# [4.0.0-rc07](https://github.com/doublesymmetry/react-native-track-player/compare/v4.0.0-rc06...v4.0.0-rc07) (2023-08-11)

- **ios:** Fix firing of `EventType.PlaybackQueueEnded` (fixes #2038)
- **android:** Avoid emitting track changed when replaying the same track
- **android:** Fixed a regression where `reset()` wasn't clearing notification properly
- **android:** Resolved a where the update metadata method was not working

# [4.0.0-rc06](https://github.com/doublesymmetry/react-native-track-player/compare/v4.0.0-rc05...v4.0.0-rc06) (2023-07-25)

- **ios:** Fix iOS not repeating track in RepeatMode.Track
- **RN:** Improve types on asset types
- **android:** Fix foreground issues and notification item
- **ios** Fix race conditions in player property setting
- **android:** Improve notification updates when spamming notification buttons
- **android** Fix AudioPlayerState.IDLE when queue emptied
- **android** Improve metadata handling

# [4.0.0-rc05](https://github.com/doublesymmetry/react-native-track-player/compare/v4.0.0-rc04...v4.0.0-rc05) (2023-06-26)

- **ios:** Fix crash on getting current item
- **android:** Improve preciseness of seeking
- **android:** Improve handling of service foregrounding

# [4.0.0-rc03](https://github.com/doublesymmetry/react-native-track-player/compare/v4.0.0-rc02...v4.0.0-rc03) (2023-03-28)

- **android:** Fixes compilation issue due to uses of Lifecycle (updates kotlin gradle plugin)

# [4.0.0-rc02](https://github.com/doublesymmetry/react-native-track-player/compare/v4.0.0-rc01...v4.0.0-rc02) (2023-03-27)

### Bug Fixes

- **android:** Fix ANR crashes ([#1974](https://github.com/doublesymmetry/react-native-track-player/issues/1974)) ([b70fbd7](https://github.com/doublesymmetry/react-native-track-player/commit/b70fbd7663921855f799a60083ca4522e913e6f8)
- **android:** Fix removeUpcomingItems ([#67](https://github.com/doublesymmetry/KotlinAudior/issues/67))
- **android:** Notification fixes

- **ios:** Fix removing items from queue other than the current track ([#41](https://github.com/doublesymmetry/SwiftAudioEx/issues/41))
- **ios:** Fix player state not becoming paused after loading ([#46](https://github.com/doublesymmetry/SwiftAudioEx/issues/46))
- **ios:** Fix current item not being updated when removing items from queue ([#45](https://github.com/doublesymmetry/SwiftAudioEx/issues/45))
- **ios:** Avoid calling onSkippedToSameCurrentItem when track before is removed ([#45](https://github.com/doublesymmetry/SwiftAudioEx/issues/45))

# [4.0.0-rc01](https://github.com/doublesymmetry/react-native-track-player/compare/v3.2.0...v4.0.0-rc01) (2023-03-14)

### Bug Fixes

- **android:** add deep link back ([#1872](https://github.com/doublesymmetry/react-native-track-player/issues/1872)) ([9c227fa](https://github.com/doublesymmetry/react-native-track-player/commit/9c227fa7e0748d3d43dba435ee284e01e18de9bc))
- **android:** fix handling of seek capability ([#1938](https://github.com/doublesymmetry/react-native-track-player/issues/1938)) ([166aa0d](https://github.com/doublesymmetry/react-native-track-player/commit/166aa0d2d4ee7d213d4a41e496592f20e4bbbede))
- **android:** resolve problem with StopPlaybackAndRemoveNotification not working on subsequent exists ([#1762](https://github.com/doublesymmetry/react-native-track-player/issues/1762)) ([e742959](https://github.com/doublesymmetry/react-native-track-player/commit/e742959cc1d697d69daeade39830155bce2ccde7))
- **android:** use “none” instead of “idle” for none state ([#1924](https://github.com/doublesymmetry/react-native-track-player/issues/1924)) ([e125045](https://github.com/doublesymmetry/react-native-track-player/commit/e125045106ad3db125a09dc60dab2acc3334f01c))
- clears queue on iOS when you call reset() ([#1900](https://github.com/doublesymmetry/react-native-track-player/issues/1900)) ([e3c670a](https://github.com/doublesymmetry/react-native-track-player/commit/e3c670a822488565b923300be76e70a8c492fec4))
- **hooks:** updates setting initial playback state in usePlaybackState hook ([417f3c4](https://github.com/doublesymmetry/react-native-track-player/commit/417f3c4cdf26c2db8551eeae6f84eed69f532e77)), closes [#1931](https://github.com/doublesymmetry/react-native-track-player/issues/1931)
- **ios:** emit state passed to handleAudioPlayerStateChange ([#1928](https://github.com/doublesymmetry/react-native-track-player/issues/1928)) ([a65fdcd](https://github.com/doublesymmetry/react-native-track-player/commit/a65fdcd5f913e20ffcdf45bb1d814d51ffe255ae))
- **ios:** prevents overwriting of forward/backward secs ([#1855](https://github.com/doublesymmetry/react-native-track-player/issues/1855)) ([fb594c7](https://github.com/doublesymmetry/react-native-track-player/commit/fb594c77b2f80ecf90995893c0158cc8cd11baa0)), closes [#1853](https://github.com/doublesymmetry/react-native-track-player/issues/1853)

# [3.2.0](https://github.com/doublesymmetry/react-native-track-player/compare/v3.1.0...v3.2.0) (2022-09-23)

### Bug Fixes

- **android, events:** properly intercept and fire remote playback events ([#1668](https://github.com/doublesymmetry/react-native-track-player/issues/1668)) ([9ed308c](https://github.com/doublesymmetry/react-native-track-player/commit/9ed308c2a8f5bbd4ab69df01a7cfb86047960538))
- **android:** fix state constants ([#1751](https://github.com/doublesymmetry/react-native-track-player/issues/1751)) ([7215e64](https://github.com/doublesymmetry/react-native-track-player/commit/7215e641615a1526e536d5f0e7bb6b0bb2b6d0f7))
- **example, ios:** remove Capability.Stop ([#1671](https://github.com/doublesymmetry/react-native-track-player/issues/1671)) ([49800ab](https://github.com/doublesymmetry/react-native-track-player/commit/49800ab81f9dbc34a136632a3c7623666e1ae95d))
- **hooks:** fix issues with excessive number of pending callbacks ([#1686](https://github.com/doublesymmetry/react-native-track-player/issues/1686)) ([1b5bb02](https://github.com/doublesymmetry/react-native-track-player/commit/1b5bb02bbe1457902949ebd9c29829ba4998eb07))
- **hooks:** fix useTrackPlayerEvents dependencies ([#1672](https://github.com/doublesymmetry/react-native-track-player/issues/1672)) ([f6229d6](https://github.com/doublesymmetry/react-native-track-player/commit/f6229d68c2cdb650b90c38fa47f7e40d0028dfee))
- **hooks:** useProgress & usePlayback hooks ([#1723](https://github.com/doublesymmetry/react-native-track-player/issues/1723)) ([31fa40a](https://github.com/doublesymmetry/react-native-track-player/commit/31fa40acafed2d4bb09a718e4c51879fb1c7e747))
- **ios, events:** fix an issue with PlaybackQueueEnded resulting from a race condition ([#1750](https://github.com/doublesymmetry/react-native-track-player/issues/1750)) ([e938c68](https://github.com/doublesymmetry/react-native-track-player/commit/e938c68a1968c8a0fa4aa1019d0343c04a427d60))
- **ios:** fix various issues in iOS by upgrading SwiftAudioEx ([#1738](https://github.com/doublesymmetry/react-native-track-player/issues/1738)) ([224c491](https://github.com/doublesymmetry/react-native-track-player/commit/224c4910e4c3fe2164ac1cbf0bb3f61810062d48))
- **ts:** add `null` to getCurrentTrack return type ([#1681](https://github.com/doublesymmetry/react-native-track-player/issues/1681)) ([096ec68](https://github.com/doublesymmetry/react-native-track-player/commit/096ec68bc0c3150f02c068ed20dd07f0ddf53e35))

### Features

- **android:** add back option to remove notification ([#1730](https://github.com/doublesymmetry/react-native-track-player/issues/1730)) ([82a5df9](https://github.com/doublesymmetry/react-native-track-player/commit/82a5df9ec62476b05bbef6f5d18ca9b0b801d298))
- **android:** add string values to State enum ([#1734](https://github.com/doublesymmetry/react-native-track-player/issues/1734)) ([bd48c2d](https://github.com/doublesymmetry/react-native-track-player/commit/bd48c2d6de2a56e0a96be8dd47bc316ea0dcd8cf)), closes [#1688](https://github.com/doublesymmetry/react-native-track-player/issues/1688)
- **android:** default the behavior to handle audio becoming noisy ([#1732](https://github.com/doublesymmetry/react-native-track-player/issues/1732)) ([dabf715](https://github.com/doublesymmetry/react-native-track-player/commit/dabf71566cba1cc9fba48899ad6be58e59a90212))
- **ios:** deprecate waitForBuffer ([#1695](https://github.com/doublesymmetry/react-native-track-player/issues/1695)) ([d277182](https://github.com/doublesymmetry/react-native-track-player/commit/d27718295cecc88886db2cbe96666c9c50d34b34))
- **ios:** improve disabling of playback-progress-updated ([#1706](https://github.com/doublesymmetry/react-native-track-player/issues/1706)) ([57de8b5](https://github.com/doublesymmetry/react-native-track-player/commit/57de8b5e12c05bed093a754474b2e4e0e8597578))

## 3.1.0 (18.08.22)

##### Enhancements

- Uses latest KotlinAudio which does not use ExoPlayer fork.
- Adds back support for bluetooth playback control.

##### Bug Fixes

- Fixes crash with `reset()` on Android.
- Removes `destroy()` on iOS - this was missed.
- Removes the `stop()` method -- use `pause()` instead.

## 3.0.0 (11.08.22)

We are changing how the audio service handles its lifecycle. Previously we had the stopWithApp bool that would try and stop the service when you remove the app from recents, but due to how Android handles foreground services the OS never stops the app process, as it's waiting for the foreground service to come back. We are embracing this and going with what other audio apps (Spotify, Soundcloud, Google Podcast etc.) are doing.

##### Enhancements

- Rewrite Android module in Kotlin and using KotlinAudio.
  [mpivchev](

##### Breaking

- stopWithApp turns into stoppingAppPausesPlayback
- `destroy()` is no longer available
-

##### Bug Fixes

- Fix crash with `reset()` on Android.
  [dcvz](https://github.com/dcvz)

## 2.1.3 (30.03.22)

##### Enhancements

- Add property `isLiveStream` to `Track` for correct display in iOS control center.
  [dcvz](https://github.com/dcvz)

- [iOS] Improve method documentation
  [alpha0010](https://github.com/alpha0010)

- [Android] Add isServiceRunning method
  [biomancer](https://github.com/biomancer)

##### Bug Fixes

- [iOS] Fix track loop crash in certain cases
  [mmmoussa](https://github.com/mmmoussa)

- [iOS] Fix seek after play
  [jspizziri](https://github.com/jspizziri)

- [Android] Support Android 12 devices
  [abhaydee](https://github.com/abhaydee)

- [iOS] Add method resolves promise with index
  [formula1](https://github.com/formula1)

- Fix getTrack return type
  [puckey](https://github.com/puckey)

- [iOS] Fix ambient session not working
  [grubicv](https://github.com/grubicv)

- [Android] Android 12 and higher bug fix
  [martin-richter-uk](https://github.com/martin-richter-uk)

- [iOS] Update SwiftAudioEx to 0.14.6 to avoid LICENSE warning
  [dcvz](https://github.com/dcvz)

- Make react-native-windows and optional peer dependency (#1324).
  [jspizziri](https://github.com/jspizziri)

## 2.1.2 (25.10.21)

##### Enhancements

- None.

##### Bug Fixes

- Update SwiftAudioEx - Fixes issues with flickering notifications + pause between loads

- Fix cyclic require warning regression
  [#1057](https://github.com/DoubleSymmetry/react-native-track-player/issues/1057)

- [ios] Fix `PlaybackQueueEnded` event to be called only when the track ends
  [#1243](https://github.com/DoubleSymmetry/react-native-track-player/issues/1243)

## 2.1.1 (25.09.21)

##### Enhancements

- [ios] Fix getCurrentTrack returns undefined instead of null
- [ios] Fix getTrack returning undefined instead of nil
- Fix an issue with next/previous in the control center stopping playing on iOS15

##### Bug Fixes

- None.

## 2.1.0 (16.09.21)

##### Enhancements

- None.

##### Bug Fixes

- Remove Support for iOS 10 & Support Xcode 13
  [dcvz](https://github.com/dcvz)
  [#1186](https://github.com/DoubleSymmetry/react-native-track-player/issues/1186)

  - **NOTE: Requires minimum deployment target to be updated to iOS 11.**

- Reset initialization on destroy
  [sreten-bild](https://github.com/sreten-bild)

- Fix `onTaskRemoved` NullPointerException
  [Markario](https://github.com/Markario)

## 2.0.3 (19.08.21)

##### Enhancements

- None.

##### Bug Fixes

- Fix `Event.PlaybackQueueEnded` firing on initialization on Android
  [dcvz](https://github.com/dcvz)
  [#1229](https://github.com/DoubleSymmetry/react-native-track-player/issues/1229)

- Make `useProgress` unmount aware.
  [lyswhut](https://github.com/lyswhut)

- Make `usePlaybackState` unmount aware.
  [dcvz](https://github.com/dcvz)

## 2.0.2 (15.08.21)

##### Enhancements

- Import SwiftAudioEx through podspec
  [dcvz](https://github.com/dcvz)

##### Bug Fixes

- `useProgress` hook should update while paused
  [dcvz](https://github.com/dcvz)

## 2.0.1 (11.08.21)

##### Enhancements

- None.

##### Bug Fixes

- Add `startForeground` to `onCreate`.
  [Bang9](https://github.com/Bang9)
  [#620](https://github.com/DoubleSymmetry/react-native-track-player/issues/620)
  [#524](https://github.com/DoubleSymmetry/react-native-track-player/issues/524)
  [#473](https://github.com/DoubleSymmetry/react-native-track-player/issues/473)
  [#391](https://github.com/DoubleSymmetry/react-native-track-player/issues/391)

- Fix compilation of Windows module.
  [dcvz](https://github.com/dcvz)

- Fix regression in updating artwork on `updateMetadata` and `updateNowPlayingMetadata`
  [dcvz](https://github.com/dcvz)
  [#662](https://github.com/DoubleSymmetry/react-native-track-player/issues/662#issuecomment-896370375)
