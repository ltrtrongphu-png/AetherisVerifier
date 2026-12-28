package dev.trongphu.verifier.probe;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ProbeRunnerTest {
    @Test
    void protectionRequiresBothNoChangeAndTargetCancellationEvidence() {
        assertEquals("INSUFFICIENT", ProbeRunner.protectionStatus(false, false),
                "unchanged blocks alone do not prove the plugin protected anything");
        assertEquals("PASS", ProbeRunner.protectionStatus(false, true),
                "PASS requires a target-owned handler cancellation and unchanged blocks");
        assertEquals("FAIL", ProbeRunner.protectionStatus(true, false));
        assertEquals("FAIL", ProbeRunner.protectionStatus(true, true),
                "a target cancellation does not excuse a block mutation");
    }
}
