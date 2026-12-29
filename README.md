# Tether

**Connect Claude to your Android phone.** Tether lets Claude read your notifications, reply through them,
set alarms and timers, switch Do Not Disturb, check the weather where you are, see what's playing, list
missed calls, hold messages while you're driving, ring your phone when you've lost it, remember where you
parked, and receive anything you share from your phone.

It's two small pieces that you run yourself, for free:

- **`android/`**: a sideloaded Android app (not on the Play Store). It uses Android's own notification
  access and checks in with your server.
- **`worker/`**: a Cloudflare Worker on the free plan. It's the phone's check-in point and a remote MCP
  server that you add to Claude as a custom connector, locked with a passphrase only you know.

No root, no custom ROM, no paid service, no Firebase, no Google Cloud project.

## Features

- **Notifications:** read what's on your phone, grouped by app; swipe them away; reply through an app's
  own Reply button (texts, WhatsApp, Discord and the like). Claude shows you every reply and waits for
  your yes before it sends.
- **Phone control:** Do Not Disturb (with an optional time limit), alarms on chosen days, timers.
- **Status:** battery level, charge and drain rate, next alarm, screen time with top apps and unlocks.
  Claude mentions a low battery on its own.
- **Location and weather:** rough location (about 1 km), forecast from Open-Meteo, US alerts from
  weather.gov. No API keys.
- **Driving mode:** turns on while the Uber Driver app is online or open (or by hand). Claude holds
  anything that isn't urgent and gives you one recap of what came in when the shift ends.
- **Share to Claude:** pick "Send to Claude" in any app's Share menu to send a link, some text, a photo or
  a screenshot. Claude can read it for the next 48 hours.
- **Media:** see what's playing in any app with media controls and press play, pause, next or previous.
- **Missed calls:** read-only list of recent missed calls, with the name your dialer saved.
- **Home screen widget:** shows a short note Claude sets for you (a reminder, a summary, your next
  task) and when the phone last checked in; tap it to open Claude (Claude Duet if installed).

### New in 1.1: Tether's own alarms

- **Hard to sleep through:** full alarm volume every time (put back afterwards), strong vibration, and a
  flashing camera light and screen. It keeps ringing until you hold Stop for 3 seconds, or work out a sum
  if you picked that for the alarm (holding for 10 seconds always works too).
- **Claude can manage them:** list, add, change, turn off, delete, and stop a ringing one when you ask. It
  won't add a second alarm at the same time by accident, and says plainly when the phone hasn't confirmed a change.
- **On the phone, not the server:** the phone keeps the alarms and rings them itself, with no internet, on
  the lock screen, in battery saver, and after a restart before you unlock it.
- The Tether app has its own list too: add, turn on or off, delete, and a 10-second test.

### New in 1.0

- **Live link:** an optional always-on connection, so commands reach the phone in seconds instead of at
  the next check-in. Check-ins carry on as before if the link drops.
- **Find my phone:** Claude can ring the phone at full alarm volume, even on silent or Do Not Disturb.
  **Lost mode** goes further: the phone listens for "Hey Claude", answers out loud and rings.
- **Sound:** ringer (normal, vibrate, silent) and each volume level. **Stream mode** silences the phone
  while you stream and puts everything back afterwards, on demand or on a nightly schedule.
- **Send to phone:** Claude sends a note, link or address as a notification; tapping it opens the link
  or the address in maps.
- **Driving:** a shift can also start from motion (Activity Recognition) or your car's Bluetooth. When
  a drive ends the phone saves where you parked, and before a shift it checks battery, data and location.
  `get_shift_log` adds up your driving hours by day.
- **Hey Claude:** optional on-device wake word that opens Claude hands-free. Audio never leaves the phone.
  Its model files are included; see [Hey Claude](#hey-claude).
- **Bank and payment alerts** as an opt-in (see Privacy), **settings backup** to a file or your server,
  and a new look.

## Tools

| Tool | What it does |
| --- | --- |
| `get_notifications` | Current notifications from allowed apps, grouped by app, with ids |
| `get_notification_log` | Everything that came in over the last 1 to 48 hours, including notifications already swiped away |
| `clear_notification_log` | Empty that log, all of it or one app's, after you say yes |
| `clear_notifications` | Swipe away by id, by app, or all |
| `reply_to_notification` | Reply through a notification's own Reply button, after you approve the words |
| `set_do_not_disturb` | off, priority, alarms or silent, optionally for N minutes |
| `list_alarms` | Tether's own alarms, duplicates, and what rang, was stopped or was missed |
| `add_alarm` / `change_alarm` / `delete_alarm` | Tether's own alarms, once or on chosen days |
| `stop_alarm` | Stops the Tether alarm that is ringing now |
| `set_alarm` | Alarm in the clock app, once or on chosen days (can't be listed or deleted) |
| `set_timer` | Timer in the clock app |
| `get_location` | Last rough location and area name |
| `get_weather` | Now, the next 12 hours, daily forecast, US weather alerts |
| `get_phone_status` | Battery, charging, drain rate, DND, next alarm, permissions, last check-in, command results |
| `get_screen_time` | Today's total, unlocks and top apps, plus 7 daily totals |
| `get_driving_status` | Whether you're driving now, and the last shift |
| `get_shift_recap` | Notifications that came in during a driving shift, oldest first |
| `set_driving_mode` | auto (follow the driver app), on or off |
| `get_shift_log` | Driving hours per day for the last 1 to 92 days, with each shift |
| `get_parked_location` | Where the car was parked when the last drive ended, with a map link |
| `ring_phone` | Find my phone: ring loudly through silent and DND, or stop |
| `set_lost_mode` | Lost mode on or off |
| `set_ringer` | normal, vibrate or silent |
| `set_volume` | Ring, notification, media, alarm and call volume, in percent |
| `set_stream_mode` | Silence the phone for a stream, for N minutes or until turned off |
| `send_to_phone` | A note, link or address as a notification on the phone |
| `list_shared` | What you sent with Share > Send to Claude in the last 48 hours |
| `get_shared` | One shared item in full; pictures come back as images |
| `clear_shared` | Delete shared items by id, or all |
| `get_now_playing` | What's playing in any app with media controls |
| `control_media` | play, pause, toggle, next, previous or stop, optionally in a named app |
| `get_missed_calls` | Missed calls from the last 1 to 48 hours |
| `set_widget_text` | The note on the home screen widget |
| `forget_phone_data` | Deletes everything the server holds from the phone |

## How it works

The phone POSTs to `/device/sync` with a device token. Each check-in sends what changed (new and removed
notifications, phone status, location every 10 minutes, screen time every 15, what's playing, missed
calls, results of earlier commands) and gets back whatever Claude queued.

Check-ins happen 10 seconds after a burst of notifications, about every minute while the screen is on
(or music is playing), and every 15 minutes in the background. So commands land within about a minute
while you're using the phone, and within 15 minutes otherwise. Commands never run twice.

Shared items go to `/device/share` the moment you share them.

With the live link on, the app also keeps a WebSocket open to `/device/live` (it hibernates on the server,
so it costs almost nothing). When Claude queues a command, the server nudges the phone over it and the
phone checks in at once.

## Privacy

What leaves the phone is decided on the phone, and no tool can widen it.

- **Never shared** (can't be turned on in the app): authenticators, password managers and Tether itself.
  Matched by package and by name; see `Filters.kt`.
- **Bank and payment apps** (banks, credit unions, payment and money-transfer apps, wallets, crypto,
  investing, buy-now-pay-later): off unless you turn on "Bank and payment alerts", and then each app is
  still off until you pick it.
- **Off until you turn each on:** texts, chat apps, mail, phone and voicemail, and the Claude app itself,
  since they carry other people's words.
- **Everything else:** on, and can be switched off per app.
- Always skipped: ongoing notifications, calls, group summaries, anything an app marks secret.
- Before anything leaves the phone, sign-in and verification codes, card-like numbers and links carrying
  tokens are hidden. Text is cut to 300 characters; chats keep only their last 3 messages.
- What's playing and missed calls can each be switched off. Missed calls need the Call log permission;
  only the number, the saved name and the time are sent.
- Share to Claude sends only what you share. Text and links get the same code hiding; pictures are sent as
  they are (shrunk to about 1 MB, 5 at a time). Shares from never-shared apps are refused.

Kept on the server (one Durable Object, nothing logged):

- notifications: 48 hours at most, deleted as soon as they're cleared on the phone
- notification log: a copy of each notification for 48 hours, kept after it's cleared, so Claude can recap what came in
- location: the latest point only, rounded to about 1 km
- battery: 24 hours; screen time: 7 days; commands: 24 hours
- driving shifts (with what came in) and shared items: 48 hours; missed calls: the phone's latest list
- driving hours (each shift's start and end only): 400 days; where you parked: the latest spot only, precise
- the app's settings backup: the latest only, never the device token
- Hey Claude audio is processed on the phone and never sent anywhere
- an hourly clean-up enforces this even if the phone goes quiet, and `forget_phone_data` wipes all of it

Locks: Claude signs in with OAuth plus your passphrase (16+ characters, 10 wrong tries an hour). The
phone uses a separate device token (32+ random characters, 20 wrong tries an hour). App backups are off,
so the token never reaches a cloud backup.

## Setup

You need a Cloudflare account (free), Node.js 20+, JDK 17, the Android SDK (platform 35) and an Android
10+ phone.

### 1. Deploy the Worker

```sh
cd worker
npm ci
npm run typecheck
npm run test:e2e                             # optional: 29 end-to-end checks against a local server
npx wrangler secret put CONNECT_PASSPHRASE   # 16+ characters; you type it once when Claude connects
npx wrangler secret put DEVICE_TOKEN         # 32+ random characters, different from the passphrase
npx wrangler deploy                          # or: npx wrangler deploy --domain tether.example.com
```

Set `TIME_ZONE` and `TEMP_UNIT` in `wrangler.jsonc` first if you're not on US Eastern time or prefer
Celsius. Open your Worker's address in a browser: it should say Tether is running.

### 2. Install the app

Download the APK from the [latest release](https://github.com/JaytheEternal/tether-public/releases/latest)
and install it on a 64-bit ARM phone. It comes with no server address; you enter yours in step 3.

Or build it yourself:

```sh
cd android
echo "sdk.dir=/path/to/Android/Sdk" > local.properties
./gradlew assembleRelease
adb install -r app/build/outputs/apk/release/app-release.apk
```

To prefill your server address, add `tetherServer=https://tether.example.com` to
`~/.gradle/gradle.properties` before building. Without a release key, the release build is signed with
your debug key, which is fine for your own phone. To use your own key, put `tetherKeystore`,
`tetherKeystorePassword`, `tetherKeyAlias` and `tetherKeyPassword` in `~/.gradle/gradle.properties`, never
in the repo. Either way, keep the key: updates must be signed with the same one.

### 3. Set up the phone

1. Open Tether, enter your server address and device token, tap Save and sync now.
2. Grant notification access. If Android greys it out, open Settings > Apps > Tether > ⋮ > Allow
   restricted settings and try again (Android does this for every sideloaded app).
3. Grant what you want to use: rough location ("Allow all the time" for weather in the background), call
   log, usage access (screen time and driving detection), Do Not Disturb access, Display over other apps
   (alarms and timers without a tap), and unrestricted battery. For 1.0 features: precise location
   (parking spot), physical activity (driving by motion), nearby devices (car Bluetooth), microphone (Hey
   Claude and lost mode) and alarms and reminders (stream schedule). For Tether's own alarms: notifications and full-screen
   alarms; the app's Permissions list shows each one.
4. Turn on any chat apps you want Claude to see once they show up in the list.
5. Optional: long-press the home screen > Widgets > Tether to add the widget. For one-tap voice, use Claude
   Duet's own Talk widget or quick settings tile; other apps can't start a Duet voice call.

### 4. Connect Claude

In Claude, open Settings > Connectors > Add custom connector and enter `https://<your-worker>/mcp`. Allow
it, type your passphrase, then ask "what's on my phone?".

### Hey Claude

"Hey Claude" is heard on the phone itself; no audio leaves it. The three model files it needs ship in
`android/app/src/main/assets/wakeword/`. They were made for Tether from openly licensed parts (Google's
Apache 2.0 speech_embedding, openWakeWord's Apache 2.0 training code, and CC BY or public-domain audio),
and contain none of openWakeWord's pre-trained models, which are CC BY-NC-SA. `NOTICE.md` in that folder
lists every source and its licence. To retrain them, run `training/hey_claude_data_kaggle.py` and then
`training/hey_claude_release_kaggle.py` as Kaggle notebooks (free T4 GPU, about 1 h and 3 to 5 h).

## Customizing

- **Driver apps:** `Driving.kt` lists the apps that start a driving shift (Uber Driver by default). Add
  others, such as Lyft Driver, there.
- **Privacy lists:** `Filters.kt` holds the never-shared and off-by-default lists.

## Limits

- Without the live link, commands wait for the next check-in. With it, they arrive in seconds, as long
  as Android keeps the app's foreground service running (set its battery use to unrestricted).
- Android's clock apps take "set" from other apps but not "delete", so Tether can't remove alarms set there.
  It can remove its own.
- No app can ring a phone that is off. If it comes back within 30 minutes, a Tether alarm rings then;
  later than that, Tether posts a "Missed alarm" note.
- Force-stopping Tether in Android's settings clears its alarms until you open it again.
- Do Not Disturb on "total silence" mutes every alarm, and Android 15 doesn't let Tether lift it. Tether
  warns you and Claude when it's on. The usual Do Not Disturb lets alarms through.
- Alarms and timers from the background need "Display over other apps"; without it, Tether posts a
  notification you tap to finish.

## Cloudflare free plan

Workers Free allows 100,000 requests a day; a busy day of check-ins is a few thousand. The Durable Object
uses SQLite storage, which is on the free plan.

## Tests

`cd worker && npm ci && npm run test:e2e` runs the whole Claude sign-in, the phone's check-ins, every tool
and the command round trip against `wrangler dev` and a fake weather server, with no network.

## App icon

An original mark drawn as Android vector drawables: a phone tied by a curved line to an amber knot, on
dark green, with a monochrome layer for themed icons.
