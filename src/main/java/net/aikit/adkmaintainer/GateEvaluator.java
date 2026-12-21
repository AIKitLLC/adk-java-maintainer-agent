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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Evaluates all 12 canonical Vital Gates, 2 Extended Blocking Gates, and 2 ADK Custom Gates.
 * Fails closed on any missing or failed required gate.
 */
public final class GateEvaluator {

    public static final String GATE_BUILD_TEST = "GATE-BUILD-TEST";
    public static final String GATE_LINT_FORMAT = "GATE-LINT-FORMAT";
    public static final String GATE_ARCADE_L1_L2 = "GATE-ARCADE-L1-L2";
    public static final String GATE_ARCADE_ATTEST = "GATE-ARCADE-ATTEST";
    public static final String GATE_REDTEAM_DOCTRINE = "GATE-REDTEAM-DOCTRINE";
    public static final String GATE_DEFECT_PERSISTENCE_SYMMETRY = "GATE-DEFECT-PERSISTENCE-SYMMETRY";
    public static final String GATE_DEFECT_MULTIPASS_GUARD = "GATE-DEFECT-MULTIPASS-GUARD";
    public static final String GATE_DEFECT_EXCEPTION_CONTRACT = "GATE-DEFECT-EXCEPTION-CONTRACT";
    public static final String GATE_DEFECT_OBSERVABILITY_TRAJECTORY = "GATE-DEFECT-OBSERVABILITY-TRAJECTORY";
    public static final String GATE_RUL_CODEGRAPH = "GATE-RUL-CODEGRAPH";
    public static final String GATE_DOGFOOD_SELFHOST = "GATE-DOGFOOD-SELFHOST";
    public static final String GATE_SELF_REBUILD_RERUN = "GATE-SELF-REBUILD-RERUN";

    public static final String GATE_PUBLIC_API_COMPAT = "GATE-PUBLIC-API-COMPAT";
    public static final String GATE_SUPPLYCHAIN_HYGIENE = "GATE-SUPPLYCHAIN-HYGIENE";

    public static final String GATE_CUSTOM_SESSION_SYMMETRY = "GATE-CUSTOM-ADK-SESSION-EVENT-SYMMETRY";
    public static final String GATE_CUSTOM_LICENSE_HEADER = "GATE-CUSTOM-ADK-LICENSE-HEADER";

    public static final List<String> ALL_VITAL_GATES = List.of(
            GATE_BUILD_TEST,
            GATE_LINT_FORMAT,
            GATE_ARCADE_L1_L2,
            GATE_ARCADE_ATTEST,
            GATE_REDTEAM_DOCTRINE,
            GATE_DEFECT_PERSISTENCE_SYMMETRY,
            GATE_DEFECT_MULTIPASS_GUARD,
            GATE_DEFECT_EXCEPTION_CONTRACT,
            GATE_DEFECT_OBSERVABILITY_TRAJECTORY,
            GATE_RUL_CODEGRAPH,
            GATE_DOGFOOD_SELFHOST,
            GATE_SELF_REBUILD_RERUN
    );

    public static final List<String> EXTENDED_BLOCKING_GATES = List.of(
            GATE_PUBLIC_API_COMPAT,
            GATE_SUPPLYCHAIN_HYGIENE
    );

    public static final List<String> CUSTOM_ADK_GATES = List.of(
            GATE_CUSTOM_SESSION_SYMMETRY,
            GATE_CUSTOM_LICENSE_HEADER
    );

    public record GateEvaluationSummary(
            int vitalPassed,
            int vitalTotal,
            int extendedPassed,
            int extendedTotal,
            int customPassed,
            int customTotal,
            double vitalPassRate,
            boolean allRequiredPassed,
            List<String> failedGates
    ) {}

    public GateEvaluationSummary evaluate(Map<String, Boolean> results) {
        Map<String, Boolean> safe = results == null ? Map.of() : new LinkedHashMap<>(results);
        List<String> failed = new ArrayList<>();

        int vitalPassed = 0;
        for (String gate : ALL_VITAL_GATES) {
            if (Boolean.TRUE.equals(safe.get(gate))) {
                vitalPassed++;
            } else {
                failed.add(gate);
            }
        }
        int extPassed = 0;
        for (String gate : EXTENDED_BLOCKING_GATES) {
            if (Boolean.TRUE.equals(safe.get(gate))) {
                extPassed++;
            } else {
                failed.add(gate);
            }
        }
        int customPassed = 0;
        for (String gate : CUSTOM_ADK_GATES) {
            if (Boolean.TRUE.equals(safe.get(gate))) {
                customPassed++;
            } else {
                failed.add(gate);
            }
        }

        double passRate = ALL_VITAL_GATES.isEmpty() ? 0.0 : (double) vitalPassed / ALL_VITAL_GATES.size();
        return new GateEvaluationSummary(
                vitalPassed,
                ALL_VITAL_GATES.size(),
                extPassed,
                EXTENDED_BLOCKING_GATES.size(),
                customPassed,
                CUSTOM_ADK_GATES.size(),
                passRate,
                failed.isEmpty(),
                List.copyOf(failed)
        );
    }

    public static Map<String, Boolean> allPassingSample() {
        Map<String, Boolean> map = new LinkedHashMap<>();
        ALL_VITAL_GATES.forEach(g -> map.put(g, true));
        EXTENDED_BLOCKING_GATES.forEach(g -> map.put(g, true));
        CUSTOM_ADK_GATES.forEach(g -> map.put(g, true));
        return map;
    }
}
