package dev.henrique.collector;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

public class ApiGuardTest {
    private static final String KEY = "chave-de-teste-com-mais-de-32-caracteres";
    private final MovingClock clock = new MovingClock();

    public static String credential(String key, String validUntil, String scope) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash) + ":" + validUntil + ":" + scope;
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static String basic(String pair) {
        return "Basic " + Base64.getEncoder().encodeToString(pair.getBytes(StandardCharsets.UTF_8));
    }

    private int check(ApiGuard guard, String method, String header, String value) {
        var exchange = new FakeExchange(method, "/v1/items", null, null);
        if (header != null) exchange.getRequestHeaders().set(header, value);
        return guard.check(exchange);
    }

    private ApiGuard guard(String validUntil, String scope) throws Exception {
        return new ApiGuard(credential(KEY, validUntil, scope), 100, clock);
    }

    @Test
    void refusesToStartWithoutAValidCredential() {
        for (String invalid : new String[] {null, "", KEY, credential(KEY, "2026-13-40", "total"),
            credential(KEY, "2026-12-31", "admin")}) {
            assertThrows(IllegalArgumentException.class, () -> new ApiGuard(invalid, 100, clock));
        }
    }

    @Test
    void acceptsTheKeyInEitherHeaderAndRefusesTheRest() throws Exception {
        var guard = guard("2026-12-31", "total");
        assertEquals(200, check(guard, "POST", "Authorization", "Bearer " + KEY));
        assertEquals(200, check(guard, "DELETE", "X-API-Key", KEY));
        assertEquals(401, check(guard, "GET", null, null));
        assertEquals(401, check(guard, "GET", "Authorization", "Bearer " + KEY + "x"));
        assertEquals(401, check(guard, "GET", "Authorization", "Bearer curta"));
        assertEquals(401, check(guard, "GET", "Authorization", "Digest " + KEY));
    }

    @Test
    void browserLoginOnlyReadsAndNeverFromAnotherSite() throws Exception {
        var guard = guard("2026-12-31", "total");
        assertEquals(200, check(guard, "GET", "Authorization", basic("qualquer:" + KEY)));
        assertEquals(401, check(guard, "POST", "Authorization", basic("qualquer:" + KEY)));
        assertEquals(401, check(guard, "GET", "Authorization", "Basic ***"));
        var forged = new FakeExchange("GET", "/v1/items", basic("qualquer:" + KEY), null);
        forged.getRequestHeaders().set("Sec-Fetch-Site", "cross-site");
        assertEquals(401, guard.check(forged));
    }

    @Test
    void readOnlyKeyNeverWrites() throws Exception {
        var guard = guard("2026-12-31", "leitura");
        assertEquals(200, check(guard, "GET", "X-API-Key", KEY));
        assertEquals(403, check(guard, "POST", "X-API-Key", KEY));
    }

    @Test
    void expiresAfterTheLastValidDay() throws Exception {
        var guard = guard("2026-12-30", "total");
        assertEquals(200, check(guard, "GET", "X-API-Key", KEY));
        clock.now = Instant.parse("2026-12-31T00:00:00Z");
        assertEquals(401, check(guard, "GET", "X-API-Key", KEY));
    }

    @Test
    void limitsRequestsPerMinuteEvenWithoutAKey() throws Exception {
        var guard = new ApiGuard(credential(KEY, "2026-12-31", "total"), 2, clock);
        assertEquals(401, check(guard, "GET", null, null));
        assertEquals(200, check(guard, "GET", "X-API-Key", KEY));
        assertEquals(429, check(guard, "GET", "X-API-Key", KEY));
        clock.now = clock.now.plusSeconds(60);
        assertEquals(200, check(guard, "GET", "X-API-Key", KEY));
    }

    private static final class MovingClock extends Clock {
        private Instant now = Instant.parse("2026-12-30T12:00:00Z");

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }
}
