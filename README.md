# ha-auto-rtl433

![License](https://img.shields.io/badge/License-MIT-blue.svg)
![Java](https://img.shields.io/badge/Java-21%2B-orange.svg)

`ha-auto-rtl433` reads JSON frames from [rtl_433](https://github.com/merbanan/rtl_433). Its web console shows what the receiver hears and lets you choose which sensors to publish to [Home Assistant](https://www.home-assistant.io/) through MQTT discovery. You can inspect traffic and configure sensors before connecting a broker.

See the [changelog](CHANGELOG.md) for user-facing changes.

The [GitHub releases](https://github.com/arethore/ha-auto-rtl433/releases) include the runnable `-all.jar` and its SHA-256 checksum starting with v1.2.0. Maintainers publish a version by merging the versioned POM and changelog into `main`, then pushing its matching `vX.Y.Z` tag. The release workflow runs the Maven tests before uploading the files.

## Features

- Auto-discovers Home Assistant entities from rtl_433 payloads.
- Applies flexible conversions using AviatorScript expressions.
- Keeps a lightweight yet resilient MQTT connection with automatic recovery.
- Includes a LAN admin console with live traffic inspection and persistent local readings.

```mermaid
flowchart LR
    rtl[rtl_433<br/>RF sensors] --> app[ha-auto-rtl433<br/>parsing + conversions]
    app --> mqtt[MQTT broker<br/>state + availability topics]
    mqtt --> ha[Home Assistant<br/>MQTT discovery]
```

## Start the admin console

To build from source, use Maven and JDK 21 or later. Run the following commands from the repository root. The service account needs write access to the directory containing its working configuration.

```bash
mvn package
cp -n example_config/minimal.yaml config.yaml
java -jar target/ha-auto-rtl433-1.2.0-all.jar config.yaml
```

Open `http://<server-address>:8080` and sign in with the initial password `admin`. Change it under **Administration → Access**. The authenticated console can configure and launch a process under the service account. Use it on your trusted LAN. For HTTPS access, put it behind an HTTPS reverse proxy. Set `gui.bind: 127.0.0.1` for a loopback-only listener, or set `gui.port` to change the port. The default listener accepts LAN connections.

- **Sensors** shows each declared device, last readings and reception times per entity, radio levels, and the delivery result for each measurement. The **Live updates** switch starts enabled. Switch it off to freeze the overview while reception and MQTT continue, then switch it on to see the latest readings immediately. The console uses English labels and formats timestamps in the browser’s locale and time zone. Signal quality follows SNR. Include `-M level` in your receiver command to obtain RSSI, SNR and noise.
- **Traffic** starts a fresh capture when opened. Pause stops collection for that view. Resume starts with new frames and Clear empties the list. Each row merges the frames received for one model and radio ID. For example, a LaCrosse-TX can report temperature and humidity in separate frames. **Add to whitelist** offers both attributes with their latest values. Use **Replace ID** after a battery change. The stable HA ID and entity identities survive the change.
- **Administration** controls the receiver and MQTT independently. Save a command such as `rtl_433 -F json -M level` to start reception. The first launch needs neither radio hardware nor a broker. A manual stop persists in the corresponding YAML section as `enabled: false`. Enable **Update existing Home Assistant entities** to publish current discovery metadata immediately and propagate edits while running.

The console writes configuration changes atomically to the YAML file passed at launch. Latest readings and push timestamps live in a sibling file, e.g. `config.yaml.state.json`. Back up both files to preserve configuration and local state. During a broker outage the console keeps receiving locally. Publishing resumes with the next measurement after reconnection. Measurements missed during the outage are discarded for MQTT delivery.

### Try it without hardware or MQTT

Create an empty file with `touch frames.jsonl`. In **Administration**, set the receiver command to `tail -n 0 -f /absolute/path/to/frames.jsonl`. Open **Traffic** and append a sample from another terminal in the file’s directory.

```bash
echo '{"model":"Demo-TH","id":"001","temperature_F":68,"humidity":54,"rssi":-28,"snr":16,"noise":-44}' >> frames.jsonl
```

Choose **Add to whitelist**, select the fields and save. Append another sample to see its local readings in **Sensors**. To test a battery change, emit a new ID with the same model, use **Replace ID**, then emit the new ID again.

### Edit a registered sensor

Choose **Sensors → Edit sensor**, or **Edit sensor** on a known row in **Traffic**. Expand an entity to edit its name, source attribute, output key, class, unit, conversion or binary settings. Use **Add observed attributes** to select additional fields, or add an attribute manually. In Traffic, the conversion preview uses the latest raw value of each field from the current capture. In Sensors, it uses the values collected for the registered radio ID across frames and restarts. A test value can be entered at any time.

**Save sensor** writes the declaration to the YAML file and applies it to incoming frames. Editing **Output key (rename)** changes the MQTT state topic. Clear the field to use the source attribute. The GUI preserves the Home Assistant unique ID and the last local reading. If MQTT is offline, discovery switches to the saved topic on reconnect. With `reconfigExisting` enabled, edited metadata is also published to Home Assistant.

## MQTT discovery

When configured, the bridge publishes retained discovery payloads under `homeassistant/<component>/<unique_id>/config`, measurements under `rtl_433/devices/<model_haId>/<output_key>/state`, and availability under `rtl_433/service/status`. The first discovery uses deterministic IDs. Switch on `mqtt.reconfigExisting` in the console to apply friendly names to known entities. Configuration updates made during a disconnection apply when the broker reconnects.

### Move an existing installation

Copy the running installation’s `config.yaml` to a directory writable by the new service account. Keep the existing `model`, `haId` and entity declarations so Home Assistant can match their discovery IDs. Copy the sibling `config.yaml.state.json` if you want the new console to show the previous local readings immediately. The existing `logback` section applies at startup. With `file: null`, Java logs go to standard output.

When staging a second receiver, set `mqtt.enabled: false` in its copy **before the first start**. Check reception in **Sensors**, stop MQTT on the old instance, then start MQTT on the new one. Check for an **OK** push and a new reading on the existing Home Assistant entity.

## Configuration

Start with the [minimal configuration](example_config/minimal.yaml) for a GUI-only instance. The [full example](example_config/config.yaml) includes a receiver, broker and six sensor declarations. An excerpt follows.

```yaml
logback:
  level: info
  format: text
  timestamp: true
  color: true
  file: null
  # Example to switch to file logging with rotation:
  # file: /var/log/ha_auto_rtl433/ha_auto_rtl433.log
  # rolling_pattern: /var/log/ha_auto_rtl433/ha_auto_rtl433.%d{yyyy-MM-dd}.%i.log
  # max_file_size: 10MB
  # max_history: 14

mqtt:
  host: 192.168.30.3
  port: 1883
  username: mqtt
  password: password
  reconfigExisting: true
  queueCapacity: 256

rtl433:
  process: "rtl_433 -F json -M level"
  whitelist:
    - model: Esperanza-EWS
      haId: "001"
      rtl433Id: "001"
      name: Fridge Thermometer
      entities:
        - attribute: temperature_F
          rename: temperature_C
          name: Temperature
          type: sensor
          class: temperature
          unit: "°C"
          conversion: "round(((value - 32) * 5 / 9) * 10) / 10"
```

### Key sections

- **logback** – optional logging preferences. Leave `file` as `null` for console logging or supply a path plus rotation settings.
- To log to disk with rotation, uncomment the example block in `example_config/config.yaml` and adjust the paths (`file`, `rolling_pattern`, `max_file_size`, `max_history`). The pattern shown creates `/var/log/ha_auto_rtl433/ha_auto_rtl433.log`, rotates daily or when the size exceeds 10 MB, and retains 14 daily periods.
- **mqtt** – connection credentials, the discovery reconfiguration toggle, the back-pressure queue size for publishes, and the optional `availabilityHeartbeatSeconds` (defaults to 60 s; values below 5 are ignored) that keeps the status topic fresh.
- **rtl433.process** – command executed to obtain JSON lines. Arguments support standard quoting (`rtl_433 -F json -M level`, `"/usr/bin/rtl_433" "-F" "json"`), so you can keep complex invocations in a single string.
  For network relays, you can point to tools such as `nc 192.168.30.4 55000`.
- **rtl433.whitelist** – list of devices to expose. Each device entry declares a stable Home Assistant identifier (`haId`) and the current radio identifier (`rtl433Id`). Quote IDs such as `"001"` to preserve leading zeros. Each entity then specifies the component type (`sensor`, `binary_sensor`, …), the rtl_433 attribute to read, optional renaming/conversion, and metadata such as `device_class` or units.

### Entity types and device classes

In **Administration → Entities**, edit the choices offered for new entities and save. Select a type under **Device classes for** to edit its optional classes. The lists initially include `sensor` (temperature, humidity), `binary_sensor` (battery), and values found in the whitelist. Removing a choice keeps existing entity declarations intact. The editor offers **None** for an entity without a device class.

Saved choices are applied immediately and stored in the same YAML file. For example:

```yaml
gui:
  entityTypes: [sensor, binary_sensor]
  entityClasses:
    sensor: [temperature, humidity]
    binary_sensor: [battery]
```

### Entity configuration reference

For every entry in `rtl433.whitelist` you can describe one or more entities with the following keys:

| Field                    | Description                                                                                                                                                                                                |
| ------------------------ | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `attribute`              | Name of the rtl_433 field to extract from the JSON payload.                                                                                                                                                |
| `haKey`                  | Written by the GUI when an existing output key changes. Preserves the original Home Assistant identity across edits and restarts. |
| `rename`                 | Optional output key used in the MQTT state topic. Its initial value also determines the HA unique ID. Defaults to `attribute`. For example, read `temperature_F`, convert to Celsius, and use `temperature_C` as the output key.                                         |
| `name`                   | Friendly name that appears in Home Assistant.                                                                                                                                                              |
| `type`                   | Home Assistant component type (`sensor`, `binary_sensor`, …).                                                                                                                                              |
| `class`                  | Optional Home Assistant `device_class`.                                                                                                                                                                    |
| `unit`                   | Unit of measurement for sensors.                                                                                                                                                                           |
| `value_template`         | Home Assistant Jinja template evaluated on the raw MQTT payload. Handy for binary sensors (`"{{ 'ON' if value \| int == 1 else 'OFF' }}"`).                                                                |
| `conversion`             | Expression evaluated **before** publishing using [AviatorScript](https://github.com/killme2008/aviatorscript). The environment exposes a `value` variable and a helper `round()` function for convenience. |
| `on_value` / `off_value` | Payloads Home Assistant should interpret as ON and OFF for this binary sensor.                                                                                                       |

You can combine `conversion` and `value_template`: the conversion runs first in the JVM, then the resulting value is handed to Home Assistant which can still apply a template if desired.

## License

This project is licensed under the [MIT License](./LICENSE) — see the file for details.

## Third-Party Licenses

This project uses open-source libraries under permissive licenses:

| Library                                                              | License    |
| -------------------------------------------------------------------- | ---------- |
| [JUnit 4.11](https://github.com/junit-team/junit4)                   | EPL 1.0    |
| [SnakeYAML 2.4](https://bitbucket.org/asomov/snakeyaml)              | Apache 2.0 |
| [Jackson Databind 2.17.2](https://github.com/FasterXML/jackson)      | Apache 2.0 |
| [Eclipse Paho MQTT 1.2.5](https://github.com/eclipse/paho.mqtt.java) | EPL 1.0    |
| [Aviator 5.4.1](https://github.com/killme2008/aviatorscript)         | Apache 2.0 |
| [SLF4J 2.0.13](https://www.slf4j.org/)                               | MIT        |
| [Logback Classic 1.5.6](https://logback.qos.ch/)                     | EPL 1.0    |

All listed licenses are compatible with the [MIT License](./LICENSE) of this project.

## Community

Feedback and pull requests are welcome, but please start with an issue describing your use case so we can align on the approach.
