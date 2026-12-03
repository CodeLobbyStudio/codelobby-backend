package pl.codelobby.lobby;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class FrozenSuiteReportsTest {
    @Test
    void acceptsPrivateReportsLargerThanAnUploadedSourceFile() {
        String report = "a".repeat(4_000_004);
        assertEquals(report, FrozenSuiteReports.read("{\"hidden-suite\":\"" + report + "\"}").get("hidden-suite"));
    }
}
