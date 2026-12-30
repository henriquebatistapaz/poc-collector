package dev.henrique.collector;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.henrique.collector.feed.FeedItem;
import dev.henrique.collector.feed.JdkHttpFeedFetcher;
import dev.henrique.collector.feed.RssFeedParser;
import dev.henrique.collector.service.CollectorScheduler;
import dev.henrique.collector.service.CollectorStateStore;
import dev.henrique.collector.service.CollectorKafkaOutbox;
import dev.henrique.collector.service.ScheduledFeed;
import dev.henrique.collector.service.SecretBox;
import dev.henrique.collector.source.*;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class CollectorApiServer implements AutoCloseable {
    private static final int MAX_REQUEST_BYTES = 8_192;
    private static final int MAX_REQUESTS_PER_MINUTE = 120;
    private static final System.Logger LOG = System.getLogger(CollectorApiServer.class.getName());

    private final HttpServer server;
    private final ExecutorService executor;
    private final CollectorService collector;
    private final CollectorStateStore store;
    private final SecretBox secretBox;
    private final ApiGuard guard;
    private final ApiDocs docs = new ApiDocs();
    private final long retentionDays;
    private final ObjectMapper mapper = new ObjectMapper();

    public CollectorApiServer(InetSocketAddress address, CollectorService collector,
                              CollectorStateStore store, SecretBox secretBox,
                              String credential, long retentionDays)
            throws IOException, NoSuchAlgorithmException {
        this.guard = new ApiGuard(credential, MAX_REQUESTS_PER_MINUTE, Clock.systemUTC());
        if (retentionDays < 1 || retentionDays > 3_650) {
            throw new IllegalArgumentException("COLLECTOR_RETENTION_DAYS must be between 1 and 3650.");
        }
        this.server = HttpServer.create(address, 0);
        this.collector = collector;
        this.store = store;
        this.secretBox = secretBox;
        this.retentionDays = retentionDays;
        this.executor = Executors.newFixedThreadPool(8);
        server.setExecutor(executor);
        server.createContext("/", this::handle);
    }

    public void start() {
        server.start();
    }

    public InetSocketAddress address() {
        return server.getAddress();
    }

    @Override
    public void close() {
        server.stop(1);
        executor.shutdownNow();
    }

    void handle(HttpExchange exchange) throws IOException {
        try {
            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().getPath();
            if ("GET".equals(method) && "/health".equals(path)) {
                send(exchange, 200, "{\"status\":\"UP\"}");
                return;
            }
            int decision = guard.check(exchange);
            if (decision != ApiGuard.ALLOWED) {
                refuse(exchange, decision);
                return;
            }
            ApiDocs.Page page = docs.find(path);
            if ("GET".equals(method) && page != null) {
                exchange.getResponseHeaders().set("Content-Security-Policy", ApiDocs.CONTENT_SECURITY_POLICY);
                send(exchange, 200, page.contentType(), page.body());
            } else if ("GET".equals(method) && "/v1/sources".equals(path)) {
                send(exchange, 200, sourceJson(collector.sources()));
            } else if ("POST".equals(method) && "/v1/collections".equals(path)) {
                collectOnce(exchange);
            } else if ("GET".equals(method) && "/v1/items".equals(path)) {
                listItems(exchange);
            } else if ("GET".equals(method) && "/v1/feeds".equals(path)) {
                listFeeds(exchange);
            } else if ("POST".equals(method) && "/v1/feeds".equals(path)) {
                createFeed(exchange);
            } else if ("DELETE".equals(method) && path.startsWith("/v1/feeds/")) {
                deleteFeed(exchange, path.substring("/v1/feeds/".length()));
            } else {
                send(exchange, 404, "{\"error\":\"not_found\"}");
            }
        } catch (SourceAccessException e) {
            send(exchange, 422, "{\"error\":\"source_unavailable\"}");
        } catch (IllegalArgumentException e) {
            send(exchange, 400, "{\"error\":\"invalid_request\"}");
        } catch (RuntimeException e) {
            send(exchange, 500, "{\"error\":\"internal_error\"}");
        } finally {
            // Sem corpo, filtros da consulta nem chave: só o necessário para auditar o uso.
            LOG.log(System.Logger.Level.INFO, "api-interna metodo={0} rota={1} status={2} ip={3}",
                    exchange.getRequestMethod(), exchange.getRequestURI().getRawPath(),
                    exchange.getResponseCode(), exchange.getRemoteAddress().getAddress().getHostAddress());
            exchange.close();
        }
    }

    private static void refuse(HttpExchange exchange, int status) throws IOException {
        String error = switch (status) {
            case ApiGuard.READ_ONLY_KEY -> "read_only_key";
            case ApiGuard.TOO_MANY_REQUESTS -> "too_many_requests";
            default -> "unauthorized";
        };
        if (status == ApiGuard.TOO_MANY_REQUESTS) exchange.getResponseHeaders().set("Retry-After", "60");
        if (status == ApiGuard.UNAUTHORIZED) {
            exchange.getResponseHeaders().set("WWW-Authenticate", "Basic realm=\"API interna\", charset=\"UTF-8\"");
        }
        send(exchange, status, "{\"error\":\"" + error + "\"}");
    }

    private void collectOnce(HttpExchange exchange) throws IOException {
        JsonNode body = readBody(exchange);
        CollectorSource source = parseSource(requiredText(body, "source"));
        String input = requiredText(body, "input");
        List<FeedItem> items = collector.collect(source, input);
        store.addItems(items);
        store.deleteExpired(Instant.now().minusSeconds(retentionDays * 86_400));
        send(exchange, 200, "{\"count\":" + items.size() + ",\"items\":" + FeedItemJson.encode(items) + "}");
    }

    private void listItems(HttpExchange exchange) throws IOException {
        var query = query(exchange.getRequestURI().getRawQuery());
        int limit = parseLimit(query.getOrDefault("limit", "100"));
        CollectorSource source = query.containsKey("source") ? parseSource(query.get("source")) : null;
        send(exchange, 200, FeedItemJson.encode(store.items(source, limit)));
    }

    private void listFeeds(HttpExchange exchange) throws IOException {
        StringBuilder json = new StringBuilder("[");
        List<ScheduledFeed> feeds = store.feeds();
        for (int i = 0; i < feeds.size(); i++) {
            if (i > 0) json.append(',');
            ScheduledFeed feed = feeds.get(i);
            json.append("{\"id\":\"").append(feed.id()).append("\",\"source\":\"")
                    .append(feed.source()).append("\",\"intervalSeconds\":").append(feed.intervalSeconds())
                    .append(",\"nextRunAt\":\"").append(feed.nextRunAt())
                    .append("\",\"enabled\":").append(feed.enabled())
                    .append(",\"lastStatus\":\"").append(feed.lastStatus()).append("\"}");
        }
        send(exchange, 200, json.append(']').toString());
    }

    private void createFeed(HttpExchange exchange) throws IOException {
        JsonNode body = readBody(exchange);
        CollectorSource source = parseSource(requiredText(body, "source"));
        String input = requiredText(body, "input");
        long interval = body.path("intervalSeconds").asLong(3_600);
        if (interval < 300 || interval > 86_400) {
            throw new IllegalArgumentException("intervalSeconds must be from 300 to 86400.");
        }
        SourceCapability capability = collector.sources().stream()
                .filter(candidate -> candidate.source() == source).findFirst().orElseThrow();
        if (capability.status() == CapabilityStatus.UNAVAILABLE
                || capability.status() == CapabilityStatus.UNVERIFIED) {
            throw new SourceAccessException(source + " collector is disabled.");
        }
        ScheduledFeed feed = store.createFeed(source, secretBox.encrypt(input), interval,
                Instant.now().plusSeconds(interval));
        send(exchange, 201, "{\"id\":\"" + feed.id() + "\",\"source\":\"" + feed.source()
                + "\",\"intervalSeconds\":" + feed.intervalSeconds() + "}");
    }

    private void deleteFeed(HttpExchange exchange, String id) throws IOException {
        if (id.isBlank() || id.contains("/")) throw new IllegalArgumentException("Feed ID is invalid.");
        if (store.deleteFeed(id)) send(exchange, 204, "");
        else send(exchange, 404, "{\"error\":\"not_found\"}");
    }

    private JsonNode readBody(HttpExchange exchange) throws IOException {
        byte[] bytes = exchange.getRequestBody().readNBytes(MAX_REQUEST_BYTES + 1);
        if (bytes.length > MAX_REQUEST_BYTES) throw new IllegalArgumentException("Request body is too large.");
        JsonNode body;
        try {
            body = mapper.readTree(bytes);
        } catch (IOException e) {
            throw new IllegalArgumentException("Request body is not valid JSON.");
        }
        if (!body.isObject()) throw new IllegalArgumentException("JSON object required.");
        return body;
    }

    private static String requiredText(JsonNode body, String field) {
        JsonNode node = body.get(field);
        if (node == null || !node.isTextual() || node.asText().isBlank()) {
            throw new IllegalArgumentException(field + " is required.");
        }
        return node.asText();
    }

    private static CollectorSource parseSource(String value) {
        try {
            return CollectorSource.valueOf(value.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Source is invalid.");
        }
    }

    private static int parseLimit(String value) {
        try {
            int limit = Integer.parseInt(value);
            if (limit < 1 || limit > 500) throw new NumberFormatException();
            return limit;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("limit must be from 1 to 500.");
        }
    }

    private static java.util.Map<String, String> query(String rawQuery) {
        java.util.Map<String, String> result = new java.util.HashMap<>();
        if (rawQuery == null || rawQuery.isBlank()) return result;
        for (String part : rawQuery.split("&")) {
            String[] pair = part.split("=", 2);
            result.put(URLDecoder.decode(pair[0], StandardCharsets.UTF_8),
                    pair.length > 1 ? URLDecoder.decode(pair[1], StandardCharsets.UTF_8) : "");
        }
        return result;
    }

    private static String sourceJson(List<SourceCapability> sources) {
        StringBuilder json = new StringBuilder("[");
        for (int i = 0; i < sources.size(); i++) {
            if (i > 0) json.append(',');
            SourceCapability capability = sources.get(i);
            json.append("{\"source\":\"").append(capability.source()).append("\",\"status\":\"")
                    .append(capability.status()).append("\",\"reason\":\"")
                    .append(escape(capability.reason())).append("\"}");
        }
        return json.append(']').toString();
    }

    private static String escape(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r");
    }

    private static void send(HttpExchange exchange, int status, String json) throws IOException {
        send(exchange, status, "application/json; charset=utf-8", json.getBytes(StandardCharsets.UTF_8));
    }

    private static void send(HttpExchange exchange, int status, String contentType, byte[] body) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.getResponseHeaders().set("X-Frame-Options", "DENY");
        exchange.getResponseHeaders().set("Referrer-Policy", "no-referrer");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        if (status == 204) {
            exchange.sendResponseHeaders(status, -1);
        } else {
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
        }
    }

    public static void main(String[] args) throws Exception {
        var handle = startFromEnvironment(System.getenv());
        Runtime.getRuntime().addShutdownHook(new Thread(handle::close));
    }

    static ServiceHandle startFromEnvironment(java.util.Map<String, String> environment)
            throws IOException, NoSuchAlgorithmException {
        var fetcher = new JdkHttpFeedFetcher();
        var parser = new RssFeedParser();
        var registry = new SourceRegistry();
        var collector = new CollectorService(registry,
                new GoogleNewsCollector(fetcher, parser),
                new WordPressFeedCollector(fetcher, parser));
        SecretBox secretBox = SecretBox.fromEnvironment(environment.get("COLLECTOR_SECRET_KEY"));
        String credential = environment.get("INTERNAL_API_CREDENTIAL");
        long retentionDays = parseLong(environment.getOrDefault("COLLECTOR_RETENTION_DAYS", "30"), "COLLECTOR_RETENTION_DAYS");
        long portValue = parseLong(environment.getOrDefault("COLLECTOR_PORT", "8090"), "COLLECTOR_PORT");
        if (portValue < 0 || portValue > 65_535) {
            throw new IllegalArgumentException("COLLECTOR_PORT must be between 0 and 65535.");
        }
        int port = (int) portValue;
        String bind = environment.getOrDefault("COLLECTOR_BIND", "127.0.0.1");
        InetAddress address = InetAddress.getByName(bind);
        Path dataFile = Path.of(environment.getOrDefault("COLLECTOR_DATA_FILE", "collector-data.json"));
        boolean publishEvents = Boolean.parseBoolean(environment.getOrDefault("COLLECTOR_EVENTS_ENABLED", "false"));
        var store = new CollectorStateStore(dataFile, publishEvents);
        var scheduler = new CollectorScheduler(collector, store, secretBox, retentionDays);
        var api = new CollectorApiServer(new InetSocketAddress(address, port), collector, store,
                secretBox, credential, retentionDays);
        CollectorKafkaOutbox outbox = null;
        try {
            store.deleteExpired(Instant.now().minusSeconds(retentionDays * 86_400));
            if (publishEvents) {
                outbox = new CollectorKafkaOutbox(store,
                        environment.getOrDefault("KAFKA_BOOTSTRAP_SERVERS", "localhost:9092"),
                        environment.getOrDefault("COLLECTOR_EVENTS_TOPIC", "collector.items"));
                outbox.start();
            }
            scheduler.start();
            api.start();
        } catch (RuntimeException failure) {
            scheduler.close();
            api.close();
            closeOutbox(outbox);
            throw failure;
        }
        CollectorKafkaOutbox publisher = outbox;
        return () -> {
            scheduler.close();
            api.close();
            closeOutbox(publisher);
        };
    }

    static void closeOutbox(CollectorKafkaOutbox outbox) {
        if (outbox != null) outbox.close();
    }

    @FunctionalInterface
    interface ServiceHandle extends AutoCloseable {
        @Override
        void close();
    }

    private static long parseLong(String value, String name) {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(name + " must be an integer.");
        }
    }
}
