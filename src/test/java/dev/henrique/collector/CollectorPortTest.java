package dev.henrique.collector;

import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Map;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class CollectorPortTest {
    @ParameterizedTest
    @ValueSource(strings = {"-1", "65536"})
    void rejectsPortOutOfRange(String port) {
        assertThrows(IllegalArgumentException.class, () -> CollectorApiServer.startFromEnvironment(Map.of(
                "COLLECTOR_PORT", port, "INTERNAL_API_CREDENTIAL", ApiGuardTest.credential("k".repeat(32), "2999-12-31", "total"),
                "COLLECTOR_SECRET_KEY", "a".repeat(64))));
    }
}
