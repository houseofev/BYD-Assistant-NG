# Security

## Reporting a vulnerability

Please **do not open a public issue**. Use GitHub's private reporting: on the repository's *Security* tab choose
*Report a vulnerability*. Include what you found, the version, and how to reproduce it. This is a volunteer
project, so there is no guaranteed response time, but reports are taken seriously.

## What this app can do, and why

An app that operates a car deserves a plain account of its reach.

**It runs a helper process as the ADB shell user.** The vehicle permissions are signature-level, so the app cannot
hold them. It therefore connects to the head unit's own ADB daemon over the loopback interface (with the `dadb`
library, using a key pair it creates in its private storage) and starts a small helper from its own APK. Over that
connection the app runs a short, fixed list of commands: `pm grant <this app> android.permission.WRITE_SECURE_SETTINGS`;
the helper (`app_process … VehicleShellHelper --serve`); when you ask it to close an app, `pidof` and `am force-stop`
for that one app, and only if you installed it (never the car's own apps or itself); `pm disable-user` and `pm enable`
for BYD's own voice assistant, when you press its button (in the setup or Settings), or turn on the wheel button,
which switches it off; and, to start a track in a music or
video app, reading that app's screen and tapping it. Installing an update is described below. The helper accepts
one `<commandId> <value>` line at a time and **re-validates it** against the command registry: unknown or blocked commands and out-of-range values are
refused in the helper itself, whatever the app sent.

What this means for you:

- The app's key is an authorised ADB key. Anything that could use that key could run **any** shell command as the
  shell user. Install builds only from sources you trust, and keep ADB debugging in mind as a property of the
  head unit: another app on the unit that connects to the same loopback daemon may be able to do the same
  without this app.
- The helper process stays alive for a few minutes after the last command and then exits.
- **On a car whose device classes refuse the helper, it speaks to the car's native service itself.** On a DiLink 5.0 car the
  climate, bodywork, setting and instrument classes of the car's framework refuse a process that does not hold a
  `BYDAUTO_<DEVICE>_COMMON` permission, which the ADB shell cannot hold. The helper then makes the same read or write one layer
  lower, as a call to the car's `autoservice` binder, for the same registry commands and for the one drive mode request (whose
  listed values and speed limit are checked first, as on any car). That skips the classes' own check, made in the
  helper's process; it does not skip the car's: the service decides from the caller's identity and lets the shell through on every
  device, as above. So it reaches nothing the helper could not already reach on a car whose classes accept it (DiLink 5.1), and
  the registry, the helper's re-validation and the dispatch gate apply to it as to any command. It is not used where the
  classes accept the helper, unless a test switch (`debug.bydang.nativeroute`) says so.
  ([details](docs/byd-internals/hal-and-permissions.md#the-native-route))

**It is an accessibility service, for one key.** It asks to filter key events and nothing else: no window
content, no events, no gestures (see `res/xml/wheel_key_service_config.xml`). It only reacts to the configured
steering-wheel key and passes every other key through. It also draws a small non-interactive status banner.

**With *Start without BYD's switch* on** (off unless switched on, after a confirmation) three more things run:
- a second accessibility service that asks for nothing at all, no events, no window content, no keys
  (`res/xml/self_start_service_config.xml`): it is there only so that Android starts the app;
- a helper process of the ADB shell (`app_process … PowerWatch`) that keeps running until the head unit restarts or the
  option is switched off. Once a second it reads the car's power level from `autoservice`; it writes nothing to the car.
  When the car is switched on it checks that the service is still listed (`settings get`) and asks the app to start
  (`content call`). While the car is on it also looks every few seconds for the app's process (`pidof`) and, if it is gone
  along with its entry, as after a force-stop from the app switcher, asks it to start again;
- an exported content provider that the helper calls. It holds no data, and answers only the shell user (uid 2000), checked
  in the code; any other app is refused.

The app is also put on Android's battery-saving allowlist (`dumpsys deviceidle whitelist`), without which Android 12 and
later would not let it start when the helper asks. Switching the option off takes it off again.
([details](docs/byd-internals/background-start.md))

**It holds `WRITE_SECURE_SETTINGS`** (granted over ADB, never at install) so that it can switch its own
accessibility services on and off; the unit has no settings screen for that. It changes only its own entries.

**It does not offer the systems that affect driving — as an app-level safeguard, not an operating-system one.**
Engine, gearbox, motor, driver-assistance, radar, security and power domains are excluded in three places: the
registry refuses to load an entry in them (so the model is never offered such a function), the helper process
refuses them again, and the dispatch layer refuses a third time. Be clear about what that is: the helper runs as
the shell user, which the vehicle services accept for **every** device, so these checks are this app's own
safeguards. A modified build, or any other program using the same ADB access, is not bound by them.

**There are three deliberate, narrow exceptions**, all experimental and all **off until the user switches them on**
(Settings → Car → Experimental features, each behind a confirmation):

- *The exterior speaker switch*: the car's feature that sends audio to the exterior speaker (two of them, one for the
  navigation stream and one in the audio group for the music output, which the live broadcast uses), the values `0` and
  `1` only, written by a separate helper process that switches it off again by itself if the app stops sending a
  heartbeat, closes the stream in order, or after 60 seconds. If the app is killed abruptly the system ends the helper with it
  and it cannot switch anything off, so the app remembers that a route was on and has a fresh helper switch it off the next time
  it runs. ([details](docs/byd-internals/exterior-speaker.md)) The same
  switch is used, with its own opt-in under the exterior speaker's, by the *live microphone broadcast*: while it is on,
  what the cabin microphone hears is played out of the exterior speaker, nothing is recorded and nothing leaves the car
  over a network. It starts only by holding the steering-wheel microphone button for a second, ends with the next press
  and when its time limit is up (a minute unless the user chooses longer, at most 30 minutes), and the same helper switches
  the route off if the app stops sending its heartbeat, or once the route has been on for the limit and a few seconds more
  (never longer than 31 minutes, whatever the app asks). Anyone in earshot outside hears what is said in the cabin while it is on.
- *The drive-mode request*: one feature id in the setting device, with the mode numbers the car's own screen sends
  (Normal, Eco, Sport, Snow, Sand, Mud, Mountain, Rock, Auto and exit; never wade, warp, custom or traction), only
  below 80 km/h, followed by a read-back of what the car did. A car whose table does not name that feature has a second,
  smaller route: the energy device's operation mode (`ENERGY_OPERATION_MODE_SET`, found by name in the car's own table),
  with the six modes that device's class takes (Eco, Normal, Sport, Snow, Sand, Mud), under the same speed limit and read-back. ([details](docs/byd-internals/drive-modes.md))
- *The instrument cluster*: one feature id in the instrument device (the map type, `1` for the normal gauges and `4`
  for an app on the cluster), written by a separate helper command, together with switching BYD's navigation app on
  and off for the main user and starting and stopping apps on the cluster's own display. The app is shown in the
  middle of the cluster, where BYD's map is shown, and the speed and the warning lights stay visible; the feature has
  **no park check** and anything shown there is in the driver's view, so it is for a parked car. ([details](docs/byd-internals/cluster-screen.md))

None of them goes through the command registry, so the model is never offered them as vehicle commands. Each is used
only when the car's framework gives the feature name the id it was confirmed with on the development vehicle — on any
other car, or on a phone, they are absent (the cluster feature also needs the cluster's own display and BYD's
navigation app to be there; the drive mode's second route asks only that the car's table names its two features). All three were
confirmed on a single vehicle, and the second drive mode route on none yet; another model may number the same names
differently, which is what that check is for.

## The pages for a phone

Three things can be done from a phone on the same Wi-Fi as the car: typing an API key (*Enter it on your phone*, in the setup
and in *Settings → Assistant*), sending an APK to install (*Settings → Install APK*) and sending a place to go to (*Send from
phone*, on the home screen and in *Settings → Car*). For each, the app serves one small page from the car and shows its address as a QR code. This is the one place the app listens on the network, so here is
exactly what it does:

- **Only while the code is on the screen.** The page is put up when its code is shown and taken down when the dialog or the
  page of settings is left, when *Stop* is pressed, a minute after a key has arrived, or after 10 minutes (a key, a place) or 30 (APKs)
  of nobody using it. Nothing listens the rest of the time.
- **A plain address, and a code to use it.** The page's address is the car's address and a port, with nothing after it:
  8765 for a Gemini key, 8766 for an OpenRouter key, 8767 for APKs, 8768 for a place (another port if something else on the head unit has that
  one). What lets a phone in is a six-digit code made for that one showing. The QR code carries it in the part of the
  address after `#`, which a browser does not send and the page takes out of the address bar; the *Install APK* screen and
  the dialog for a place also show it, for a phone whose owner typed the address by hand, and the page then asks for it. The page itself holds only its
  words and is given to any device on the local network, but everything it can do (send a key, send an APK, send a place, list the apps
  on the car, uninstall one, enable one on the passenger screen, ask how things stand) is refused without the code. Requests from an address that is not on a local network are answered as if nothing
  were there, code or not.
- **Five wrong codes and the page is gone.** The page is taken down after five wrong codes, and a new code is made only when
  it is shown again on the car, so the six digits cannot be found by trying them.
- **Only the first device.** The first phone to come with the code has the page; any other device is refused from then on,
  so a code overheard on the network is of no use once the phone in the car has used it.
- **The key is not sent as typed.** The page is plain HTTP (a phone will not take a certificate from a car), so the app does
  not rely on it for secrecy: the QR code also carries 126 random bytes in the part of the address after `#`, which a browser
  never sends, and the page combines the key with them before posting it. Someone listening on the Wi-Fi sees neither the key
  nor those bytes. The code and the pad are made anew for every showing and are not written to the log.
- **An APK is installed as it arrives**, with no second confirmation on the car: scanning the code on the car's own screen is
  the confirmation. With ADB debugging on it is installed over the loopback connection for the main user (an install with `-r --user 0`);
  without it the car's own installer is opened and asks. An APK of this app itself is treated as an update of it.
- **The apps on the car can be listed, uninstalled, and enabled on the passenger screen.** *Settings → Install APK* lists
  the apps that have an icon; the phone's page, with the code, lists the same ones. From either, an app can be uninstalled
  (`pm uninstall` over the loopback ADB connection; without ADB the car's own uninstaller is opened and asks) or enabled for
  the passenger screen's Android user (`pm install-existing --user 999`, over ADB only, and counted as done only once that
  user is seen to have the app). Both are refused for anything but an app you installed: never an app that came with the
  car, never this app. What the phone sends is only a package's name; it is looked up among the installed apps and has to
  have the shape of a package name before it goes into a command. The phone's page asks once more before it sends an
  uninstall, and so does the car's screen.

- **A place is sent as it is typed.** It is not hidden as a key is, so someone listening on the Wi-Fi could read where you are
  going: use the phone's own hotspot if that matters. The car goes there, or keeps it, as if you had asked; it is not written to
  the log. A short link (`maps.app.goo.gl/…`) has to be looked up at the maps service it belongs to: the car follows it
  from one address of Google, Apple or Waze to the next, five at most, opens no other site and reads no page.

What this does **not** protect against: someone on the same Wi-Fi who can change traffic rather than only read it (plain
HTTP cannot prevent that), someone there who sends five wrong codes to make the page go away (show the code again), and an
app you chose to install. An app on the head unit can do whatever the car lets it, so
install only what you trust, and prefer the phone's own hotspot to a shared network when using either page.

## The wake word

With *Settings → Conversation → Wake word* on (it is off until you switch it on), the app keeps the microphone open while
the assistant is idle and listens for your phrase. Here is exactly what that means:

- **It listens on the car.** The sound goes into a small keyword spotter inside the app (sherpa-onnx, open source) that
  looks for the sounds of your phrase and nothing else. It is not recorded, not written to the log, not kept once it has
  been looked at, and not sent anywhere. The spotter needs no internet.
- **Only what follows the phrase leaves the car.** Hearing the phrase does what a press of the steering-wheel button does:
  a conversation starts, and from then on your voice goes to the chosen service as in any conversation. A phrase heard by
  mistake (in talk, or from the radio) starts one too; it ends by itself after a few seconds in which nobody speaks to it.
- **It lets go of the microphone when the assistant has it.** During a conversation or a broadcast the listening stops, so
  the assistant saying the phrase cannot start itself.
- **It runs only with the steering-wheel button's service**, which is what the app has running when it is not on the
  screen. Android shows its microphone indicator for as long as the listening goes on.
- **Where the spotter comes from.** Its library is not in a Maven repository: the build downloads one file from the
  sherpa-onnx project's GitHub release and refuses it unless its SHA-256 is the one in `gradle/verification-metadata.xml`.
  Its model and pronouncing dictionary are in the app (`app/src/main/assets/wake`).

## Timers

A timer ("turn the defrost off in 20 seconds") makes the car do something when nobody is asking for it at that moment, so:

- **It goes the way a spoken command goes**, through the same list of commands and the same checks, when the time is up. With
  *Vehicle control* switched off in the meantime the car is not touched, and the banner says that it was not done.
- **Nothing that moves is put on a timer**: not the windows, the sunshade, the trunk or the screen. Somebody could be in the
  way, and nobody may be looking. Nor are the experimental features (drive mode, exterior speaker, instrument cluster).
- **It does not outlive the drive.** Timers are kept in memory only, for three hours at most and ten at a time. They are gone
  when the car is switched off, and one whose moment passed while the head unit slept is dropped, not done late.
- **It can be seen and stopped.** The home screen shows each running timer with a cross, and the assistant lists and cancels them.

## Routines

A routine is a list of things the assistant can already do, under a name. Its steps go the way spoken commands go, with the same
checks. On top of that:

- **One that runs by itself when you get in moves nothing**: a window, the sunshade, the trunk or the screen can only be in a
  routine you ask for, and never as a step that waits. This is checked when it is saved and again when it is run.
- **It runs once for each time the car wakes**, when the driver's seat is taken and the driver's door is shut, both read twice in a
  row, and not at all after half an hour. An outside temperature that cannot be read counts as "does not apply".
- **It is off until you set it**, routine by routine; without one the car is not asked about the seat at all. *Vehicle control*
  switched off stops it.
- Routines are stored on the car only. Their names are given to the chosen voice service at the start of a conversation, so that
  it knows them when you say them; their steps are not.

## Data

- **Your name**, if you set one (*Settings → Assistant*), is kept on the car and is part of the instructions the assistant is
  given at the start of each conversation, so it goes to the chosen service with them.
- **Voice** is streamed to Google's Gemini API over TLS and is not stored by the app. With *Web search* on, your
  questions also go to Google Search. Google's own terms apply to that data. With OpenRouter chosen as the service
  (*Settings → Assistant → Service*) the voice goes to OpenRouter's realtime API over TLS instead, which passes it on to the
  provider of the live model you picked; OpenRouter's terms and that provider's apply, and there is no web search.
- **Memory** (what you asked the assistant to remember, and the last few exchanges for ten minutes) is stored in the
  app's private storage on the device, not backed up, and can be read, deleted or cleared in Settings. It is sent
  to Gemini (or to OpenRouter, when that is the service) as part of the instructions of a conversation so the assistant
  can use it. Each part can be switched off.
- **Cabin noise.** With the voice channel's cabin-noise volume on, the app opens a second, unprocessed microphone for
  as long as a conversation lasts and keeps the sound *level* (a number) of the last few seconds in memory, to set
  the volume of the assistant's voice. No audio from it is recorded, stored or sent anywhere.
- **The API key** (Gemini's, and OpenRouter's for someone who uses that service: each is kept apart) is encrypted with
  an Android Keystore AES key before it is stored; the key never leaves the Keystore. The OpenRouter key travels in the
  `Authorization` header, never in an address. OpenRouter advises keeping a realtime key on a server; here it is on the
  head unit, as the Gemini key is, so give it a credit limit of its own in your OpenRouter account. Android backup is switched off for the app (`allowBackup="false"`), so neither the encrypted key nor
  the settings are copied to a cloud backup or to a new device. Cleartext network traffic is permitted only to
  the loopback addresses.
- **Logs** stay on the device (`app_log.txt`, `crash_log.txt`) and leave it only when you press *Share* or *Save
  to Downloads*. The published builds keep the application log only in the app's private folder; a debug build
  (never published) also keeps a copy in the app's folder in shared storage for a developer to pull over `adb`,
  and the app deletes the copy that earlier builds left there. The application log currently records what the
  assistant heard and the places you asked to navigate to. When a log is shown, shared or saved, what you said and
  asked for, places, keys, e-mail addresses, phone numbers and network addresses are replaced by default (the log
  on the device is not changed); a switch on that screen shows the whole log. The masking is rule-based, so read a
  log before you send it to anyone.
- **No analytics, telemetry or advertising** of any kind.
- **Updates** are only checked when the build was told which GitHub repository publishes them
  (`assistant.updateRepo`), and only ever downloaded from that repository's release assets. Before an update is
  installed the app checks the file against the size and SHA-256 GitHub recorded, and that it is the same package signed
  with the same key as the installed app; Android enforces the signature again when it installs. Nothing is installed
  without a tap, and never during a conversation. The installation uses the same local ADB connection as the vehicle
  helper (see above), so it can replace the app without a confirmation screen.

## Responsible use

Vehicle control is used entirely at your own responsibility; see the disclaimer in the app's *About* screen. Use
it while it is safe to do so. The experimental features (exterior speaker, drive modes, instrument cluster) are exactly that —
experimental, tried on one car, and switched on only by you.
