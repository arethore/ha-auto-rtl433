# Changelog

## Unreleased

- Monitor declared sensors in the browser. The live overview shows the latest local value and reception time for each entity, radio signal quality and the outcome of its last MQTT publish.
- Capture traffic, pause or clear it, and register sensors from the latest values observed for each model and radio ID. Fields from separate frames can be selected together.
- Edit entity metadata and conversions, preview a converted value, and manage the available entity types and device classes. After a battery change, **Replace ID** links the new radio ID to the existing Home Assistant device.
- Change an existing entity’s MQTT output key while preserving its Home Assistant discovery ID. The bridge updates the discovery topic’s payload when the broker is available.
- Start the password-protected console with a minimal YAML configuration. Configure and control the receiver and MQTT independently, including live changes to `reconfigExisting`. The console saves settings to the supplied YAML file and local readings to a sibling `.state.json` file.
