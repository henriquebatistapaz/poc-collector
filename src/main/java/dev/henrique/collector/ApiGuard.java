package dev.henrique.collector;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Porteiro da API interna. O servidor guarda só {@code <sha256 da chave>:<AAAA-MM-DD>:<total|leitura>}.
 *
 * <p>A chave vai em {@code Authorization: Bearer} ou {@code X-API-Key}; no navegador, em consultas,
 * também vale como senha do aviso de login (Basic), nunca para gravar.
 */
final class ApiGuard {
    static final int ALLOWED = 200;
    static final int UNAUTHORIZED = 401;
    static final int READ_ONLY_KEY = 403;
    static final int TOO_MANY_REQUESTS = 429;

    private static final Pattern CREDENTIAL =
            Pattern.compile("([0-9a-f]{64}):(\\d{4}-\\d{2}-\\d{2}):(total|leitura)");
    private static final Set<String> READ_METHODS = Set.of("GET", "HEAD");
    private static final int MIN_KEY_LENGTH = 32;
    private static final long MINUTE_MILLIS = 60_000;

    private final MessageDigest sha256;
    private final byte[] fingerprint;
    private final LocalDate validUntil;
    private final boolean readOnly;
    private final int maxRequestsPerMinute;
    private final Clock clock;
    private final Map<String, Integer> hits = new HashMap<>();
    private long currentMinute;

    ApiGuard(String credential, int maxRequestsPerMinute, Clock clock) throws NoSuchAlgorithmException {
        Matcher matcher = CREDENTIAL.matcher(credential == null ? "" : credential.trim());
        if (!matcher.matches()) {
            throw new IllegalArgumentException(
                    "INTERNAL_API_CREDENTIAL ausente ou malformada. Rode scripts/criar-chave-api.sh.");
        }
        this.sha256 = MessageDigest.getInstance("SHA-256");
        this.fingerprint = HexFormat.of().parseHex(matcher.group(1));
        this.validUntil = parseDate(matcher.group(2));
        this.readOnly = "leitura".equals(matcher.group(3));
        this.maxRequestsPerMinute = maxRequestsPerMinute;
        this.clock = clock;
    }

    /** Conta antes de conferir a chave, para também segurar tentativa de adivinhação. */
    synchronized int check(HttpExchange exchange) {
        if (exceedsRate(exchange.getRemoteAddress().getAddress().getHostAddress())) return TOO_MANY_REQUESTS;
        boolean read = READ_METHODS.contains(exchange.getRequestMethod());
        if (!accepts(suppliedKey(exchange.getRequestHeaders(), read))) return UNAUTHORIZED;
        return readOnly && !read ? READ_ONLY_KEY : ALLOWED;
    }

    private boolean exceedsRate(String address) {
        long minute = clock.millis() / MINUTE_MILLIS;
        if (minute != currentMinute) {
            hits.clear();
            currentMinute = minute;
        }
        return hits.merge(address, 1, Integer::sum) > maxRequestsPerMinute;
    }

    private boolean accepts(String key) {
        return key.length() >= MIN_KEY_LENGTH
                && MessageDigest.isEqual(fingerprint, sha256.digest(key.getBytes(StandardCharsets.UTF_8)))
                && !LocalDate.now(clock).isAfter(validUntil);
    }

    private static String suppliedKey(Headers headers, boolean read) {
        String apiKey = headers.getFirst("X-API-Key");
        if (apiKey != null) return apiKey;
        String authorization = headers.getFirst("Authorization");
        if (authorization == null) return "";
        if (authorization.startsWith("Bearer ")) return authorization.substring("Bearer ".length());
        // O navegador reenvia o Basic sozinho: não vale para gravar nem em pedido disparado por outro site.
        boolean browserRead = read && !"cross-site".equals(headers.getFirst("Sec-Fetch-Site"));
        return browserRead && authorization.startsWith("Basic ")
                ? basicPassword(authorization.substring("Basic ".length())) : "";
    }

    private static String basicPassword(String encoded) {
        try {
            String pair = new String(Base64.getDecoder().decode(encoded), StandardCharsets.UTF_8);
            return pair.substring(pair.indexOf(':') + 1);
        } catch (IllegalArgumentException invalid) {
            return "";
        }
    }

    private static LocalDate parseDate(String date) {
        try {
            return LocalDate.parse(date);
        } catch (DateTimeException invalid) {
            throw new IllegalArgumentException("INTERNAL_API_CREDENTIAL tem validade inválida.");
        }
    }
}
