package io.github.arethore.ha_auto_rtl433;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.arethore.ha_auto_rtl433.conf.*;
import io.github.arethore.ha_auto_rtl433.conf.Config.Rtl433.WhitelistEntry;
import io.github.arethore.ha_auto_rtl433.mqtt.MqttService;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import org.slf4j.*;

final class Bridge implements AutoCloseable {
    static final ObjectMapper JSON = new ObjectMapper();
    private static final Logger LOG = LoggerFactory.getLogger(Bridge.class);
    final ConfigFile file;
    final Broker broker;
    final Set<BlockingQueue<String>> listeners = ConcurrentHashMap.newKeySet();
    private final ScheduledExecutorService writer = Executors.newSingleThreadScheduledExecutor();
    private final ObjectNode devices;
    private Process source;
    private String sourceStatus = "Stopped";
    private boolean dirty;
    private long readingVersion;
    long revision;

    Bridge(ConfigFile file) throws IOException {
        this.file = file;
        broker = new Broker(file::get);
        devices = Files.exists(file.statePath()) ? (ObjectNode) JSON.readTree(file.statePath().toFile())
                : JSON.createObjectNode();
        for (var device : devices) for (var sample : device.path("measurements"))
            if (sample.path("push").asText().equals("Pending")) {
                ((ObjectNode) sample).put("push", "NOK");
                dirty = true;
            }
    }

    void start() {
        restartSource();
        broker.start();
        writer.scheduleWithFixedDelay(this::flush, 1, 1, TimeUnit.SECONDS);
    }

    synchronized void restartSource() {
        stopSource();
        var radio = file.get().getRtl433();
        if (radio.getProcess() == null || radio.getProcess().isBlank()) { sourceStatus = "Not configured"; return; }
        if (!radio.isEnabled()) return;
        try {
            Process process = App.buildProcess(radio.getProcess()).redirectError(ProcessBuilder.Redirect.INHERIT).start();
            source = process;
            sourceStatus = "Receiving";
            Thread.startVirtualThread(() -> read(process));
        } catch (Exception ex) { sourceStatus = "Start failed"; LOG.warn(sourceStatus, ex); }
    }

    private synchronized void stopSource() {
        Process process = source;
        source = null;
        sourceStatus = "Stopped";
        if (process == null) return;
        var children = process.descendants().toList();
        children.forEach(ProcessHandle::destroy);
        process.destroy();
        try { if (!process.waitFor(750, TimeUnit.MILLISECONDS)) process.destroyForcibly(); }
        catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
        children.stream().filter(ProcessHandle::isAlive).forEach(ProcessHandle::destroyForcibly);
    }

    private void read(Process process) {
        try (var reader = process.inputReader(java.nio.charset.StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                try {
                    JsonNode frame = JSON.readTree(line);
                    synchronized (this) {
                        if (source != process) return;
                        if (frame instanceof ObjectNode data) accept(data);
                    }
                } catch (RuntimeException | com.fasterxml.jackson.core.JsonProcessingException e) {
                    LOG.debug("Skipped frame", e);
                }
            }
            int exit = process.waitFor();
            synchronized (this) {
                if (process == source) { source = null; sourceStatus = "Exited (code " + exit + ")"; }
            }
        } catch (Exception ex) {
            synchronized (this) { if (process == source) { sourceStatus = "Read error"; LOG.warn(sourceStatus, ex); } }
        }
    }

    static String deviceKey(WhitelistEntry device) {
        return MqttService.sanitize(device.getModel()) + "_" + MqttService.sanitize(device.getHaId());
    }
    synchronized void accept(ObjectNode frame) {
        String model = frame.path("model").asText(""), id = frame.path("id").asText("");
        if (model.isBlank() || id.isBlank()) return;
        long now = System.currentTimeMillis();
        if (!listeners.isEmpty()) {
            String event = JSON.createObjectNode().put("at", now).set("frame", frame).toString();
            for (var queue : listeners) {
                if (!queue.offer(event)) { queue.clear(); queue.offer("overflow"); }
            }
        }
        var config = file.get();
        for (var device : config.getRtl433().getWhitelist()) {
            if (!model.equalsIgnoreCase(device.getModel()) || !id.equalsIgnoreCase(device.getRtl433Id())) continue;
            LOG.debug("Received {} radio={} HA={}", model, id, device.getHaId());
            var state = devices.withObjectProperty(deviceKey(device));
            state.put("at", now);
            var observed = state.withObjectProperty("frame");
            if (!id.equalsIgnoreCase(observed.path("id").asText()) ||
                    !model.equalsIgnoreCase(observed.path("model").asText())) observed.removeAll();
            observed.setAll(frame.deepCopy());
            for (String level : List.of("snr", "rssi", "noise")) state.set(level, frame.path(level).isMissingNode()
                    ? JSON.nullNode() : frame.get(level));
            var readings = state.withObjectProperty("measurements");
            for (var entity : device.getAllEntities()) {
                JsonNode raw = frame.get(entity.getAttribute());
                if (raw == null || raw.isNull()) continue;
                Object value = JSON.convertValue(raw, Object.class);
                try { value = Conversion.evaluate(entity.getConversion(), value); }
                catch (RuntimeException e) { LOG.warn("Conversion {}: {}", entity.getAttribute(), e.getMessage()); }
                if (value == null) continue;
                LOG.info("{} / {} = {}", device.getName(), entity.getAttribute(), value);
                String key = MqttService.identityKey(entity);
                JsonNode previous = readings.path(key);
                ObjectNode sample = readings.putObject(key);
                sample.set("value", JSON.valueToTree(value));
                sample.put("at", now);
                if (previous.has("okAt")) sample.set("okAt", previous.get("okAt"));
                var mqtt = config.getMqtt();
                if (mqtt.getHost() == null || mqtt.getHost().isBlank() || !mqtt.isEnabled()) {
                    sample.put("push", "Not sent");
                    sample.put("reason", mqtt.getHost() == null || mqtt.getHost().isBlank()
                            ? "MQTT not configured" : "MQTT stopped");
                } else {
                    sample.put("push", "Pending");
                    broker.send(device, entity, value).whenComplete((unused, failure) -> {
                        synchronized (Bridge.this) {
                            if (failure == null) ((ObjectNode) readings.get(key)).put("okAt", System.currentTimeMillis());
                            sample.put("push", failure == null ? "OK" : "NOK");
                            readingsChanged();
                        }
                    });
                }
            }
            readingsChanged();
            break;
        }
    }

    // Called with the bridge lock held after a frame or MQTT completion.
    private void readingsChanged() {
        dirty = true;
        readingVersion++;
        notifyAll();
    }

    synchronized ObjectNode snapshotAfter(long previousVersion) throws InterruptedException {
        // The timeout also refreshes broker and receiver status during radio silence.
        if (previousVersion == readingVersion) wait(2000);
        return snapshot();
    }

    synchronized ObjectNode snapshot() {
        var config = file.get();
        var root = JSON.createObjectNode().put("revision", revision).put("readingVersion", readingVersion).put("sourceStatus", sourceStatus)
                .put("mqttStatus", broker.status());
        var mqtt = config.getMqtt();
        root.set("entityTypes", JSON.valueToTree(config.availableEntityTypes()));
        root.set("entityClasses", JSON.valueToTree(config.availableEntityClasses()));
        root.putObject("mqtt").put("host", mqtt.getHost()).put("port", mqtt.getPort())
                .put("username", mqtt.getUsername()).put("enabled", mqtt.isEnabled())
                .put("reconfigExisting", mqtt.isReconfigExisting());
        var radio = config.getRtl433();
        root.putObject("rtl433").put("process", radio.getProcess()).put("enabled", radio.isEnabled());
        var rows = root.putArray("devices");
        for (var device : radio.getWhitelist()) {
            ObjectNode row = JSON.valueToTree(device);
            row.remove("allEntities");
            var entities = row.putArray("entities");
            for (var entity : device.getAllEntities()) {
                ObjectNode item = JSON.valueToTree(entity);
                item.put("key", MqttService.identityKey(entity));
                entities.add(item);
            }
            row.set("state", devices.path(deviceKey(device)).deepCopy());
            rows.add(row);
        }
        return root;
    }

    synchronized void flush() {
        if (!dirty) return;
        try { ConfigFile.atomicWrite(file.statePath(), JSON.writeValueAsString(devices)); dirty = false; }
        catch (IOException e) { LOG.error("Failed to save readings", e); }
    }

    @Override public void close() {
        stopSource();
        broker.close();
        writer.shutdown();
        flush();
    }
}
