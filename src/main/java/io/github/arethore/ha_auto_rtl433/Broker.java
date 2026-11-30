package io.github.arethore.ha_auto_rtl433;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.*;
import java.util.function.Supplier;

import io.github.arethore.ha_auto_rtl433.conf.Config;
import io.github.arethore.ha_auto_rtl433.conf.Config.Rtl433.WhitelistEntry;
import io.github.arethore.ha_auto_rtl433.conf.Config.Rtl433.WhitelistEntry.Entity;
import io.github.arethore.ha_auto_rtl433.mqtt.*;
import org.slf4j.LoggerFactory;

/** One supervisor owns both clients. Measurements are accepted only by a live connection. */
final class Broker implements AutoCloseable {
    private final Supplier<Config> config;
    private final ScheduledExecutorService supervisor = Executors.newSingleThreadScheduledExecutor();
    private volatile Connection active;
    private volatile long generation;
    private volatile String status = "Stopped";
    private Connection owned;

    Broker(Supplier<Config> config) { this.config = config; }

    void start() { supervisor.scheduleWithFixedDelay(this::reconcile, 0, 3, TimeUnit.SECONDS); }

    synchronized void restart() {
        generation++;
        active = null;
        status = "Connecting";
        supervisor.execute(this::reconcile);
    }

    private boolean wanted(Config.Mqtt mqtt) {
        return mqtt.isEnabled() && mqtt.getHost() != null && !mqtt.getHost().isBlank();
    }

    String status() {
        var mqtt = config.get().getMqtt();
        if (mqtt.getHost() == null || mqtt.getHost().isBlank()) return "Not configured";
        if (!mqtt.isEnabled()) return "Stopped";
        var connection = active;
        if (connection == null) return status;
        return connection.connected() ? "Connected" : "Disconnected";
    }

    private void reconcile() {
        long version = generation;
        Config.Mqtt options = config.get().getMqtt();
        try {
            if (owned != null && (owned.version != version || !owned.connected() || !wanted(options))) {
                active = null;
                owned.close();
                owned = null;
            }
            if (!wanted(options) || owned != null) return;
            status = "Connecting";
            owned = new Connection(version, options);
            owned.data.connect();
            owned.availability.connect();
            owned.data.loadExistingEntities(Duration.ofSeconds(2));
            if (generation != version) return;
            owned.availability.publishOnline();
            if (config.get().getMqtt().isReconfigExisting())
                owned.data.reconfigureExisting(config.get().getRtl433().getWhitelist());
            synchronized (this) {
                if (version == generation) active = owned;
            }
        } catch (Exception ex) {
            active = null;
            if (owned != null) owned.close();
            owned = null;
            status = "Disconnected";
            LoggerFactory.getLogger(Broker.class).warn("MQTT unavailable : {}", ex.getMessage());
        }
    }

    void refresh(List<WhitelistEntry> devices) {
        supervisor.execute(() -> {
            Connection connection = active;
            if (connection != null && connection.connected() && config.get().getMqtt().isReconfigExisting()) {
                connection.data.reconfigureExisting(devices);
            }
        });
    }

    CompletableFuture<Void> send(WhitelistEntry device, Entity entity, Object value) {
        Connection connection = active;
        if (connection == null || !connection.connected())
            return CompletableFuture.failedFuture(new IllegalStateException("MQTT unavailable"));
        var result = new CompletableFuture<Void>();
        try {
            connection.worker.execute(() -> {
                try {
                    if (connection != active || !connection.connected()) throw new IllegalStateException("Disconnected");
                    String topic = connection.data.ensureEntityConfig(device, entity);
                    connection.data.publishState(topic, value).join();
                    result.complete(null);
                } catch (RuntimeException e) { result.completeExceptionally(e); }
            });
        } catch (RejectedExecutionException e) { result.completeExceptionally(e); }
        return result;
    }

    @Override public void close() {
        generation++;
        active = null;
        supervisor.execute(() -> { if (owned != null) owned.close(); });
        supervisor.shutdown();
        try { supervisor.awaitTermination(15, TimeUnit.SECONDS); }
        catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
    }

    private static final class Connection {
        final long version;
        final MqttService data;
        final ServiceStatusPublisher availability;
        final ExecutorService worker;

        Connection(long version, Config.Mqtt config) throws Exception {
            this.version = version;
            data = new MqttService(config);
            try { availability = new ServiceStatusPublisher(config); }
            catch (Exception ex) { data.close(); throw ex; }
            int capacity = config.getQueueCapacity() == null ? 256 : Math.max(1, config.getQueueCapacity());
            worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>(capacity));
        }
        boolean connected() { return data.isConnected() && availability.isConnected(); }
        void close() {
            worker.shutdown();
            data.close();
            availability.close();
        }
    }
}
