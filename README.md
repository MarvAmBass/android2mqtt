# android2mqtt

Publishes Android device telemetry — battery first and foremost — to an MQTT
broker, with Home Assistant MQTT discovery so the entities appear by themselves,
and/or serves the same values over HTTP for Prometheus-style scraping.

Push, pull, or both: each is switched on and configured on its own.

Built for one job: knowing the battery state of a phone that lives on a charger,
so something else can switch that charger. It does not need an account, it does
not talk to any server but the broker you name, and it cannot be told to do
anything by the broker.

## Design

**No dependencies.** Not one. The release APK is about 100 KB.

* MQTT 3.1.1 is implemented in [`Mqtt.kt`](app/src/main/java/io/github/marvambass/android2mqtt/Mqtt.kt),
  about 230 lines. The app only ever needs CONNECT, PUBLISH, PINGREQ and
  DISCONNECT; a full client library would add a megabyte and a pile of code
  nobody here reads to deliver four packet types. The packet encoder is covered by
  [byte-level tests](app/src/test/java/io/github/marvambass/android2mqtt/MqttTest.kt) that
  check it field by field against the OASIS specification, and CI runs them
  before anything else.
* The HTTP endpoint is about 260 lines in
  [`MetricsServer.kt`](app/src/main/java/io/github/marvambass/android2mqtt/MetricsServer.kt).
  `com.sun.net.httpserver` does not exist on Android, and a web server to answer
  one GET would cost more than the whole app. It is covered by tests that speak
  to it over a real socket, and was checked against `curl` as well.

  In total 38 tests cover the two hand-written protocols, the exposition format
  and which values a fresh install publishes. They are not decoration: writing
  them turned up two bugs a real client would have hit, and one case where the
  app asked for a permission it had been designed not to need.
* JSON comes from `org.json` in the Android framework.
* The interface is plain `android.app.Activity` and `findViewById`. AppCompat
  and Material would be larger than the rest of the app together.

**It expects the connection to break.** A phone moves in and out of sleep, and
a broker that has stopped waiting does not announce it: the next write
disappears into the kernel buffer and looks like a success. So a cycle begins
with a PINGREQ, the one exchange whose answer proves the link is alive in both
directions, and a cycle that fails anyway reconnects and sends again at once
rather than waiting for the next interval. That difference matters more than it
sounds. By the time a skipped cycle came round again, the broker had published
the will, and the consumer showed the device as unavailable on nothing but this
app's own bookkeeping. The dashboard counts the reconnects, so a broker that
keeps dropping the connection becomes visible instead of merely being felt.

**Read only, in both directions.** The MQTT client never subscribes, and the
HTTP endpoint serves `GET` and `HEAD` and nothing else. That is a security
property rather than an omission: there is no code path by which anything
arriving from the broker or from a scraper could make the phone act. A phone
with this app installed can report, and nothing else.

**One state document.** All values go out as a single JSON object on
`<base>/state`, and Home Assistant picks them apart with `value_template`. One
publish per interval instead of fourteen.

**Availability.** `<base>/LWT` carries `Online` / `Offline`, retained — the
spelling most MQTT firmware uses, so one subscription to `+/+/LWT` reads every
device on a broker alike. The MQTT keep-alive is set to twice the publish interval, so if
the app is suspended the broker itself publishes `Offline` after about 1.5× that
— which is exactly the staleness signal a consumer needs.

## What it publishes

Everything except the last two needs **no permission at all**.

| Key | Entity | Unit | Notes |
|---|---|---|---|
| `battery_level` | Battery level | % | `device_class: battery` |
| `battery_state` | Battery state | | charging / discharging / full / not_charging |
| `charging` | Charging | | binary sensor |
| `charger` | Charger | | ac / usb / wireless / none |
| `battery_temperature` | Battery temperature | °C | |
| `battery_voltage` | Battery voltage | V | diagnostic |
| `battery_health` | Battery health | | diagnostic |
| `screen_on` | Screen on | | binary sensor |
| `uptime` | Uptime | h | diagnostic |
| `storage_free` | Storage free | GB | diagnostic |
| `memory_free` | Memory free | MB | diagnostic |
| `network_type` | Network type | | wifi / cellular / ethernet / vpn / offline |
| `wifi_ssid` | WiFi SSID | | **needs location permission** |
| `wifi_signal` | WiFi signal | dBm | **needs location permission** |

Everything except the two WiFi values is on by default. Each has a checkbox,
with
*All on* / *All off* to get to a short list quickly. Deselecting a value blanks
its retained discovery document, so the entity disappears from Home Assistant
rather than lingering with no data.

The two WiFi values are the only ones Android gates behind a permission
(`ACCESS_FINE_LOCATION`, required for SSID and signal strength since Android
8.1). They stay off until you tick them, and *All on* will not request the
permission on your behalf.

## Setup

The app has three tabs.

**Settings** — the device name, then the two transports, each with its own
switch:

* *Publish to an MQTT broker*: host, port, base topic, interval, and optional
  credentials. Many home brokers need none.
* *Serve values over HTTP*: a port (1024 or above; 9100 by default, matching
  node_exporter) and optional basic authentication.

At least one of the two has to be on. Either alone is a complete setup.

**Values** — all fourteen values with their current readings and a checkbox
each. They refresh whether or not the collector is running, so you can see what
would go out before committing to it.

**Dashboard** — what is running and where it can be reached, the autostart
switch, and anything still needing permission: battery optimisation,
notifications, and location if a WiFi value is selected.

Press **Start**. A notification appears showing the current battery reading;
that notification is what keeps Android from suspending the collector.

Neither connection is encrypted: MQTT runs over plain TCP, and HTTP basic
authentication only base64-encodes the credentials. Use this on a network you
trust.

## The HTTP endpoint

Switched off by default. When on, the current values are served at
`http://<phone>:<port>/metrics` in the Prometheus text exposition format,
collected **per scrape** rather than cached from the last publish — so a slow
MQTT interval does not make the endpoint stale.

```
# HELP android2mqtt_up Whether the exporter is responding
# TYPE android2mqtt_up gauge
android2mqtt_up{device="phone"} 1
# HELP android2mqtt_battery_level_percent Battery level
# TYPE android2mqtt_battery_level_percent gauge
android2mqtt_battery_level_percent{device="phone"} 73
# HELP android2mqtt_charging Charging
# TYPE android2mqtt_charging gauge
android2mqtt_charging{device="phone"} 1
# HELP android2mqtt_battery_state Battery state
# TYPE android2mqtt_battery_state gauge
android2mqtt_battery_state{device="phone",value="charging"} 1
```

Numbers become gauges, booleans a 0/1 gauge, and text follows the standard enum
pattern — a constant 1 carrying the value as a label, so
`android2mqtt_battery_state{value="charging"}` can be selected on directly.
`android2mqtt_up` is always present.

**One deliberate deviation from convention:** values are served exactly as they
are, with the unit appended to the name (`_celsius`, `_gigabytes`, `_hours`)
rather than converted to Prometheus base units (`_seconds`, `_bytes`).
Converting would make the HTTP endpoint report different numbers than MQTT for
the same reading, and two sets of figures for one measurement is a worse
surprise than an unconventional suffix.

A scrape config:

```yaml
scrape_configs:
  - job_name: phone
    scrape_interval: 60s
    static_configs:
      - targets: ['192.168.1.50:9100']
    basic_auth:          # only if you switched authentication on
      username: scraper
      password: s3cret
```

Behaviour worth knowing:

* `GET` and `HEAD` only. Anything else is refused with `405` before the request
  body is even looked at.
* `/` serves a two-line hint naming the real path, anything else is `404`.
* With credentials configured, an anonymous request gets `401` with a
  `WWW-Authenticate` challenge, and the body is not leaked even partially.
  Credentials are compared in constant time, so response timing does not reveal
  how much of a guess was right.
* Every socket has a read timeout, the request head is capped at 8 KiB, and
  connections are served by a bounded pool — so a client that connects and says
  nothing, or floods headers, cannot hold the endpoint.
* The port must be 1024 or above: binding below that needs root.

## Battery optimisation — read this

Without an exemption, Android suspends the collector within minutes of the
screen going off, and the values silently stop updating. The app shows a
warning with an **Exempt** button that opens the system dialog.

Things worth knowing:

* **Google Play forbids** `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` for all but a
  few app categories, so this app is distributed through F-Droid and direct
  download, not Play.
* The exemption only stops **the system** from deferring this app. Several
  vendors add their own killers on top, which have to be switched off by hand:
  MIUI "Autostart", Huawei "Protected apps", Samsung "Sleeping apps", OnePlus
  "Battery optimisation". [dontkillmyapp.com](https://dontkillmyapp.com) lists
  the steps per manufacturer. Stock and Android One devices are largely free of
  this.
* On some builds the direct dialog does not exist. The app then opens the
  settings list instead, and if that is missing too it says so rather than
  failing silently.
* Even with the exemption, Android may kill the process under memory pressure.
  The service is `START_STICKY` and restarts after a reboot if it was running,
  but **a consumer should still treat a stale reading as unknown** — see the
  automation note below.

## Home Assistant

Entities appear automatically through MQTT discovery; no YAML is needed. They
group under one device named after the device name you set.

A charge window — keep a phone between 40 % and 80 % by switching its socket —
looks like this. Note the third trigger:

```yaml
automation:
  - alias: Phone charge window
    triggers:
      - trigger: numeric_state
        entity_id: sensor.myphone_battery_level
        below: 40
      - trigger: numeric_state
        entity_id: sensor.myphone_battery_level
        above: 80
      # Without this the socket can stay off forever: once the phone is flat it
      # cannot report, so no further trigger would ever fire. Treat "no longer
      # reporting" as "switch the charger on", never as "leave it off".
      - trigger: state
        entity_id: sensor.myphone_battery_level
        to: ["unknown", "unavailable"]
        for: "00:15:00"
    actions:
      - choose:
          - conditions:
              - condition: numeric_state
                entity_id: sensor.myphone_battery_level
                above: 80
            sequence:
              - action: switch.turn_off
                target: { entity_id: switch.phone_socket }
        default:
          - action: switch.turn_on
            target: { entity_id: switch.phone_socket }
```

## Building

Needs a JDK 17 and the Android SDK (platform 35). No Android Studio required.

```sh
export ANDROID_HOME=/path/to/android-sdk
./gradlew testDebugUnitTest    # MQTT packets, HTTP endpoint, exposition format
./gradlew assembleDebug        # installable, debug-signed
./gradlew assembleRelease      # shrunk with R8, ~100 KB
```

The release build is unsigned unless `ANDROID2MQTT_KEYSTORE` and the matching
password variables are set. F-Droid signs with its own key and ignores all of
this.

## Releases

Pushing a tag `v*` builds a release APK and publishes it to GitHub Releases with
its SHA-256 sum. Signing is optional: set the repository secrets
`KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS` and `KEY_PASSWORD` to get a
signed, installable APK; without them the release says plainly that the APK is
unsigned and cannot be installed.

```sh
keytool -genkeypair -v -keystore release.jks -alias android2mqtt \
        -keyalg RSA -keysize 4096 -validity 10000
base64 -i release.jks | pbcopy   # paste into the KEYSTORE_BASE64 secret
```

Keep `release.jks` safe and out of the repository: losing it means no existing
installation can ever be upgraded in place again.

## Licence

GPL-3.0-or-later. See [LICENSE](LICENSE).

The app bundles no third-party library, so there is nothing else to comply
with beyond the Kotlin metadata the compiler emits, which is Apache-2.0.
