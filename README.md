# Tether

**Connect Claude to your Android phone.** Tether lets Claude read your notifications, reply through them,
set alarms and timers, switch Do Not Disturb, check the weather where you are, see what's playing, list
missed calls, hold messages while you're driving, and receive anything you share from your phone.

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
  task) and when the phone last checked in.

## Tools

| Tool | What it does |
| --- | --- |
| `get_notifications` | Current notifications from allowed apps, grouped by app, with ids |
| `clear_notifications` | Swipe away by id, by app, or all |
| `reply_to_notification` | Reply through a notification's own Reply button, after you approve the words |
| `set_do_not_disturb` | off, priority, alarms or silent, optionally for N minutes |
| `set_alarm` | Alarm in the clock app, once or on chosen days |
| `set_timer` | Timer in the clock app |
| `get_location` | Last rough location and area name |
| `get_weather` | Now, the next 12 hours, daily forecast, US weather alerts |
| `get_phone_status` | Battery, charging, drain rate, DND, next alarm, permissions, last check-in, command results |
| `get_screen_time` | Today's total, unlocks and top apps, plus 7 daily totals |
| `get_driving_status` | Whether you're driving now, and the last shift |
| `get_shift_recap` | Notifications that came in during a driving shift, oldest first |
| `set_driving_mode` | auto (follow the driver app), on or off |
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

## Privacy

What leaves the phone is decided on the phone, and no tool can widen it.

- **Never shared** (can't be turned on in the app): banks and credit unions, payment and money-transfer
  apps, wallets, crypto and investing apps, buy-now-pay-later apps, authenticators and password managers.
  Matched by package and by name; see `Filters.kt`.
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
- location: the latest point only, rounded to about 1 km
- battery: 24 hours; screen time: 7 days; commands: 24 hours
- driving shifts and shared items: 48 hours; missed calls: the phone's latest list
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
npm run test:e2e                             # optional: 21 end-to-end checks against a local server
npx wrangler secret put CONNECT_PASSPHRASE   # 16+ characters; you type it once when Claude connects
npx wrangler secret put DEVICE_TOKEN         # 32+ random characters, different from the passphrase
npx wrangler deploy                          # or: npx wrangler deploy --domain tether.example.com
```

Set `TIME_ZONE` and `TEMP_UNIT` in `wrangler.jsonc` first if you're not on US Eastern time or prefer
Celsius. Open your Worker's address in a browser: it should say Tether is running.

### 2. Build and install the app

```sh
cd android
echo "sdk.dir=/path/to/Android/Sdk" > local.properties
./gradlew assembleRelease
adb install -r app/build/outputs/apk/release/app-release.apk
```

To prefill your server address, add `tetherServer=https://tether.example.com` to
`~/.gradle/gradle.properties` before building. The release build is signed with your debug key, which is
fine for your own phone; keep that key, since updates must be signed with the same one.

### 3. Set up the phone

1. Open Tether, enter your server address and device token, tap Save and sync now.
2. Grant notification access. If Android greys it out, open Settings > Apps > Tether > ⋮ > Allow
   restricted settings and try again (Android does this for every sideloaded app).
3. Grant what you want to use: rough location ("Allow all the time" for weather in the background), call
   log, usage access (screen time and driving detection), Do Not Disturb access, Display over other apps
   (alarms and timers without a tap), and unrestricted battery.
4. Turn on any chat apps you want Claude to see once they show up in the list.
5. Optional: long-press the home screen > Widgets > Tether to add the widget.

### 4. Connect Claude

In Claude, open Settings > Connectors > Add custom connector and enter `https://<your-worker>/mcp`. Allow
it, type your passphrase, then ask "what's on my phone?".

## Customizing

- **Driver apps:** `Driving.kt` lists the apps that start a driving shift (Uber Driver by default). Add
  others, such as Lyft Driver, there.
- **Privacy lists:** `Filters.kt` holds the never-shared and off-by-default lists.

## Limits

- Commands wait for the next check-in. Instant delivery would need Firebase Cloud Messaging.
- Android's clock apps take "set" from other apps but not "delete", so Tether can't remove alarms.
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

## License

MIT; see [LICENSE](LICENSE).
