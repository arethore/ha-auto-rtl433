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
