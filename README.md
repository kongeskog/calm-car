<img src="docs/icon.svg" width="96" alt="Calm Car icon" align="right">
<br/>

# Calm Car

A Tesla remote for the [Mudita Kompakt](https://mudita.com/), designed for its E Ink screen: black on white and no
animation. It reads the car when you open it and does what you tap, and otherwise leaves both the phone and
the car alone.

It reaches the car in two ways, and either is enough on its own:

- **Bluetooth**, straight from phone to car, the way a phone key does. No account, no internet and no cost,
  but only from nearby. Set up on the phone, in the car, with a key card.
- **A Tesla account**, through Tesla's official [Fleet API](https://developer.tesla.com/docs/fleet-api) with a
  developer app that you create yourself. Works from anywhere. Set up once from a computer.

With both, Bluetooth is used when the car is near and Tesla's servers when it is not.

Calm Car is an independent project. It is not made by, affiliated with or endorsed by Tesla or Mudita. Nobody
else sits between you and your car.

<p>
  <img src="docs/screenshots/demo.gif" width="240" alt="Home: live car view toggling locks, charge port, climate, trunk, windows, sentry and frunk">
  <img src="docs/screenshots/quick-controls.png" width="240" alt="Quick controls editor">
  <img src="docs/screenshots/charging.png" width="240" alt="Charging">
</p>
<p>
  <img src="docs/screenshots/climate.png" width="240" alt="Climate">
  <img src="docs/screenshots/controls.png" width="240" alt="Controls">
  <img src="docs/screenshots/seats.png" width="240" alt="Seat heaters">
</p>
<p>
  <img src="docs/screenshots/location.png" width="240" alt="Location">
  <img src="docs/screenshots/media.png" width="240" alt="Media">
  <img src="docs/screenshots/car.png" width="240" alt="Car details">
</p>
<p>
  <img src="docs/screenshots/schedule-warm.png" width="240" alt="Schedule: warm the car at a set time">
  <img src="docs/screenshots/settings.png" width="240" alt="More settings">
  <img src="docs/screenshots/units.png" width="240" alt="Units: distance, battery, temperature, tire pressure">
</p>
<p>
  <img src="docs/screenshots/welcome.png" width="240" alt="First launch: choose Bluetooth or a Tesla account">
  <img src="docs/screenshots/bluetooth.png" width="240" alt="Bluetooth: unlock on approach">
  <img src="docs/screenshots/bluetooth-setup.png" width="240" alt="Bluetooth phone key setup">
</p>

The screenshots show a made-up car, not a real one.

## What it does

- **Home:** a black-and-white vehicle illustration ([interactive preview](https://kongeskog.github.io/calm-car/))
  matching your Tesla model (Model 3, Model 3 2024+, Model Y, Model Y 2025+, Model S, Model X with Falcon Wing
  doors, and Cybertruck — detected automatically or selectable per car) showing live locks (folded mirrors),
  doors, vented windows, frunk, trunk, charge port, charging cable, climate airflow, sentry mode and headlight
  flash; compact battery readout (percent or range) and charge bar with the limit marked (tap it for Charging);
  one status line (parked, driving, asleep, charging, open doors/trunks/windows, sentry, or "Last seen 1h ago");
  tap the car name when you have several vehicles to switch instantly; and four customizable one-tap quick
  controls (lock, climate, charge port and trunk by default—long-press any button to replace or swap them with
  a tap). The icon is the state, and a heavier border marks what is on or open.
- **Climate:** inside and outside temperature, on and off, set temperature, defrost, seat and steering wheel
  heaters, keep-on, dog and camp modes, cabin overheat protection and the temperature it steps in at.
- **Charging:** battery percentage and range, status, start and stop, power and energy added, charge limit,
  charging current, charge port.
- **Controls:** trunk, frunk, windows, sentry, flash lights, honk, remote start, and media (play or pause,
  previous, next, volume).
- **Schedule:** warm the car, or start charging, at a set time on weekdays or every day.
- **Location:** where the car last said it was, how far away that is and in which direction, and how long
  ago, with Open in Maps. A maps app that takes
  `geo:` links opens on the spot. Mudita's Maps takes no links, so for it the coordinates are copied and Maps
  is opened to paste them into its search.
- **Multiple vehicles:** switch between vehicles from the Home header or under **More → Cars**. Works with
  multiple vehicles on a Tesla account, multiple Bluetooth-only vehicles (added by VIN with custom nicknames),
  or a mix of both. Cached state, location, schedules, charge notifications, phone-key pairing, and visual
  models are kept independently per vehicle, and **Unlock on approach** can stay ready for multiple paired cars
  at once (including two cars in the same garage) with a per-car toggle.
- **More** (the gear): vehicle list and management, car details (model, odometer, tire pressures, software
  version, installing a waiting update), Bluetooth, the Tesla account (including what the month has cost), and
  units.
- **On the home screen**, if [Kalmer](https://github.com/kongeskog/kalmer) launcher is installed and you turn
  it on (the gear, Show on home screen): the battery level and whether the car is locked are shared with
  Kalmer so it can show them beside the weather. Where the car is, is never offered.
- **Units:** miles or kilometres, percent or range for the battery readout, °F or °C, psi or bar. They start
  as set in the car when a Tesla account says so, otherwise as usual for the phone's region, and can be changed
  under the gear.
- **Charge notifications**, if you turn them on: one notification when the car has finished charging, or
  stopped short.
- **Unlock on approach**, if you turn it on: with the phone in your pocket, the car unlocks when you pull the
  handle and locks when you walk away, as with Tesla's own phone key. See [Bluetooth](#bluetooth).

How it behaves:

- **One tap, no questions**, except for the three things that cannot be undone from the phone: opening the
  frunk, remote start, and installing an update.
- **A control shows its own progress.** While a command is on its way its button shows `· · ·` and the others
  wait; a switch moves at once and falls back if the car refuses. A few seconds later the car is read once,
  quietly, to show what it really did.
- **Steppers send once.** Tapping plus five times sends one command, a moment after the last tap.
- **A vibration when the car responds.** One short buzz when the car has done what was asked, two when it
  has not, so you can tap and look away. It can be turned off under the gear (Vibrate when car responds).
- **A sleeping car stays asleep** when the app is merely opened. It then shows the last reading, keeping the
  odometer and tire pressures from the last live one. Tapping the refresh arrow wakes the car, and so does
  sending a command.
- **Nothing on screen that you did not ask for.** A line appears at the foot of the page only when something
  has gone wrong. Progress and the age of the reading can be shown there too (the gear, then Status bar).
- **A spending brake.** Tesla bills by request; the app keeps count and stops short of the monthly credit.

Everything was developed against one 2021 Model 3. Through a Tesla account, reading, waking, location and
sign-in are proven on it. Over Bluetooth, adding the phone as a key, locking and unlocking, and unlock on
approach are proven on it; reading the car and the other commands over Bluetooth follow Tesla's protocol but
have not all been sent to a real car. Every command's encoding is checked byte for byte against Tesla's
format. Other models may report things this app does not expect. Use it with that in mind.

## Install

Download the APK from the [latest release](../../releases/latest) and install it with
`adb install Calm-Car-<version>.apk`. It contains no keys or credentials of any kind.

On the phone it appears simply as **Car**. The first time, it asks how you want to reach the car: Bluetooth
or a Tesla account. You can add the other one later under the gear.

## Set up with Bluetooth

Everything happens on the phone, in the car. You need one of the car's key cards.

1. **Which car.** Enter the car's VIN. It is on the car's screen under Controls, then Software. (With a Tesla
   account set up, the app already knows the car and skips this.)
2. **Allow Bluetooth.** Android asks for location as well; see [Bluetooth](#bluetooth) for why.
3. **Add this phone as a key.** Sitting in the car: tap Send request, tap the key card on the console behind
   the cup holders, then tap Check.

The phone is added as a driver's key. It shows in the car under Locks, where it can be removed.

## Set up with Tesla

This part needs a computer with `adb`, `python3` and `openssl`, and this repository checked out.

Tesla lets owners use Fleet API with their own cars through a developer app of their own. There are four
things to get in place: a developer app (a client ID and secret), a key pair for commands, a sign-in, and the
key paired with the car.

At any point, `tools/tesla.py doctor` goes through the setup and says what is in place and what is missing.
It only reads.

### 1. Create a Tesla developer app

1. Your Tesla account needs a verified email and multi-factor authentication.
2. Go to [developer.tesla.com](https://developer.tesla.com), sign in, and create an application. It asks for a
   name, a description and what you will use it for; "personal use with my own vehicle" is a truthful answer.
3. Fill in the form like this:

   | Field | Value |
   |---|---|
   | OAuth grant type | Authorization Code and Machine-to-Machine |
   | Allowed origin URL | `https://<your domain>`: where the public key is hosted, see step 2. Any address will do for now; it can be changed afterwards |
   | Allowed redirect URI | `http://localhost:8765/callback` |
   | Allowed return URL | leave empty |
   | Scopes | Vehicle Information, Vehicle Location, Vehicle Commands, Vehicle Charging Management |

   Machine-to-Machine on its own is not enough: that kind of token cannot see the cars of a personal account.
4. Tesla gives you a **client ID** and a **client secret**. Put them in a file called `local.properties` in
   this folder. It is gitignored.

   ```properties
   tesla.client_id=...
   tesla.client_secret=...
   tesla.domain=
   tesla.redirect=http://localhost:8765/callback
   tesla.region=na
   ```

   Use `eu` for the region if your account is in Europe, the Middle East or Africa. Step 2 fills in
   `tesla.domain`.

### 2. Make the command key and put its public half online

Commands to the car are signed with a private key that only you hold. The car accepts them once it has the
matching public key, which Tesla fetches from a web address of yours. You do not have to build a website for
this: it is one small file, and one command puts it online.

1. `tools/tesla.py key` makes `command-key.pem` (private, gitignored, the only copy) and
   `com.tesla.3p.public-key.pem` (public).
2. `tools/tesla.py host` publishes the public file on a free [Vercel](https://vercel.com) site and writes its
   address into `local.properties`. It needs a free Vercel account and its command line tool
   (`npm install -g vercel`, then `vercel login`). The site gets a name like `car-key-1a2b3c`;
   `tools/tesla.py host my-name` picks your own. The car's approval screen shows this name, so choose one you
   are happy to see there. The site has to stay up for as long as you use the app.

   To use a domain or host of your own instead, serve the file unchanged at exactly
   `https://<your domain>/.well-known/appspecific/com.tesla.3p.public-key.pem` and put the domain in
   `local.properties` as `tesla.domain`.
3. On [developer.tesla.com](https://developer.tesla.com), set your app's **Allowed origin URL** to
   `https://<that domain>`.
4. `tools/tesla.py register` tells Tesla about the domain, in both of its regions. If it says the domain must
   match the allowed origin, the change on Tesla's side may need a minute to take effect.

### 3. Give the phone its credentials and sign in

1. Install the app and connect the phone over USB.
2. `tools/tesla.py provision` hands the client ID, client secret and command key to the phone. The app takes
   them in when next opened and stores them encrypted. (Without a computer, the client ID and secret can be
   typed in under the gear, then Tesla account; commands still need the key from the computer.)

   The gear, then **Tesla account**, shows where the setup stands: whether the ID and secret are set, whether
   the command key is on the phone, whether you are signed in, whether Tesla has the key on the car (Check
   asks, for free), and whether the app may see the car's location.
3. In the app, tap **Sign in**. Tesla's page opens in the phone's browser. Tick the permissions, tap Allow,
   and go back to Car. If the phone's browser cannot manage Tesla's page, `tools/tesla.py login` does the
   same in the computer's browser and passes the result to the phone.

The app can now read your car. The sign-in lasts as long as the app is opened at least once every three
months.

### 4. Pair the key with the car

Until the car has the public key, commands answer "This app's key is not paired with the car".

On a phone that has the official Tesla app and works as a phone key for the car, open

```
https://tesla.com/_ak/<your domain>
```

and approve the request, with the car in reach and awake. `tools/tesla.py pair` opens that link on the
connected phone for you. The key then appears in the car under Locks, where it can also be removed.

### What is secret

| File | Notes |
|---|---|
| `command-key.pem` | Anyone with it can command the car once it is paired. It is the only copy outside the phone. |
| `local.properties` | The client ID and secret. |
| `token.json` | Exists only between a computer sign-in and handing over to the phone. |

All three are gitignored, and none is built into the app. On the phone, the command key, client secret,
sign-in and the car's last position are encrypted with a key held in the Android Keystore, which cannot leave
the phone.

## Charge notifications

Off unless you turn them on (the gear, then Charge notifications). They are the app's only background work,
and it is small: no service and no polling loop, just one alarm set for when the car expects to be full. When
it goes off, the app reads Tesla's saved copy of the car, which is free and never wakes it, and either tells
you or sets one more alarm. It gives up after a day's worth of looks, and a phone restart forgets the alarm
until the app is next opened on a charging car. Nothing done in the background is ever billed.

## Bluetooth

The gear, then Bluetooth. The phone talks to the car directly, the way a phone key does, so it works in a
garage with no signal and costs nothing.

- It uses a key of its own, made on the phone and never leaving it, separate from the one used through Tesla.
  The app calls them the phone key and the internet key.
- **With Bluetooth alone**, the app reads the car and sends every command over Bluetooth. Out of range it
  shows the last reading. The car does not give its name, software version or display units over Bluetooth,
  so the car is called "Car" and the units are the ones chosen in the app.
- **With a Tesla account as well**, locking, unlocking, the trunks and starting go over Bluetooth when the
  car is near, and through Tesla when it is not. The app listens briefly for the car each time it is opened,
  so a command does not wait on Bluetooth when the car is far away. While a connection to the car is open,
  everything else goes over it too: climate, charging and the rest, and the readings. If Bluetooth fails,
  a command that only sets a value is sent through Tesla instead; one that flips or steps something (the
  trunk, play and pause, next track) never is, so it cannot happen twice.
- **While the app is on screen and connected**, it looks at the car every ten seconds, so what is changed in
  the car shows in the app. Locks and doors show at once: the car announces those itself.
- **Where the car is parked** is asked of the car over Bluetooth whenever a lock or door changes, so the
  Location page works with no Tesla account.
- **Android asks for the location permission** along with Bluetooth. The car announces itself as a beacon,
  and Android only shows beacons to apps allowed to use scans for location. The phone's own position is
  used for one thing, on the phone: saying how far away the car is. It is asked once when the app is opened,
  never in the background, and is sent nowhere. The phone's Location switch has to be on for the car to be
  found.

### Unlock on approach

Off unless you turn it on (the gear, Bluetooth, Unlock on approach). With it on, the phone listens for the
car in the background and connects when it is near. When you pull a handle the car asks the phone to prove
it is there, the phone answers, and the car unlocks. The car locks itself when the phone goes away.

- **It is not part of Tesla's published protocol.** The messages are in `app/src/main/proto/passive.proto`,
  with where they come from. It works on the car it was developed against; Tesla could change it.
- **It runs a background service** for as long as the setting is on, with a silent notification. The Kompakt
  stops apps that have none a few minutes after the screen goes off.
- **It listens, it does not poll.** The phone's Bluetooth chip listens in low-power mode for the car's own
  announcement; the app sleeps until it is heard.
- **After a restart** it works again once the app has been opened, or straight away if you allow location
  all the time (a row on the same page), which Android requires of a service started at boot.
- **It has the same weakness as Tesla's phone key:** a relay between phone and car can fool it, which Tesla
  calls a known limitation. The phone also answers the car's requests to drive, as Tesla's does. Turn on PIN
  to Drive in the car if that matters to you.

## Cost and battery

Tesla bills Fleet API by request and gives each account a $10 monthly credit. The app keeps its own estimate
(the gear, then Cost this month, which lists the readings, commands and wakes behind it) and stops before the
credit runs out.

| Request | Price | When the app makes it |
|---|---|---|
| Is the car online, is the key paired, Tesla's saved reading | free | freely |
| Live reading, position included | $0.002 | on opening the app if the car is awake, on Update, once after a command |
| Command | $0.001 | on a tap; a stepper sends once however many taps |
| Wake | $0.02 | only on Wake, on Update for a sleeping car, or for a command to a sleeping car |

- At $9 the app stops live readings and waking the car just to look at it, and shows Tesla's free saved
  reading. The last dollar is kept for commands and the wakes they need, so looking at the car can never use
  up the means to lock it. At $10 commands stop too.
- If the phone is also a Bluetooth key, "Bluetooth only from $9" on the same page leaves Tesla alone
  altogether from that point until the month turns.
- Bluetooth costs nothing, and with Bluetooth alone there is no bill at all.
- The estimate counts this phone's requests only, by calendar month, at the prices above. Check them against
  [Tesla's own](https://developer.tesla.com/docs/fleet-api/billing-and-limits).
- Nothing polls, on the phone or against the car. Nothing runs in the background unless you turn on charge
  notifications, which set a single alarm, or unlock on approach, which runs a service that listens for the
  car. Beyond internet access the app asks for Bluetooth and location only when you set up Bluetooth. A
  sleeping car is left asleep, which is also what keeps its own battery from draining.

## Tesla's best practices

How the app follows [Tesla's list](https://developer.tesla.com/docs/fleet-api/getting-started/best-practices):

- **No polling.** The car is read when the app comes to the front, when asked, and once after a command.
- **Connectivity first.** Whether the car is online is asked (free) before any billed request: a live
  reading, a command, or a wake. A car that is already up is not sent a wake.
- **Key presence first.** Before the first command, Tesla is asked (free) whether the app's key is on the car,
  so a command the car must reject is not sent.
- **Fresh tokens.** A token within a minute of expiry is renewed before use, one renewal at a time.
- **Secrets.** Nothing secret is in the app or the repository; see above.
- **After a timeout.** A command that got no answer is never resent; the car is read again and the screen says
  the car may still have acted. Only rejections, where the car did nothing, are retried.
- **All regions.** `tools/tesla.py register` registers the domain in both North America and Europe.

## Build

```bash
gradle assembleRelease            # app/build/outputs/apk/release/app-release.apk
gradle testReleaseUnitTest        # protocol test vectors, command encodings, parsing
```

It needs JDK 17 and the Android SDK (platform 35, build-tools 34.0.0). Without a `keystore.properties` (see
`keystore.properties.example`) the build is signed with the debug key.

`adb shell am start -n com.kongeskog.car/.MainActivity --ez demo true` shows a made-up car for one launch,
without touching anything stored. It is for screenshots and for trying the screens; the app never shows it
otherwise.

## Keeping up with Tesla

- **Commands** use Tesla's Vehicle Command Protocol. Its definitions in `app/src/main/proto` are Tesla's own
  files, unchanged (Apache-2.0, see `LICENSE` there). `tools/update-protos.sh` pulls the current ones;
  `UPSTREAM` records the commit they came from.
- **`Protocol.kt`** is the signing and session logic, following `protocol.md` in
  [teslamotors/vehicle-command](https://github.com/teslamotors/vehicle-command). `ProtocolTest` runs that
  document's test vectors.
- **`Fleet.kt`** holds every Fleet API URL, and `parseState` in `Model.kt` every JSON field name.
- **`CarLink`** in `Model.kt` is the seam: Tesla's servers (`Fleet.kt`) and Bluetooth (`Nearby` in
  `NearData.kt`) are two implementations of it. A Bluetooth reading is rewritten into the shape of Tesla's
  JSON, so `parseState` serves both.
- **`passive.proto`** holds the messages for unlock on approach, which Tesla does not publish. It is kept
  apart so that `tools/update-protos.sh` never overwrites it.

## Not done

- Multiple separate Tesla accounts at once (one Tesla account plus any number of Bluetooth-only vehicles are supported).
- One warming and one charging schedule per vehicle, set from the phone; schedules made in the car are not shown.
- No valet mode, speed limit, PIN to drive or nearby chargers.
- No boombox: Tesla's command protocol has no message for it. No HomeLink.
- No notifications other than for charging, and those need a Tesla account.

## License

Apache License 2.0; see [LICENSE](LICENSE). The protocol definitions in `app/src/main/proto` are Tesla's, also
under Apache 2.0.
