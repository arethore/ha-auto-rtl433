package io.github.arethore.ha_auto_rtl433;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.arethore.ha_auto_rtl433.conf.*;
import io.github.arethore.ha_auto_rtl433.conf.Config.Rtl433.WhitelistEntry;
import io.github.arethore.ha_auto_rtl433.mqtt.MqttService;
import java.io.IOException;
import java.util.*;
import java.util.function.Consumer;

final class Settings {
    private final Bridge bridge;

    Settings(Bridge bridge) { this.bridge = bridge; }

    static String required(JsonNode data, String key) {
        String value = data.path(key).asText("").trim();
        if (value.isEmpty()) throw new IllegalArgumentException("Required field: " + key);
        return value;
    }

    void update(String action, ObjectNode body) throws IOException {
        synchronized (bridge) {
            if (body.path("revision").asLong(-1) != bridge.revision)
                throw new ConcurrentModificationException("Settings changed. Reopen this form before saving.");
            switch (action) {
                case "source" -> {
                    String command = body.path("process").asText("").trim();
                    if (!command.isEmpty()) App.buildProcess(command);
                    save(e -> e.set(command, "rtl433", "process"));
                    bridge.restartSource();
                }
                case "mqtt" -> mqtt(body);
                case "entity-types" -> {
                    var types = choices(body.path("types"), "entity type");
                    save(e -> e.set(types, "gui", "entityTypes"));
                }
                case "entity-classes" -> {
                    String type = required(body, "type");
                    if (!bridge.file.get().availableEntityTypes().contains(type))
                        throw new IllegalArgumentException("Select an available entity type");
                    var classes = choices(body.path("classes"), "device class");
                    save(e -> e.set(classes, "gui", "entityClasses", new ConfigFile.Editor.MapKey(type)));
                }
                case "service" -> {
                    String section = required(body, "service");
                    if (!List.of("mqtt", "rtl433").contains(section)) throw new IllegalArgumentException("Unknown service");
                    String operation = required(body, "operation");
                    if (!List.of("start", "stop", "restart").contains(operation)) throw new IllegalArgumentException("Unknown action");
                    save(e -> e.set(!operation.equals("stop"), section, "enabled"));
                    if (section.equals("mqtt")) bridge.broker.restart(); else bridge.restartSource();
                }
                case "mode" -> {
                    boolean enabled = body.path("enabled").asBoolean();
                    save(e -> e.set(enabled, "mqtt", "reconfigExisting"));
                    if (enabled) bridge.broker.refresh(bridge.file.get().getRtl433().getWhitelist());
                }
                case "device", "replace" -> device(action, body);
                default -> throw new IllegalArgumentException("Unknown action");
            }
        }
    }

    private void save(Consumer<ConfigFile.Editor> change) throws IOException {
        bridge.file.update(change);
        bridge.revision++;
    }

    private static List<String> choices(JsonNode values, String label) {
        if (!values.isArray()) throw new IllegalArgumentException("Expected a list of values");
        var choices = new LinkedHashSet<String>();
        for (JsonNode value : values) {
            String name = value.asText("").trim();
            if (!value.isTextual() || !name.matches("[a-zA-Z0-9_-]+"))
                throw new IllegalArgumentException("Use letters, numbers, underscores or hyphens for " + label + " identifiers");
            if (!choices.add(name)) throw new IllegalArgumentException("Duplicate " + label + ": " + name);
        }
        return List.copyOf(choices);
    }

    private void mqtt(ObjectNode body) throws IOException {
        String host = body.path("host").asText("").trim();
        int port = body.path("port").asInt(1883);
        if (port < 1 || port > 65535) throw new IllegalArgumentException("Invalid MQTT port");
        if (!host.isEmpty()) {
            try {
                var uri = new java.net.URI("tcp://" + host + ":" + port);
                if (uri.getHost() == null || uri.getPort() != port || uri.getUserInfo() != null ||
                        !uri.getPath().isEmpty() || uri.getQuery() != null || uri.getFragment() != null)
                    throw new IllegalArgumentException("Invalid MQTT host");
            } catch (java.net.URISyntaxException ex) { throw new IllegalArgumentException("Invalid MQTT host"); }
        }
        save(e -> {
            e.set(host, "mqtt", "host");
            e.set(port, "mqtt", "port");
            e.set(body.path("username").asText(""), "mqtt", "username");
            if (body.has("password")) e.set(body.path("password").asText(), "mqtt", "password");
        });
        bridge.broker.restart();
    }

    private static final Map<String,String> ENTITY_FIELDS = Map.ofEntries(
            Map.entry("attribute","attribute"), Map.entry("name","name"), Map.entry("type","type"),
            Map.entry("entityClass","class"), Map.entry("unit","unit"), Map.entry("rename","rename"),
            Map.entry("valueTemplate","value_template"), Map.entry("onValue","on_value"),
            Map.entry("offValue","off_value"), Map.entry("conversion","conversion"));

    private void device(String action, ObjectNode body) throws IOException {
        var devices = bridge.file.get().getRtl433().getWhitelist();
        String model = required(body, "model"), id = required(body, "rtl433Id"), haId = required(body, "haId");
        int index = body.path("index").asInt(devices.size());
        boolean editing = body.has("index");
        if (editing && (index < 0 || index >= devices.size())) throw new IllegalArgumentException("Sensor not found");
        if (editing) {
            var old = devices.get(index);
            if (!old.getModel().equalsIgnoreCase(model)) throw new IllegalArgumentException("Incompatible model");
            if (!old.getHaId().equals(haId)) throw new IllegalArgumentException("Home Assistant ID does not match");
            if (!action.equals("replace") && !old.getRtl433Id().equals(id))
                throw new IllegalArgumentException("Use Replace ID to change the radio ID");
        }
        if (action.equals("replace") && !editing) throw new IllegalArgumentException("Select a registered sensor");
        String identity = MqttService.sanitize(model) + "_" + MqttService.sanitize(haId);
        for (int i = 0; i < devices.size(); i++) {
            if (i == index) continue;
            var other = devices.get(i);
            if (model.equalsIgnoreCase(other.getModel()) && id.equalsIgnoreCase(other.getRtl433Id()))
                throw new IllegalArgumentException("This radio ID is already registered for this model");
            if (Bridge.deviceKey(other).equals(identity)) throw new IllegalArgumentException("Home Assistant identity already in use");
        }
        if (action.equals("replace")) {
            save(e -> e.set(id, "rtl433", "whitelist", index, "rtl433Id"));
            return;
        }
        JsonNode entities = body.path("entities");
        if (!entities.isArray() || entities.isEmpty()) throw new IllegalArgumentException("Add at least one entity");
        var oldEntities = editing ? devices.get(index).getAllEntities() : List.<WhitelistEntry.Entity>of();
        var availableTypes = bridge.file.get().availableEntityTypes();
        var availableClasses = bridge.file.get().availableEntityClasses();
        if (entities.size() < oldEntities.size()) throw new IllegalArgumentException("Missing existing entity");
        Set<String> keys = new HashSet<>();
        Set<String> identityKeys = new HashSet<>();
        Map<Integer, String> pinnedKeys = new HashMap<>();
        List<Integer> changed = new ArrayList<>();
        boolean nameChanged = editing && !Objects.equals(devices.get(index).getName(), body.path("name").asText());
        for (int j = 0; j < entities.size(); j++) {
            var entity = entities.get(j);
            String attribute = required(entity, "attribute"), type = required(entity, "type");
            if (j >= oldEntities.size() && (!entity.path("type").isTextual() ||
                    !availableTypes.contains(entity.get("type").textValue())))
                throw new IllegalArgumentException("Choose a type listed under Administration → Entities");
            if (entity.hasNonNull("entityClass")) {
                var name = entity.get("entityClass");
                String oldClass = j < oldEntities.size() ? oldEntities.get(j).getEntityClass() : null;
                if (!name.isTextual() || (!name.asText().isEmpty() && !name.asText().equals(oldClass)
                        && !availableClasses.getOrDefault(type, List.of()).contains(name.asText())))
                    throw new IllegalArgumentException("Choose a device class listed for " + type);
            }
            var old = j < oldEntities.size() ? oldEntities.get(j) : null;
            String rename = entity.has("rename") || old == null ? entity.path("rename").asText("") : old.getRename();
            String key = MqttService.outputKey(attribute, rename);
            if (key.isBlank() || !keys.add(key)) throw new IllegalArgumentException("Empty or duplicate entity key");
            String haKey = old == null ? key : MqttService.identityKey(old);
            if (!identityKeys.add(haKey)) throw new IllegalArgumentException("Home Assistant entity key already in use: " + haKey);
            if (old != null && old.getHaKey() == null && !haKey.equals(key)) pinnedKeys.put(j, haKey);
            String formula = entity.path("conversion").asText("");
            if (!formula.isBlank()) try { Conversion.compile(formula); }
            catch (RuntimeException ex) { throw new IllegalArgumentException("Invalid conversion: " + ex.getMessage()); }
            if (old != null) {
                if (!old.getType().equals(type))
                    throw new IllegalArgumentException("Keep the Home Assistant type of existing entities");
                JsonNode original = Bridge.JSON.valueToTree(old);
                if (nameChanged || ENTITY_FIELDS.keySet().stream().anyMatch(k ->
                        entity.has(k) && !Objects.equals(original.get(k), entity.get(k)))) changed.add(j);
            }
        }
        save(e -> {
            if (!editing) {
                e.set(model, "rtl433", "whitelist", index, "model");
                e.set(haId, "rtl433", "whitelist", index, "haId");
                e.set(id, "rtl433", "whitelist", index, "rtl433Id");
            }
            e.set(required(body,"name"), "rtl433", "whitelist", index, "name");
            for (int j = 0; j < entities.size(); j++) {
                if (pinnedKeys.containsKey(j)) e.set(pinnedKeys.get(j), "rtl433","whitelist",index,"entities",j,"haKey");
                JsonNode item = entities.get(j);
                JsonNode original = j < oldEntities.size() ? Bridge.JSON.valueToTree(oldEntities.get(j)) : Bridge.JSON.nullNode();
                for (var field : ENTITY_FIELDS.entrySet()) {
                    JsonNode value = item.path(field.getKey());
                    if (value.isMissingNode()) continue;
                    if (value.equals(original.path(field.getKey())) || (value.isNull() && !original.hasNonNull(field.getKey()))) continue;
                    e.set(Bridge.JSON.convertValue(value, Object.class),
                            "rtl433","whitelist",index,"entities",j,field.getValue());
                }
            }
        });
        if (!changed.isEmpty()) {
            var current = bridge.file.get().getRtl433().getWhitelist().get(index);
            var subset = new WhitelistEntry();
            subset.setModel(current.getModel()); subset.setHaId(current.getHaId()); subset.setName(current.getName());
            subset.setEntities(changed.stream().map(current.getAllEntities()::get).toList());
            bridge.broker.refresh(List.of(subset));
        }
    }
}
