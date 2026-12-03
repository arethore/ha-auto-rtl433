package io.github.arethore.ha_auto_rtl433;

import static org.junit.Assert.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ConcurrentModificationException;
import java.util.concurrent.ArrayBlockingQueue;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.arethore.ha_auto_rtl433.conf.ConfigFile;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class AdminFlowTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    private ObjectNode json(String text) throws Exception {
        return (ObjectNode) Bridge.JSON.readTree(text);
    }

    @Test
    public void preservesLocalReadingsAndHaIdentityAcrossBatteryChangeAndRestart() throws Exception {
        Path path = temp.newFile("config.yaml").toPath();
        Files.copy(Path.of("example_config/config.yaml"), path, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        Bridge bridge = new Bridge(new ConfigFile(path));
        var settings = new Settings(bridge);
        try {
            settings.update("service", json("""
                {"revision":0,"service":"mqtt","operation":"stop"}
                """));
            var traffic = new ArrayBlockingQueue<String>(8);
            bridge.listeners.add(traffic);
            bridge.accept(json("""
                {"model":"Esperanza-EWS","id":"001","temperature_F":68,"battery_ok":1,"snr":16}
                """));
            assertTrue(traffic.remove().contains("temperature_F"));
            bridge.listeners.remove(traffic);
            var first = bridge.snapshot().at("/devices/0/state/measurements");
            assertEquals(20, first.at("/temperature_c/value").asInt());
            assertEquals("MQTT stopped", first.at("/temperature_c/reason").asText());
            settings.update("replace", json("""
                {"revision":1,"index":0,"model":"Esperanza-EWS","rtl433Id":"97","haId":"001"}
                """));
            bridge.accept(json("""
                {"model":"Esperanza-EWS","id":"001","temperature_F":100}
                """));
            assertEquals(first, bridge.snapshot().at("/devices/0/state/measurements"));
            bridge.accept(json("""
                {"model":"Esperanza-EWS","id":"97","temperature_F":32}
                """));
            assertTrue(traffic.isEmpty());
            assertEquals(first.get("battery"), bridge.snapshot().at("/devices/0/state/measurements/battery"));
        } finally { bridge.close(); }
        String saved = Files.readString(path);
        assertTrue(saved.contains("# Example to switch to file logging"));
        assertTrue(saved.contains("haId: '001'"));
        assertFalse(saved.contains("measurements:"));
        var restored = new Bridge(new ConfigFile(path));
        try {
            assertEquals("97", restored.snapshot().at("/devices/0/rtl433Id").asText());
            assertEquals(0.0, restored.snapshot().at("/devices/0/state/measurements/temperature_c/value").doubleValue(), 0);
            assertFalse(restored.file.get().getMqtt().isEnabled());
        } finally { restored.close(); }
    }

    @Test
    public void mergesPartialFramesForEditingAndStartsANewDocumentAfterRadioReplacement() throws Exception {
        Path path = temp.newFile("partial-frames.yaml").toPath();
        Files.writeString(path, """
            rtl433:
              whitelist:
                - {model: LaCrosse-TX, haId: '69', rtl433Id: '69', name: Garden,
                   entities: [{attribute: temperature_C, type: sensor}]}
            """);
        try (var bridge = new Bridge(new ConfigFile(path))) {
            bridge.accept(json("""
                {"model":"LaCrosse-TX","id":69,"temperature_C":12,"snr":19}
                """));
            var sample = bridge.snapshot().at("/devices/0/state/measurements/temperature_c");
            bridge.accept(json("""
                {"model":"LaCrosse-TX","id":69,"humidity":18,"snr":0}
                """));
            var state = bridge.snapshot().at("/devices/0/state");
            assertEquals(json("""
                {"model":"LaCrosse-TX","id":69,"temperature_C":12,"humidity":18,"snr":0}
                """), state.get("frame"));
            assertEquals(sample, state.at("/measurements/temperature_c"));
        }
        try (var bridge = new Bridge(new ConfigFile(path))) {
            bridge.accept(json("""
                {"model":"LaCrosse-TX","id":69,"temperature_C":0,"snr":null}
                """));
            assertEquals(json("""
                {"model":"LaCrosse-TX","id":69,"temperature_C":0,"humidity":18,"snr":null}
                """), bridge.snapshot().at("/devices/0/state/frame"));
            new Settings(bridge).update("replace", json("""
                {"revision":0,"index":0,"model":"LaCrosse-TX","haId":"69","rtl433Id":"72"}
                """));
            var replacement = json("""
                {"model":"LaCrosse-TX","id":72,"humidity":42}
                """);
            bridge.accept(replacement);
            assertEquals(replacement, bridge.snapshot().at("/devices/0/state/frame"));
        }
    }

    @Test
    public void managesEntityTypesWithoutChangingExistingDiscoveries() throws Exception {
        Path path = temp.newFile("types.yaml").toPath();
        Files.writeString(path, """
            rtl433:
              whitelist:
                - {model: Nexus, haId: '01', rtl433Id: '01', name: Door,
                   entities: [{attribute: contact, type: event}]}
            """);
        Bridge bridge = new Bridge(new ConfigFile(path));
        try {
            Settings settings = new Settings(bridge);
            assertEquals(java.util.List.of("sensor", "binary_sensor", "event"),
                    bridge.file.get().availableEntityTypes());
            settings.update("entity-types", json("""
                {"revision":0,"types":["sensor","number"]}
                """));
            assertEquals(java.util.List.of("sensor", "number"), new ConfigFile(path).get().availableEntityTypes());
            var device = json("""
                {"revision":1,"index":0,"model":"Nexus","haId":"01","rtl433Id":"01","name":"Door",
                 "entities":[{"attribute":"contact","type":"event","name":"Contact"},
                             {"attribute":"level","type":"event"}]}
                """);
            try {
                settings.update("device", device);
                fail("A retired type was accepted for a new entity");
            } catch (IllegalArgumentException expected) { assertTrue(expected.getMessage().contains("Choose a type")); }
            ((ObjectNode) device.at("/entities/1")).put("type", "number");
            settings.update("device", device);
            assertEquals("event", bridge.snapshot().at("/devices/0/entities/0/type").asText());
            assertEquals("number", bridge.snapshot().at("/devices/0/entities/1/type").asText());
            try {
                settings.update("entity-types", json("""
                    {"revision":2,"types":["sensor","sensor"]}
                    """));
                fail("Duplicate type");
            } catch (IllegalArgumentException expected) { assertTrue(expected.getMessage().contains("Duplicate")); }
            assertEquals(2, bridge.revision);
        } finally { bridge.close(); }
    }

    @Test
    public void editsAnExistingSensorFromItsLastFrameAndKeepsItsOutputKey() throws Exception {
        Path path = temp.newFile("registered.yaml").toPath();
        Files.writeString(path, """
            rtl433:
              whitelist:
                - {model: Oregon, haId: '42', rtl433Id: '113', name: Garden,
                   entities: [{attribute: temperature, type: sensor, name: Probe}]}
            """);
        Bridge bridge = new Bridge(new ConfigFile(path));
        try {
            bridge.accept(json("""
                {"model":"Oregon","id":113,"temperature":20,"temperature_F":68,"humidity":54}
                """));
            var before = bridge.snapshot().at("/devices/0");
            assertEquals(68, before.at("/state/frame/temperature_F").asInt());
            assertEquals("temperature", before.at("/entities/0/key").asText());
            new Settings(bridge).update("device", json("""
                {"revision":0,"index":0,"model":"Oregon","haId":"42","rtl433Id":"113","name":"Garden probe",
                 "entities":[{"attribute":"temperature_F","type":"sensor","name":"Outdoor temperature",
                              "rename":"temperature","unit":"°C","conversion":"(value-32)*5.0/9"},
                             {"attribute":"humidity","type":"sensor","unit":"%"}]}
                """));
            bridge.accept(json("""
                {"model":"Oregon","id":113,"temperature_F":50,"humidity":51}
                """));
            var after = bridge.snapshot().at("/devices/0");
            assertEquals(before.at("/entities/0/key"), after.at("/entities/0/key"));
            assertEquals(10, after.at("/state/measurements/temperature/value").intValue());
            assertEquals(51, after.at("/state/measurements/humidity/value").intValue());
            var saved = new ConfigFile(path).get().getRtl433().getWhitelist();
            assertEquals(1, saved.size());
            assertEquals("Garden probe", saved.get(0).getName());
            assertEquals("temperature_F", saved.get(0).getAllEntities().get(0).getAttribute());
        } finally { bridge.close(); }
    }

    @Test
    public void editsAndClearsOutputKeyWithoutLosingLegacyReadingOrIdentity() throws Exception {
        Path path = temp.newFile("rename.yaml").toPath();
        Files.writeString(path, """
            rtl433:
              whitelist:
                - {model: Nexus-T, haId: '82', rtl433Id: '82', name: Salon,
                   entities: [{attribute: battery_ok, type: binary_sensor}]}
            """);
        var device = json("""
            {"index":0,"model":"Nexus-T","haId":"82","rtl433Id":"82","name":"Salon",
             "entities":[{"attribute":"battery_ok","type":"binary_sensor","rename":"battery"}]}
            """);
        try (var bridge = new Bridge(new ConfigFile(path))) {
            bridge.accept(json("{\"model\":\"Nexus-T\",\"id\":82,\"battery_ok\":1}"));
            new Settings(bridge).update("device", device.put("revision", 0));
        }
        try (var bridge = new Bridge(new ConfigFile(path))) {
            var settings = new Settings(bridge);
            var row = bridge.snapshot().at("/devices/0");
            assertEquals("battery", row.at("/entities/0/rename").asText());
            assertEquals("battery_ok", row.at("/entities/0/haKey").asText());
            assertEquals(1, row.at("/state/measurements/battery_ok/value").intValue());
            var entity = (ObjectNode) device.at("/entities/0");
            entity.put("rename", "power");
            settings.update("device", device);
            var conflicting = device.deepCopy().put("revision", 1);
            conflicting.withArray("entities").addObject().put("type", "binary_sensor").put("attribute", "battery_ok");
            try {
                settings.update("device", conflicting);
                fail("Duplicate stable identity");
            } catch (IllegalArgumentException expected) { assertTrue(expected.getMessage().contains("already in use")); }
            entity.putNull("rename");
            settings.update("device", device.put("revision", 1));
            var saved = new ConfigFile(path).get().getRtl433().getWhitelist().get(0).getAllEntities().get(0);
            assertNull(saved.getRename());
            assertEquals("battery_ok", saved.getHaKey());
            assertEquals("battery_ok", bridge.snapshot().at("/devices/0/entities/0/key").asText());
        }
    }

    @Test
    public void scopesOptionalDeviceClassesByTypeAndKeepsExistingAssignments() throws Exception {
        Path path = temp.newFile("classes.yaml").toPath();
        Files.writeString(path, """
            rtl433:
              whitelist:
                - {model: Oregon, haId: '42', rtl433Id: '42', name: Garden,
                   entities: [{attribute: pressure, type: sensor, class: pressure}]}
            """);
        Bridge bridge = new Bridge(new ConfigFile(path));
        try {
            Settings settings = new Settings(bridge);
            assertEquals(java.util.List.of("temperature", "humidity", "pressure"),
                    bridge.file.get().availableEntityClasses().get("sensor"));
            settings.update("entity-classes", json("""
                {"revision":0,"type":"sensor","classes":["temperature","voltage"]}
                """));
            var reloaded = new ConfigFile(path).get().availableEntityClasses();
            assertEquals(java.util.List.of("temperature", "voltage"), reloaded.get("sensor"));
            assertEquals(java.util.List.of("battery"), reloaded.get("binary_sensor"));
            var device = json("""
                {"revision":1,"index":0,"model":"Oregon","haId":"42","rtl433Id":"42","name":"Garden","entities":[
                    {"attribute":"pressure","type":"sensor","entityClass":"pressure"},
                    {"attribute":"battery_ok","type":"binary_sensor","entityClass":"voltage"}]}
                """);
            try {
                settings.update("device", device);
                fail("Class belonging to a different type");
            } catch (IllegalArgumentException expected) { assertTrue(expected.getMessage().contains("class")); }
            ((ObjectNode) device.at("/entities/1")).put("entityClass", "battery");
            settings.update("device", device);
            assertEquals("pressure", bridge.snapshot().at("/devices/0/entities/0/entityClass").asText());
            ((ObjectNode) device.at("/entities/1")).putNull("entityClass");
            settings.update("device", device.put("revision", 2));
            assertTrue(bridge.snapshot().at("/devices/0/entities/1/entityClass").isNull());
        } finally { bridge.close(); }
    }

    @Test
    public void rejectsConflictsAndValidatesBeforeChangingDiskOrRuntime() throws Exception {
        Path path = temp.newFile("minimal.yaml").toPath();
        Files.writeString(path, "# receiver settings\ngui: {port: 8080}\n");
        var bridge = new Bridge(new ConfigFile(path));
        try {
            var settings = new Settings(bridge);
            var sensor = json("""
                {"revision":0,"model":"Model","haId":"001","rtl433Id":"001","name":"Freezer","entities":[
                  {"attribute":"snr","type":"sensor","unit":"dB"}]}
                """);
            settings.update("device",sensor);
            String saved = Files.readString(path);
            sensor.put("revision",1);
            try { settings.update("device",sensor); fail("Duplicate identity"); }
            catch (IllegalArgumentException expected) { assertTrue(expected.getMessage().contains("already")); }
            try {
                settings.update("replace",json("""
                    {"revision":1,"index":0,"model":"Other","haId":"001","rtl433Id":"2"}
                    """));
                fail("Incompatible model");
            } catch (IllegalArgumentException expected) { assertEquals("Incompatible model",expected.getMessage()); }
            try {
                settings.update("mode",json("{\"revision\":0,\"enabled\":true}"));
                fail("Stale settings");
            } catch (ConcurrentModificationException expected) { /* Another open form has saved. */ }
            var invalid = sensor.deepCopy().put("haId","other").put("rtl433Id","2");
            ((ObjectNode) invalid.at("/entities/0")).put("conversion", "value +");
            try {
                settings.update("device", invalid);
                fail("Invalid conversion");
            } catch (IllegalArgumentException expected) { assertTrue(expected.getMessage().contains("conversion")); }
            assertEquals(saved,Files.readString(path));
            assertEquals(1,bridge.revision);
            assertEquals("Not configured",bridge.broker.status());
        } finally { bridge.close(); }
    }
}
