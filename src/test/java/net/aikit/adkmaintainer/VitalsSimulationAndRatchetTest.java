/*
 * Copyright 2026 AI Kit LLC.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package net.aikit.adkmaintainer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VitalsSimulationAndRatchetTest {

    @Test
    void weightsSumToOneAcrossTwentyVitalsSevenAxesAndFourLevels() {
        assertEquals(20, VitalsScorecard.DEFINITIONS.size());
        assertEquals(7, VitalsScorecard.AXIS_WEIGHTS.size());
        assertEquals(4, VitalsScorecard.LEVEL_WEIGHTS.size());

        double vitalSum = VitalsScorecard.DEFINITIONS.stream().mapToDouble(VitalsScorecard.VitalDefinition::weight).sum();
        double axisSum = VitalsScorecard.AXIS_WEIGHTS.values().stream().mapToDouble(Double::doubleValue).sum();
        double levelSum = VitalsScorecard.LEVEL_WEIGHTS.values().stream().mapToDouble(Double::doubleValue).sum();

        assertEquals(1.0, vitalSum, 1e-9);
        assertEquals(1.0, axisSum, 1e-9);
        assertEquals(1.0, levelSum, 1e-9);
    }

    @Test
    void fortyTurnPrefixCacheSimulationExceedsNinetyFivePercent() {
        double hitRate = VitalsScorecard.simulatePrefixCacheHitRate(40);
        assertTrue(hitRate >= 95.0, "Expected 40-turn KV-prefix cache hit rate >= 95.0%, got " + hitRate + "%");
    }

    @Test
    void unchangedReadDeduplicationEmitsCacheRefAndInvalidatesOnEdit(@TempDir Path tempDir) {
        CodingWorkspaceTools tools = new CodingWorkspaceTools(tempDir, "core");
        AdkCodeOptimizerAgent agent = new AdkCodeOptimizerAgent(tools, (s, u) -> "{}", Map.of(), 5, 2);

        String content = "public class Demo { int v = 1; }\n".repeat(40);
        String first = agent.deduplicateReadObservation("core/Demo.java", content, 2);
        assertEquals(content, first);

        String second = agent.deduplicateReadObservation("core/Demo.java", content, 5);
        assertEquals("[cache-ref: core/Demo.java unchanged since Turn 2]", second);

        // After editing/invalidating, next read returns full fresh content
        agent.invalidateReadCache("core/Demo.java");
        String afterEdit = agent.deduplicateReadObservation("core/Demo.java", content, 6);
        assertEquals(content, afterEdit);
    }

    @Test
    void ratchetFailsOnLowCacheRatesCompositeDropAndSecurityRegression() {
        var baseline = VitalsScorecard.buildCandidate("baseline", "base-sha", 80.0, 96.0);

        // Fail V05 < 95%
        var lowV05 = VitalsScorecard.buildCandidate("cand-low-v05", "sha1", 92.0, 100.0);
        var rV05 = VitalsScorecard.evaluateRatchet(baseline, lowV05, 95.0);
        assertFalse(rV05.passed());
        assertTrue(rV05.violations().stream().anyMatch(v -> v.contains("V05")));

        // Fail V12 < 95%
        var lowV12 = VitalsScorecard.buildCandidate("cand-low-v12", "sha2", 97.0, 80.0);
        var rV12 = VitalsScorecard.evaluateRatchet(baseline, lowV12, 95.0);
        assertFalse(rV12.passed());
        assertTrue(rV12.violations().stream().anyMatch(v -> v.contains("V12")));

        // Fail V17 security regression
        Map<String, Double> scores = new LinkedHashMap<>();
        VitalsScorecard.DEFINITIONS.forEach(d -> scores.put(d.id(), 98.0));
        scores.put("V17", 95.0);
        var secDrop = VitalsScorecard.compute("cand-sec", "sha3", 98.0, scores, Map.of(), Map.of(), null);
        var rSec = VitalsScorecard.evaluateRatchet(baseline, secDrop, 95.0);
        assertFalse(rSec.passed());
        assertTrue(rSec.violations().stream().anyMatch(v -> v.contains("V17")));

        // Pass when >= 95% V05 & V12 and composite/security non-regressing
        var good = VitalsScorecard.buildCandidate("cand-ok", "sha4", 97.0, 100.0);
        var rOk = VitalsScorecard.evaluateRatchet(baseline, good, 95.0);
        assertTrue(rOk.passed(), "Expected pass, got " + rOk.violations());
        assertTrue(rOk.delta() > 0.0);
    }

    @Test
    void persistedBaselineAndCandidateVitalsSatisfyRatchet() throws Exception {
        Path baselinePath = Path.of("triage-state/vitals-baseline.json");
        Path vitalsPath = Path.of("triage-state/vitals.json");
        if (!Files.isRegularFile(baselinePath) || !Files.isRegularFile(vitalsPath)) {
            return;
        }
        var baseline = VitalsScorecard.parseScorecard(Files.readString(baselinePath, StandardCharsets.UTF_8));
        var candidate = VitalsScorecard.parseScorecard(Files.readString(vitalsPath, StandardCharsets.UTF_8));
        var res = VitalsScorecard.evaluateRatchet(baseline, candidate, 95.0);
        assertTrue(res.passed(), "Persisted vitals ratchet failed: " + res.violations());
        assertTrue(candidate.vitalScore("V05") >= 95.0);
        assertEquals(100.0, candidate.vitalScore("V12"));
        assertTrue(candidate.compositeScore() > baseline.compositeScore());
    }
}
