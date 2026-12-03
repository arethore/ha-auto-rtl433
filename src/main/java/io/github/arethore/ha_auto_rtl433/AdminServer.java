package io.github.arethore.ha_auto_rtl433;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import org.slf4j.*;

final class AdminServer implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(AdminServer.class);
    private final Bridge bridge;
    private final Settings settings;
    private final HttpServer server;
    private final Map<String,Long> sessions = new ConcurrentHashMap<>();
    private final ExecutorService requests = Executors.newVirtualThreadPerTaskExecutor();
    private final String initialHash;
    private final SecureRandom random = new SecureRandom();

    AdminServer(Bridge bridge) throws Exception {
        this.bridge = bridge;
        settings = new Settings(bridge);
        initialHash = bridge.file.get().getGui().getPasswordHash() == null ? hash("admin") : null;
        int port = bridge.file.get().getGui().getPort();
        if (port < 1 || port > 65535) throw new IllegalArgumentException("Invalid GUI port");
        server = HttpServer.create(new InetSocketAddress(bridge.file.get().getGui().getBind(), port), 32);
        server.setExecutor(requests);
        server.createContext("/", this::handle);
    }
    void start() { server.start(); LOG.info("Admin GUI listening on port {}", server.getAddress().getPort()); }
    @Override public void close() { server.stop(0); requests.shutdownNow(); }

    private void handle(HttpExchange exchange) {
        try (exchange) {
            var headers = exchange.getResponseHeaders();
            headers.set("Cache-Control", "no-store");
            headers.set("X-Content-Type-Options", "nosniff");
            headers.set("Content-Security-Policy", "default-src 'self'; object-src 'none'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'");
            try { route(exchange); }
            catch (InterruptedException ex) {
                // Shutdown interrupts live requests waiting for readings or traffic.
                Thread.currentThread().interrupt();
            }
            catch (ConcurrentModificationException ex) { error(exchange, 409, ex.getMessage()); }
            catch (IllegalArgumentException ex) { error(exchange, 400, ex.getMessage()); }
            catch (Exception ex) {
                LOG.error("Administration error", ex);
                error(exchange, 500, "Operation failed. Check the service log for details.");
            }
        } catch (IOException ex) { LOG.debug("HTTP connection closed", ex); }
    }

    private void route(HttpExchange x) throws Exception {
        String path = x.getRequestURI().getPath(), method = x.getRequestMethod();
        if (method.equals("GET") && List.of("/", "/app.js", "/style.css").contains(path)) {
            String asset = path.equals("/") ? "/index.html" : path;
            try (var stream = getClass().getResourceAsStream("/admin" + asset)) {
                response(x, 200, switch (asset) {
                    case "/app.js" -> "application/javascript";
                    case "/style.css" -> "text/css";
                    default -> "text/html";
                }, Objects.requireNonNull(stream).readAllBytes());
            }
            return;
        }
        if (!path.startsWith("/api/")) { error(x,404,"Not found"); return; }
        String cookie = x.getRequestHeaders().getFirst("Cookie");
        String token = "";
        if (cookie != null) for (String part : cookie.split(";"))
            if (part.trim().startsWith("rtl_session=")) token = part.trim().substring("rtl_session=".length());
        ObjectNode body = Bridge.JSON.createObjectNode();
        if (method.equals("POST")) {
            if (!"1".equals(x.getRequestHeaders().getFirst("X-Admin-Request"))) { error(x,403,"Request denied"); return; }
            byte[] data = x.getRequestBody().readNBytes(262145);
            if (data.length > 262144) { error(x,413,"Request too large"); return; }
            if (data.length > 0) {
                try { body = (ObjectNode) Bridge.JSON.readTree(data); }
                catch (Exception e) { throw new IllegalArgumentException("Expected a JSON object"); }
                if (body == null) throw new IllegalArgumentException("Expected a JSON object");
            }
        }
        if (path.equals("/api/login") && method.equals("POST")) {
            synchronized (sessions) {
                if (!verify(body.path("password").asText(""))) { error(x,401,"Incorrect password"); return; }
                byte[] bytes = new byte[32]; random.nextBytes(bytes);
                String newToken = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
                sessions.entrySet().removeIf(entry -> entry.getValue() < System.currentTimeMillis());
                sessions.put(newToken, System.currentTimeMillis() + Duration.ofHours(12).toMillis());
                x.getResponseHeaders().set("Set-Cookie","rtl_session=" + newToken + "; Path=/; HttpOnly; SameSite=Strict");
            }
        } else {
            if (!valid(token)) { error(x,401,"Sign in required"); return; }
            if (method.equals("GET") && path.equals("/api/state")) {
                String query = x.getRequestURI().getQuery();
                if (query != null && query.startsWith("after=")) {
                    json(x, 200, bridge.snapshotAfter(Long.parseLong(query.substring(6))));
                } else {
                    json(x, 200, bridge.snapshot());
                }
                return;
            }
            if (method.equals("GET") && path.equals("/api/traffic")) { traffic(x,token); return; }
            if (!method.equals("POST")) { error(x,405,"Method not allowed"); return; }
            switch (path) {
                case "/api/logout" -> {
                    sessions.remove(token);
                    x.getResponseHeaders().set("Set-Cookie","rtl_session=; Path=/; Max-Age=0; HttpOnly; SameSite=Strict");
                }
                case "/api/password" -> {
                    synchronized (sessions) {
                        if (!verify(body.path("current").asText(""))) throw new IllegalArgumentException("Current password is incorrect");
                        String password = body.path("password").asText("");
                        if (password.isBlank()) throw new IllegalArgumentException("Enter a password");
                        String hash = hash(password);
                        synchronized (bridge) {
                            bridge.file.update(e -> e.set(hash, "gui", "passwordHash"));
                            bridge.revision++;
                        }
                        String currentToken = token;
                        sessions.keySet().removeIf(t -> !t.equals(currentToken));
                    }
                }
                case "/api/preview" -> {
                    try {
                        Object result = Conversion.evaluate(body.path("conversion").asText(),
                                Bridge.JSON.convertValue(body.get("value"), Object.class));
                        json(x,200,Bridge.JSON.createObjectNode().set("value",Bridge.JSON.valueToTree(result)));
                    } catch (RuntimeException ex) { throw new IllegalArgumentException("Invalid conversion: " + ex.getMessage()); }
                    return;
                }
                default -> settings.update(path.substring(5), body);
            }
        }
        json(x,200,Bridge.JSON.createObjectNode().put("ok",true));
    }

    private boolean valid(String token) { return sessions.getOrDefault(token,0L) > System.currentTimeMillis(); }

    private void traffic(HttpExchange x, String token) throws IOException, InterruptedException {
        var queue = new ArrayBlockingQueue<String>(512);
        bridge.listeners.add(queue);
        try {
            x.getResponseHeaders().set("Content-Type","text/event-stream; charset=utf-8");
            x.sendResponseHeaders(200,0);
            try (OutputStream out = x.getResponseBody()) {
                out.write(": ready\n\n".getBytes(StandardCharsets.UTF_8)); out.flush();
                while (valid(token)) {
                    String event = queue.poll(3, TimeUnit.SECONDS);
                    String message = event == null ? ": ping" : event.equals("overflow") ?
                            "event: overflow\ndata: {}" : "data: " + event;
                    out.write((message + "\n\n").getBytes(StandardCharsets.UTF_8));
                    out.flush();
                }
            } catch (IOException ignored) { /* Browser paused or navigated away. */ }
        } finally { bridge.listeners.remove(queue); }
    }

    private boolean verify(String password) throws Exception {
        String stored = bridge.file.get().getGui().getPasswordHash();
        String[] parts = (stored == null ? initialHash : stored).split("\\$", -1);
        if (parts.length != 3 || !parts[0].equals("pbkdf2-sha256")) return false;
        return MessageDigest.isEqual(Base64.getDecoder().decode(parts[2]),
                derive(password, Base64.getDecoder().decode(parts[1])));
    }
    private String hash(String password) throws Exception {
        byte[] salt = new byte[16]; random.nextBytes(salt);
        return "pbkdf2-sha256$" + Base64.getEncoder().encodeToString(salt) + "$" +
                Base64.getEncoder().encodeToString(derive(password,salt));
    }
    private static byte[] derive(String password, byte[] salt) throws Exception {
        var spec = new PBEKeySpec(password.toCharArray(), salt, 600000, 256);
        try { return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded(); }
        finally { spec.clearPassword(); }
    }
    private static void error(HttpExchange x,int status,String message) throws IOException {
        json(x,status,Bridge.JSON.createObjectNode().put("error",message));
    }
    private static void json(HttpExchange x,int status,Object object) throws IOException {
        response(x,status,"application/json",Bridge.JSON.writeValueAsBytes(object));
    }
    private static void response(HttpExchange x,int status,String type,byte[] data) {
        x.getResponseHeaders().set("Content-Type",type + "; charset=utf-8");
        try {
            x.sendResponseHeaders(status,data.length);
            x.getResponseBody().write(data);
        } catch (IOException ex) {
            // Navigation can cancel a live request before its snapshot is ready to send.
            LOG.debug("Could not deliver HTTP {} for {}: {}", status, x.getRequestURI().getPath(), ex.getMessage());
        }
    }
}
