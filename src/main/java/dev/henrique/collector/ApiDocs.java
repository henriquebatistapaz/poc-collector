package dev.henrique.collector;

import java.io.IOException;
import java.io.InputStream;
import java.util.Map;
import java.util.Properties;

/** Páginas da documentação: OpenAPI e Swagger UI, servidos de dentro do jar, sem nada de fora. */
final class ApiDocs {
    static final String CONTENT_SECURITY_POLICY = "default-src 'none'; script-src 'self'; connect-src 'self'; "
            + "style-src 'self' 'unsafe-inline'; img-src 'self' data:; "
            + "base-uri 'none'; form-action 'none'; frame-ancestors 'none'";

    private final Map<String, Page> pages;

    ApiDocs() throws IOException {
        String swaggerUi = "/META-INF/resources/webjars/swagger-ui/" + swaggerUiVersion() + "/";
        pages = Map.of(
                "/openapi.json", new Page("application/json; charset=utf-8", read("openapi.json")),
                "/docs/", new Page("text/html; charset=utf-8", read("docs.html")),
                "/docs/init.js", new Page("text/javascript; charset=utf-8", read("docs-init.js")),
                "/docs/swagger-ui.css", new Page("text/css; charset=utf-8", read(swaggerUi + "swagger-ui.css")),
                "/docs/swagger-ui-bundle.js",
                new Page("text/javascript; charset=utf-8", read(swaggerUi + "swagger-ui-bundle.js")));
    }

    /** Só os caminhos exatos da lista; o resto devolve nulo. */
    Page find(String path) {
        return pages.get(path);
    }

    private static String swaggerUiVersion() throws IOException {
        var properties = new Properties();
        try (InputStream input = ApiDocs.class.getResourceAsStream(
                "/META-INF/maven/org.webjars/swagger-ui/pom.properties")) {
            properties.load(input);
        }
        return properties.getProperty("version");
    }

    private static byte[] read(String resource) throws IOException {
        try (InputStream input = ApiDocs.class.getResourceAsStream(resource)) {
            return input.readAllBytes();
        }
    }

    record Page(String contentType, byte[] body) {}
}
