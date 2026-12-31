# How the app works

A short tour for contributors. For the vehicle side, see [byd-internals](byd-internals/README.md).

## The pieces

| Package | Role |
| --- | --- |
| `service/WheelKeyService` | The accessibility service. Catches the steering-wheel button and **hosts the conversation** (so it works with any app in front). Also owns the status banner |
| `service/StatusBanner` | A non-touchable overlay pill, built from plain views (Compose would need its own lifecycle inside a service) |
| `gemini/LiveConversationController` | The conversation state machine over the Gemini Live WebSocket |
| `gemini/GeminiLiveClient` | The wire protocol only: setup, audio frames, tool calls, events |
| `gemini/LiveClient` | What the conversation needs of a live session, whichever service is behind it, and `LiveClientSwitch`, which hands it the client of the service the user chose |
| `gemini/OpenRouterLiveClient` | The same session over OpenRouter's realtime API: the socket (`OpenRouterLiveClient`), the messages and one session's events (`OpenRouterRealtime`, `OpenRouterSession`), and the list of live models with the rule for which of them the app can use (`OpenRouterModels`) |
| `gemini/ConversationShared` | The system prompt, the tool list, and the dispatcher that routes a function call |
| `audio/` | Microphone and speaker I/O, end-of-speech detection, talk-over detection, and the headrest route (the headrest sound put on Interactive for a conversation), the exterior speaker (its switch helper, the navi-stream track and the synthesised sound effects), plus the voice channel (replies on the car's voice stream, the music dip, and the cabin-noise monitor that sets the reply's volume) |
| `vehicle/` | The command registry, the safety gate, the helper process, the read-only queries such as tyre pressure, and drive-mode switching (see byd-internals) |
| `memory/` | Short-term and long-term memory: the stores, the prompt text built from them, and the `remember` / `forget_memory` tools |
| `apps/`, `media/`, `navigation/` | The non-vehicle tools: open an app, close an app you installed, media keys, navigation. Also `CarApps`: the apps of the Install APK page of the settings, with the uninstall and the passenger-screen switch |
| `passenger/` | The passenger screen: the tool, the helper command that runs it as the shell user, and the parsing of what the system reports (apps, backlight, brightness) |
| `cluster/` | Experimental: the tool, helper command, parsing and the availability check for putting an app on the instrument cluster |
| `timer/` | Doing something after a delay: the running timers (`AssistantTimers`) and the two functions the model sets, lists and cancels them with (`SetTimerTool`, `RunningTimersTool`) |
| `routines/` | Several things under one name: what may be in one and how they are stored (`Routines`), running one (`RoutineRunner`), running those set for it as the driver gets in (`EntryRoutines`), the model's two functions (`RunRoutineTool`, `SaveRoutineTool`), and what every command and value is called on the screens (`CommandLabels`) |
| `commands/` | `CommandGuide`: what the *What you can say* page lists. The car's controls come from the registry; everything else has an entry, and `CommandGuideTest` fails when a function the assistant has is in neither |
| `wake/` | The wake word: reading a typed phrase into sounds (`WakePhrase`), the engine that listens for them (`WakeWordEngine`, sherpa-onnx) and the thread that feeds it the microphone (`WakeWordListener`) |
| `phone/` | The pairing with a phone: the page the car serves for typing an API key or sending an APK (`PhoneLink`, `PhoneLinkSession`, `PhonePages`), the few lines of HTTP under it (`LanHttpServer`), what keeps a key unreadable on the Wi-Fi (`OneTimePad`), the QR code (`QrCode`) and the install (`PhoneApkInstaller`) |
| `ui/` | The screens: home, the first-time setup (`OnboardingScreen`: a list of steps beside the current one, with Back/Skip/Next; the microphone and the Gemini key are required, the rest can be skipped), settings, about (Jetpack Compose). `ui/theme` is the one palette for the whole app; the settings are a list of groups (`SettingsCategory`) with the chosen group's page beside it (`SettingsScreen`, with one pane per group in `SettingsPanes*`) and a search over all of them; `ui/settings/SettingsComponents` holds the card/row/switch/stepper/dialog pieces those pages are built from; `ui/TapSound` gives Compose taps the system tap sound |
| `util/AppLanguage` | In-app language and layout direction |

## One conversation

The conversation runs a gate on the microphone with three positions:

- **OPEN** — the user's turn. Mic audio goes to the server. A local end-of-speech detector (a level threshold
  that follows the cabin noise) notices the pause early so the app can play the "got it" tone.
- **SILENT** — the user has finished. Zeros are sent instead of audio so the server's own voice detection hears
  the silence it needs. (Stopping the stream, or sending `audioStreamEnd`, to end a turn does **not** work: the
  server needs to hear silence.)
- **BLOCKED** — the assistant is answering. The mic is kept locally, not sent, and only watched for a
  talk-over.

When the model calls a function the turn completes **twice**: once when it hands over the call and again after
it has spoken the result. Only the second is the end of the exchange.

## Two services

The conversation is held with Google's own Live API unless the user chose OpenRouter (*Settings → Assistant → Service*, or the
setup's key step; `LiveService`). Each service has a key of its own (`SecureCredentials` keeps one for each), and nothing else
of the conversation changes: `LiveConversationController` talks to a `LiveClient` and gets the same `LiveEvent`s either way.

OpenRouter's realtime API (`wss://openrouter.ai/api/alpha/realtime?model=…`, in alpha) speaks the OpenAI Realtime events, which
it relays to OpenAI and translates for the other providers, Gemini Live among them. What differs from Google's API, and where it
is dealt with:

- **The model is chosen from a list.** `GET /api/alpha/realtime/models` lists every realtime model the key may use, which is
  more than the app can talk to (speech-to-text and text-to-speech models, models with a protocol of their own). A model is
  offered only if the list itself says it speaks these events, listens, answers aloud and takes `tools` (`OpenRouterModels.usable`):
  without function calls the assistant could talk but not operate the car. No table of model names is kept in the app.
- **Audio goes up at 24 kHz.** The microphone records at 16 kHz, which Google takes; some of OpenRouter's models take only
  24 kHz, so every chunk is brought to 24 kHz on the way out (`Pcm16kTo24k`). Replies come at 24 kHz from both.
- **A function call is handed over when its response has completed**, all the calls of one response together, and dropped if
  the response was cancelled because the user talked over it (`OpenRouterSession`). GPT-Realtime speaks a sentence and calls in
  the same response; Gemini only calls. After the results Google's models answer by themselves; every other model is asked to
  with `response.create`, once.
- **Settings are refused as a whole.** A model that does not have one of them refuses the lot, and says which. The user's
  transcript and the voice are the two the app can do without: the one named is dropped and the settings are sent again.
- **What OpenRouter does not have:** web search (a tool Google runs itself; the assistant is told it is not on offer rather
  than that it is switched off), Gemini's voices on any model but Google's, and the older text pipeline to fall back on
  (a failed start is said as it is). Most models do not send back what the user said, so the short-term memory then holds
  what was done and what the assistant answered, without the user's words.
- **A session takes longer to open** (OpenRouter checks the key, holds some credit, then reaches the model's own server): the
  setup may take 10 s there against 4 s for Google. A key with no credit, or one that may not use live voice, gets a message of
  its own (`FailureKind.NO_CREDIT`, `NO_LIVE_ACCESS`).

The events in `OpenRouterRealtimeTest` are what real sessions sent; `OpenRouterLiveClientTest` runs the socket code against a
server on the build machine; `OpenRouterLiveSmokeTest` holds a real conversation through OpenRouter and is skipped unless
`OPENROUTER_API_KEY` is set (it spends a cent or two of the key's credit).

## A phone on the same Wi-Fi

A key of 40 to 70 characters is slow to type on a head unit, and an APK cannot be typed at all. So for those two things the
car serves a page to a phone: `PhoneLink` puts up `LanHttpServer` (one request for each connection, a body only with a
length, nothing else) with a `PhoneLinkSession` that decides who may ask what, and the screen shows the page's address as a
QR code (`QrCode`, drawn by `QrImage`). The page itself is one file from `PhonePages`, in the app's language. It is up only
while its code is shown: the key dialog (setup and *Settings → Assistant*) and the *Install APK* page of the settings start it
and stop it.

- The page is at the car's address and a port of its own (`PhoneLink`: 8765 and 8766 for the two keys, 8767 for APKs, 8768 for a place, a
  free one when that is taken), with nothing after it, so the address can be typed. What a request needs is the session's
  six-digit code, in a header: the page has it from the fragment of the scanned address, or asks for it when the address was
  typed. A request also has to come from a local address and from the first device that came with the code, and five wrong
  codes end the session. All of that is in `PhoneLinkSession.handle`, which knows no sockets and no Android, so it is tested
  as it is.
- A key is combined on the phone with a pad that only the QR code carries, in the address's fragment (`OneTimePad`): the page
  is plain HTTP, and the key is not to cross the Wi-Fi as typed. The car undoes it and saves the key as the chosen service's.
- An APK is written to the app's storage, checked to be a package, and installed by `PhoneApkInstaller`: sent down the
  loopback ADB connection into the system's installer for the main user (`-r --user 0`), or handed to the car's own installer
  when there is no such connection. The app sends the file itself rather than naming it to the shell, because the shell may
  not read an app's folder on every Android (it may not on an Android 11 emulator). The page asks `status` once a second
  and shows how it ended.

- The same page of the settings, and the phone's page behind a button, list the apps on the car (`CarApps`: those with a
  launcher icon, which the manifest already lets the app see). An app the user installed can be uninstalled (`pm uninstall`
  over ADB, else the car's uninstaller) or enabled for the passenger screen's user (`pm install-existing --user 999`, read
  back with `pm list packages --user 999`, because the request says "installed" also when the car refused it). `CarApps`
  looks the package up again and refuses a system app or this app, whoever asks. On the phone the apps are tiles in a
  sheet over the page; their icons are fetched by the script with the code and shown from memory, since a picture named
  in the page could not send the code.

- A place comes as whatever was copied out of a maps app: `SharedPlaces` reads the links of Google Maps, Apple Maps and Waze, `geo:`
  links, coordinates and plain addresses, and `ShortLinks` finds out where a short link leads, from one maps service to
  another and nowhere else. Then it goes the way a spoken destination goes (`NavigationTool`), or into the favorite places.

What a stranger on the network can and cannot do is written out in [SECURITY.md](../SECURITY.md#the-pages-for-a-phone).

## The wake word

Saying a phrase can do what the steering-wheel button does. The engine is the open-vocabulary keyword spotter of
sherpa-onnx with its small Chinese and English model (`sherpa-onnx-kws-zipformer-zh-en-3M-2025-12-20`): a tiny speech
recogniser that only looks for the sounds it is told to, so the phrase is whatever the user types and no model is trained
for it. It was chosen by trying it: on recorded voices it heard "Hi BYD" every time, where the project's English-only model,
which works in pieces of words rather than sounds, did not hear "BYD" at all as typed and missed it one time in nine at
best when it was spelled out.

- `WakePhrase` turns the phrase into sounds when it is typed, and the sounds are what is kept: a word of the pronouncing
  dictionary that comes with the model is read as it says, a word without a vowel ("BYD") letter by letter, any other word
  by a few rules of English spelling, which the settings call a guess. Only Latin letters can be read.
- `WakeWordListener` runs one thread: it opens the microphone, feeds the engine a tenth of a second at a time, and reports
  the phrase to its host. The host is `WheelKeyService`, because that is what runs when the app is not on the screen; it
  answers by starting a conversation exactly as for a press. While the host is busy (a conversation, a broadcast, the
  button held) the listener lets go of the microphone. The service can be replaced by the system with the next instance
  up before the last has gone, so the listening belongs to the last host that asked for it.
- The engine is native code. A note is left before it is started and removed once it has loaded and run once on silence;
  a note found at the next start means the engine took the app down, and it is not started again until the user switches
  the wake word on anew.
- The library comes as one `.aar` from the project's GitHub release (an Ivy repository in `settings.gradle.kts`, with its
  SHA-256 pinned in `gradle/verification-metadata.xml`); its classes are kept from the minifier by `app/keep-rules.pro`,
  because the native code finds them by name. Native libraries are stored compressed in the APK for its sake.
- An emulator on a PC runs ARM code by translating it, and the engine does not survive that. So the debug build also
  carries the x86_64 libraries, and `DebugWakeWordReceiver` runs a recording through the engine on such an emulator.

## Timers

"Turn the defrost on and turn it off in 20 seconds" is two calls by the model: `ac` now, and `set_timer` with the call to make
later. The later call is checked when it is set (`SetTimerTool.read`), so that one that could only fail is refused while the
user is there to hear it; what moves (windows, sunshade, trunk, screen) is refused always.

- `AssistantTimers` belongs to the app and not to the conversation, which has usually ended by then. When a timer runs out it
  goes through `VehicleFunctionDispatcher` like any other call, with the vehicle control switch read afresh. The helper's
  connection is warmed up five seconds ahead, or the first command after a pause would be a second or two late.
- It keeps time by the clock that goes on while the head unit sleeps, looking at it every five seconds, because a coroutine's
  `delay` does not count sleep. More than thirty seconds late is too late: the timer is dropped and the banner says so.
- The Live model sometimes makes one call many times over (see `VehicleRepeatGuard`); the same timer set again at once is the
  one already running.
- `WheelKeyService` shows what became of a timer on the banner, and `HomeScreen` counts down the ones that are running.
- `DebugToolReceiver` runs both functions without a conversation: `--es tool set_timer --es args '{"in_seconds":20,…}'`.

## Routines

A routine is a name and a list of steps, each one a function the model could call with its setting and value. They are kept as
JSON in the preferences, made by hand (*Settings → Routines*) or by the model (`save_routine`); both go through `Routines.save`,
which refuses what the car does not have and what moves where nobody may be looking.

- `RoutineRunner` sends the steps one after the other through `VehicleFunctionDispatcher`. A step that waits becomes a timer
  (`AssistantTimers`), to be seen and stopped like any other. A step that fails does not stop the rest, and is named in the answer
  or on the banner.
- The model is told the names only (`run_routine`), at the start of a conversation. One saved during it is found by its name as well.
- `EntryRoutines` hears of a wake where the greeting does (`BootReceiver`, `SelfStart`) and reads the same seat and door
  ([driver-presence.md](byd-internals/driver-presence.md)), but does not depend on the greeting. It asks the car nothing unless a
  routine is set to run that way.
- `DebugToolReceiver` runs them too: `run_routine`, `save_routine`, and `entry_routines` for a wake.

## Talking over the assistant

The microphone source is `VOICE_COMMUNICATION`, which switches on the platform's echo cancellation and noise
suppression. Measured on one unit, speech peaks around 5,000–11,000 while the assistant's own voice leaks into
the mic at a few hundred at most. Three layers keep the assistant from interrupting itself:

1. **`BargeInDetector`** learns how loud its own echo is during the first 0.6 s of each reply, and raises a bar
   to a multiple of that (and of the ambient level, with an absolute floor). It must be cleared by 5 of the last
   8 chunks.
2. **`DipConfirmer`** — a trigger only turns the reply's volume down for up to 0.4 s. Speech stays loud with the
   speakers quiet; a burst of noise or echo falls away. Only then is the reply cut. A false alarm raises the
   bar for the rest of that reply.
3. **`UtteranceHold`** — if the server is still finishing the reply that was cut, speech sent now is ignored or
   comes back as a fragment, so the user's words are held locally until the old turn completes and are then sent
   in one piece.

## Tools and safety

`ConversationShared.assistantTools` builds the function list. Navigation, opening apps and media keys are always
offered. **Vehicle commands are offered only when the user has switched vehicle control on**, and only commands in
a non-blocked domain are in the registry at all, so the model has no function it could call for anything that
affects driving. The helper process re-checks every command, value and domain, and a dispatch refuses a
blocked domain again. Every command that has a state id is confirmed by reading it back.

The numbers in the registry are those of a DiLink 5 car, and each carries the name the car's own table of features gives it.
When the vehicle helper starts it reads that table (`CarFeatureTable`) and the registry follows it (`NameResolution`): every
command takes the car's number for each of its names, and a command whose control the car does not name is not offered and
never sent. The helper tells the app which commands the car cannot do in its ready line, and the app keeps that for the next
run (`PlatformState`). The platform the car runs (DiLink 3, 4 or 5, read from the car's own numbers and the Android level by
`DiLinkPlatform`) only decides how careful to be: a window's percent control, for one, is not sent on a car that is not a
recognised DiLink 5 unless the car reports the window's position. `FeatureNameCheck` writes what it found to the log, and
`LogReport` copies that line into the header of every exported log. See [platforms.md](byd-internals/platforms.md).

The registry is not offered as one function per command (that was about 3,400 tokens of declarations on every
request). Commands are folded by **family**, the part of the id before the first dot, into one function each
(`seat`, `window`, `dashcam`, … fourteen of them); a call carries a `setting` (the rest of the id) and a `value`.
The mapping is `VehicleFamilies.kt`, and the ids, the car's ids and the helper protocol are unchanged. Commands
that are plain Android calls (the media volume) do not need the ADB link: they are offered, and run inside the
app, whatever the switch says, so the audio family is just the volume while vehicle control is off.

The Live model does not always take "accepted" for an answer: given "HAL returned 0" for a window it once called the
same command 41 times in 19 s without speaking. Two things stop that. `CommandAnswers` rewrites what an accepted
command tells the model (a control with no read-back says it was sent and cannot be checked; a moving one says it is
on its way; both say not to send it again). `VehicleRepeatGuard` answers the *same command and value as the one just
sent* from the first result instead of sending it to the car again, until the user says something new or 15 s pass;
a different command or value, and a command that failed, always go out.

Read-only questions (`read_car`: tyres, outside temperature, air quality) travel the same way as `query <id>` to the
helper, which has a fixed list of them (`VehicleQuery`) and calls only getters. They are offered under the same
switch, since the helper is the same ADB-shell power either way.

Vehicle control is **on by default** (it is what the assistant is for); the user can switch it off in Settings.

### The three experimental features

The exterior speaker (`speak_outside`, `play_sound_outside`), drive-mode switching (`set_drive_mode`) and the
instrument cluster (`cluster_screen`) are the only things that reach past the denylist, and they do it as narrow
exceptions rather than by loosening it. Each is
offered to the model only when **both** of these hold, checked in this order:

1. the car's own framework names the feature with the id it was confirmed with (`CarFeatureIds`, checked again in
   the helper process before anything is written) — on a phone, or another model, the feature is simply absent (for
   the cluster, `ClusterScreenAvailability` also looks for the cluster's display and BYD's navigation app; the drive
   mode has a second, classic route for a car that does not name the first, `DriveModeControl.route`, which needs only
   that the car's table names the Energy device's operation mode and its state, and offers the six modes that class takes);
2. the user switched it on under Settings → Car → Experimental features (`OptInFeatures` holds the defaults,
   which are off), and vehicle control is on, in a conversation (not a one-shot request).

Hilt supplies the first as `Optional<ExteriorSpeaker>` / `Optional<DriveModeSwitch>` (empty on a car without it; the
cluster feature asks `ClusterScreenAvailability` directly), and the controller reads the switches when a
conversation starts. None of them goes through the command registry. The
exterior speaker has its own helper process because it *holds* a state (the route, with a heartbeat and a time
limit, and a memory the app keeps, so that a route left on by a helper that was killed is put back at the next run); the drive-mode request is a single write and runs inside the vehicle helper as `drivemode set <n>`; the
cluster feature runs there as `cluster open|close|status|leaving`, and keeps a watcher thread in the helper that gives
the gauges back whenever the app has left the cluster.

A fourth use is not a model tool at all: the **live microphone broadcast** (`LiveBroadcast`) plays the cabin microphone out of the
exterior speaker, started by holding the wheel's mic button (`MicHoldDetector` in `WheelKeyService` tells a hold from a press). It
shares the exterior speaker's route and helper, has its own opt-in under that switch, and is described with the exterior speaker in
[byd-internals/exterior-speaker.md](byd-internals/exterior-speaker.md#the-live-microphone-broadcast).

### When a feature is switched off

Some of what the assistant does needs a switch in Settings (vehicle control, the three experimental features, web search and
long-term memory; `SwitchableFeature`). Asked for one that is off, a model that was not given the tool used to answer with
something vague ("the system does not allow it"). So `SwitchedOffFeatures` works out, per conversation, which features **this
car has** and the user has left **off** (and which the car does not have at all), and the system prompt names each with where to
switch it on, written with the screens' own names in the app's language (`SettingsPaths`): the assistant is told to say, in
one sentence, that it is switched off and where to switch it on, and not to blame the system or the car. A feature the car
lacks is said not to be offered. The rule is the same on every car and for every way a feature reaches the car: whether a feature
is *present* is decided where the car is asked (the drive mode is present on the Leopard's route and on the classic one alike), and
whether it is *on* is its switch. The answer a tool gives if it is called for a feature that is off says the same, as a backstop.

### Memory

`memory/` keeps two things in DataStore: *facts* (what the user asked it to remember, at most 20 of 160 characters)
and the *recent exchanges* (the last three, kept ten minutes). When a conversation starts they are turned into a
paragraph of the system instructions, and the model gets `remember` / `forget_memory` to change the facts. Each
half has its own switch; turning short-term memory off also drops what it holds.

## Starting quickly

The time from the button press to "listening" is mostly the connection, so the app does what it can ahead of it:
after a conversation it leaves a pooled TLS connection to the server (`GeminiLiveClient.preconnect`) and refreshes
it for about half an hour; the vehicle helper is started once the session is up, and the exterior speaker's helper
1.5 s after that rather than beside it (two JVMs and a TLS handshake at the same moment were measurably slower). If the
server has made no sound at all five seconds after the user finished, the turn is given up on instead of leaving
twelve seconds of silence. The wait after the user stops speaking is a setting (0.4–1.5 s, default 0.8 s).

## When the connection fails

`ConnectionFailures` classifies what went wrong (no network, key rejected, quota, server refusal, other) from
the exception or the close code. No-network and key problems are shown with a distinct tone and a message in
the app language instead of falling back to the slower classic pipeline. If the server refuses a session that
asked for web search or a custom voice, the app retries without them, search first.

## The car's second Android user

The head unit runs a second Android user (999, the passenger screen's) next to the main one, and a plain `adb install`
adds a copy of the app to it. That copy has storage of its own, so its own ADB key (dadb makes one under `files/.android`),
which the car's `adb_keys` has never seen: the head unit sends it the boot broadcast, it connects, and the car shows an
"Allow USB debugging?" prompt at every boot that nobody can usefully answer. Nothing the assistant does is meant for that
user, so `AppUser.isMain()` (the uid's range) keeps it idle there: `AssistantApp` starts no background work, `BootReceiver`
ignores the broadcast, and `AdbHelper` makes no connection. The in-app update installs for user 0 only
(`pm install -r --user 0`) and first removes a copy already in 999 (`pm uninstall --user 999`), since a plain install
would add it back and `--user 0` does not remove one.

## Language and layout direction

`AppLanguage` wraps the context of the application, the activity and the accessibility service. A window takes
its layout direction from the **application** context, which keeps the language it had when the process
started, so the activity and the banner also set their direction explicitly; without that, switching language
in place changes the text but leaves the layout mirrored. The back button stays on the left in right-to-left
languages on purpose (the driver's side).

Strings live in `res/values`, `res/values-ar`, `res/values-ru`, `res/values-pl` and `res/values-in` (Indonesian, under the legacy code Android still uses); a unit test fails if they drift apart.
Vehicle command names shown on the banner are in the registry (`label`, `labelAr`, `labelRu`, `labelPl`, `labelId`). Arabic is the
only right-to-left language; Russian and Polish need nothing beyond their strings, their labels and the assistant's
instruction to answer in them. Polish is written in the Latin script like English, so a reply in it cannot be told from
English or Spanish by its letters (the reply-language check in the log can only rule out other scripts), and the app-name
matching drops its accents (`TextMatch.foldPolish`), since "ł" has no decomposition.

## The look

One fixed palette (`ui/theme/Theme.kt`: a near-black page, slightly lighter rounded surfaces, quiet tonal buttons and
one teal accent; dark and light variants, no dynamic colour) is the `AppTheme` of the whole app. The settings pages
are built from `SettingsPage` (two columns on the head unit, one on a narrow screen), `SettingsSection { row { … } }`
(a small label over a card of rows) and the row types `SettingRow`, `SwitchSetting` and `ChoiceSetting` (a value
button that opens a choice dialog). Compose buttons do not play the system tap sound the way Views do, so the
activity root and `AppAlertDialog` (a dialog is a window of its own) carry `Modifier.tapSound()`, which plays it
for a press that something took and that ended as a click.
