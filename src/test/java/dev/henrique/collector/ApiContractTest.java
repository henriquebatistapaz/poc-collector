package dev.henrique.collector;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.henrique.collector.service.CollectorStateStore;
import dev.henrique.collector.service.SecretBox;
import dev.henrique.collector.source.CollectorService;
import dev.henrique.collector.source.SourceRegistry;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Servidor de verdade: documentação protegida, limite de uso e coleção do Postman igual ao OpenAPI. */
class ApiContractTest {
    private static final String KEY = "chave-de-teste-com-mais-de-32-caracteres";

    private final ObjectMapper mapper = new ObjectMapper();

    @TempDir
    Path temporaryDirectory;
    private CollectorApiServer api;

    @BeforeEach
    void start() throws Exception {
        api = new CollectorApiServer(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0),
                new CollectorService(new SourceRegistry(), null, null),
                new CollectorStateStore(temporaryDirectory.resolve("collector.json")), new SecretBox(new byte[32]),
                ApiGuardTest.credential(KEY, "2999-12-31", "leitura"), 30);
        api.start();
    }

    @AfterEach
    void stop() {
        api.close();
    }

    private HttpResponse<String> send(String method, String path, String key) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + api.address().getPort() + path))
                .method(method, HttpRequest.BodyPublishers.noBody());
        if (key != null) request.header("X-API-Key", key);
        try (var client = HttpClient.newHttpClient()) {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    @Test
    void everythingButHealthNeedsTheKey() throws Exception {
        assertEquals(200, send("GET", "/health", null).statusCode());
        for (String path : new String[] {"/openapi.json", "/docs/", "/docs/swagger-ui-bundle.js", "/v1/items"}) {
            var refused = send("GET", path, null);
            assertEquals(401, refused.statusCode(), path);
            assertTrue(refused.headers().firstValue("WWW-Authenticate").orElseThrow().startsWith("Basic"));
        }
        assertEquals(403, send("POST", "/v1/feeds", KEY).statusCode());
    }

    @Test
    void servesSwaggerFromTheJarWithAStrictPolicy() throws Exception {
        for (String path : new String[] {"/docs/", "/docs/init.js", "/docs/swagger-ui.css",
            "/docs/swagger-ui-bundle.js"}) {
            var page = send("GET", path, KEY);
            assertEquals(200, page.statusCode(), path);
            assertEquals(ApiDocs.CONTENT_SECURITY_POLICY,
                    page.headers().firstValue("Content-Security-Policy").orElseThrow());
        }
        assertEquals(404, send("GET", "/docs/../pom.xml", KEY).statusCode());
        assertEquals(403, send("POST", "/docs/", KEY).statusCode());
    }

    @Test
    void stopsAfterTheRateLimit() throws Exception {
        for (int i = 0; i < 120; i++) FakeExchange.call(api, "GET", "/v1/items", null, null);
        var limited = FakeExchange.call(api, "GET", "/v1/items", "Bearer " + KEY, null);
        assertEquals(429, limited.status);
        assertEquals("60", limited.getResponseHeaders().getFirst("Retry-After"));
    }

    @Test
    void postmanCollectionMatchesOpenApi() throws Exception {
        JsonNode openApi = mapper.readTree(send("GET", "/openapi.json", KEY).body());
        JsonNode collection = mapper.readTree(Path.of("postman/poc-collector.postman_collection.json").toFile());
        assertEquals(openApiOperations(openApi), collectionRequests(collection));
    }

    private static Set<String> openApiOperations(JsonNode openApi) {
        var operations = new TreeSet<String>();
        openApi.path("paths").properties().forEach(path -> path.getValue().fieldNames().forEachRemaining(
                method -> operations.add(method.toUpperCase(Locale.ROOT) + " " + path.getKey())));
        return operations;
    }

    private static Set<String> collectionRequests(JsonNode node) {
        var names = new TreeSet<String>();
        if (node.has("request")) names.add(node.path("name").asText());
        node.path("item").forEach(child -> names.addAll(collectionRequests(child)));
        return names;
    }
}
