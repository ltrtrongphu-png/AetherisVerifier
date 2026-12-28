package dev.trongphu.verifier.probe;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ProbeRunnerTest {
    @Test
    void protectionNeverPassesOnUnchangedBlocksWithoutTargetCancellation() {
        assertEquals("INSUFFICIENT", ProbeRunner.protectionStatus(false, false));
    }

    @Test
    void protectionPassRequiresNoBlockChangesAndTargetCancellation() {
        assertEquals("PASS", ProbeRunner.protectionStatus(false, true));
    }

    @Test
    void anyBlockChangeFailsEvenIfTargetHandlerAlsoCancelled() {
        assertEquals("FAIL", ProbeRunner.protectionStatus(true, true));
    }
}
