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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CodingWorkspaceToolsAndSpiGuardTest {

    private static final String APACHE_HEADER = """
            /*
             * Copyright 2026 AI Kit LLC.
             * Licensed under the Apache License, Version 2.0
             */
            """;

    @Test
    void exercisesAllFourteenSandboxedWorkspaceToolsAndWriteFile(@TempDir Path tempDir) throws Exception {
        Path modDir = tempDir.resolve("core/src/main/java/com/example");
        Files.createDirectories(modDir);
        Path sample = modDir.resolve("Sample.java");
        Files.writeString(sample, APACHE_HEADER + "package com.example;\npublic class Sample { int v = 1; }\n", StandardCharsets.UTF_8);

        CodingWorkspaceTools tools = new CodingWorkspaceTools(tempDir, "core");
        assertEquals(14, CodingWorkspaceTools.toolNames().size());

        assertTrue(tools.listFiles("core", 50).output().contains("Sample.java"));
        assertTrue(tools.searchCode("int v = 1", "core", 10).output().contains("Sample.java"));
        assertTrue(tools.readFile("core/src/main/java/com/example/Sample.java", 1, 20).output().contains("class Sample"));

        assertTrue(tools.editFile("core/src/main/java/com/example/Sample.java", "int v = 1;", "int v = 2;").ok());
        assertTrue(tools.createFile("core/src/main/java/com/example/Helper.java", APACHE_HEADER + "package com.example;\npublic class Helper {}\n").ok());
        assertTrue(tools.writeFile("core/src/main/java/com/example/Helper.java", APACHE_HEADER + "package com.example;\npublic class Helper { int ok = 1; }\n").ok());
        assertTrue(tools.writeFile("core/src/main/java/com/example/NewFile.java", APACHE_HEADER + "package com.example;\npublic class NewFile {}\n").ok());
        assertTrue(tools.moveFile("core/src/main/java/com/example/Helper.java", "core/src/main/java/com/example/HelperMoved.java").ok());

        var diff = MiniJson.parseObject(tools.gitDiffSummary().output());
        assertTrue(MiniJson.asInt(diff.get("changed_file_count"), 0) >= 3);

        assertTrue(tools.deleteFile("core/src/main/java/com/example/HelperMoved.java").ok());
        assertTrue(tools.revertFile("core/src/main/java/com/example/Sample.java").ok());
        assertTrue(Files.readString(sample, StandardCharsets.UTF_8).contains("int v = 1;"));

        // revertAll restores everything remaining
        assertTrue(tools.editFile("core/src/main/java/com/example/Sample.java", "int v = 1;", "int v = 9;").ok());
        assertTrue(tools.revertAll() >= 1);
        assertTrue(Files.readString(sample, StandardCharsets.UTF_8).contains("int v = 1;"));
        assertFalse(Files.exists(modDir.resolve("NewFile.java")));
    }

    @Test
    void enforcesPathJailApacheHeaderSecretsAndDiffCap(@TempDir Path tempDir) throws Exception {
        Path modDir = tempDir.resolve("core/src/main/java/com/example");
        Files.createDirectories(modDir);
        Path outside = tempDir.resolve("outside.txt");
        Files.writeString(outside, "forbidden", StandardCharsets.UTF_8);

        CodingWorkspaceTools tools = new CodingWorkspaceTools(tempDir, "core", 2, 10);

        // Path escape blocked
        assertFalse(tools.readFile("../secret.txt", 1, 5).ok());
        // Edit outside allowed module blocked
        assertFalse(tools.editFile("outside.txt", "forbidden", "changed").ok());
        // Missing Apache-2.0 header blocked on both create_file and write_file
        assertFalse(tools.createFile("core/src/main/java/com/example/NoHeader.java", "package com.example;\npublic class NoHeader {}\n").ok());
        assertFalse(tools.writeFile("core/src/main/java/com/example/NoHeader.java", "package com.example;\npublic class NoHeader {}\n").ok());
        // Dynamic secret-like string blocked (assembled to avoid literal prefixes)
        String syntheticToken = "gh" + "p_" + "01234567890123456789012345";
        assertFalse(tools.createFile(
                "core/src/main/java/com/example/Leaky.java",
                APACHE_HEADER + "package com.example;\nclass Leaky { String t = \"" + syntheticToken + "\"; }\n"
        ).ok());
        // Diff cap enforced (max 10 lines)
        String tooManyLines = APACHE_HEADER + "package com.example;\n" + "class Big {}\n".repeat(15);
        assertFalse(tools.createFile("core/src/main/java/com/example/Big.java", tooManyLines).ok());
        assertFalse(Files.exists(modDir.resolve("Big.java")));

        // Hard max guard
        assertThrows(IllegalArgumentException.class, () -> new CodingWorkspaceTools(tempDir, "core", 101, 2000));
        assertThrows(IllegalArgumentException.class, () -> new CodingWorkspaceTools(tempDir, "core", 50, 2001));
    }

    @Test
    void runBuildAndTestEnforcesAllowlistAndExecutesSafely(@TempDir Path tempDir) {
        List<List<String>> captured = new ArrayList<>();
        CodingWorkspaceTools tools = new CodingWorkspaceTools(tempDir, "", 50, 2000, (cmd, dir, timeout, scrub) -> {
            captured.add(cmd);
            assertTrue(scrub, "Build subprocess must scrub secret env vars");
            return new CodingWorkspaceTools.CommandOutput(0, "BUILD SUCCESS", false);
        });

        assertTrue(tools.runBuildAndTest("mvn -B -ntp test", 60).ok());
        assertTrue(tools.runBuildAndTest("./mvnw -B -ntp test", 60).ok());
        assertEquals(2, captured.size());

        // Blocks disallowed executables and shell metacharacters
        assertFalse(tools.runBuildAndTest("rm -rf /", 10).ok());
        assertFalse(tools.runBuildAndTest("bash -c echo", 10).ok());
        assertFalse(tools.runBuildAndTest("mvn test; echo pwn", 10).ok());
        assertFalse(tools.runBuildAndTest("mvn test && whoami", 10).ok());
        assertEquals(2, captured.size());
    }

    @Test
    void fetchOpenIssuesParserAndPrAllowlistEnforceGovernance(@TempDir Path tempDir) {
        String sampleIssuesJson = """
                [
                  {"number":42,"title":"Fix session restore","state":"open","html_url":"https://github.com/google/adk-java/issues/42","labels":[{"name":"bug"}]},
                  {"number":43,"title":"Open PR item","state":"open","html_url":"https://github.com/google/adk-java/pull/43","labels":[],"pull_request":{}}
                ]
                """;
        var parsed = CodingWorkspaceTools.parseOpenIssuesJson(sampleIssuesJson);
        assertEquals(2, parsed.size());
        assertEquals(42, parsed.get(0).number());
        assertEquals(List.of("bug"), parsed.get(0).labels());
        assertFalse(parsed.get(0).isPullRequest());
        assertTrue(parsed.get(1).isPullRequest());

        List<List<String>> gitCalls = new ArrayList<>();
        CodingWorkspaceTools tools = new CodingWorkspaceTools(tempDir, "", 50, 2000, (cmd, dir, timeout, scrub) -> {
            gitCalls.add(cmd);
            if (cmd.equals(List.of("git", "status", "--porcelain"))) {
                return new CodingWorkspaceTools.CommandOutput(0, "M src/main/java/Foo.java\n", false);
            }
            return new CodingWorkspaceTools.CommandOutput(0, "{\"number\":99}", false);
        });

        // Invalid slug blocked without network call
        assertFalse(tools.fetchOpenIssues("bad slug/../../etc", 5).ok());

        // Branch commit rejects main and accepts auto/fix-*
        assertFalse(tools.createBranchAndCommit("main", "bad").ok());
        assertTrue(tools.createBranchAndCommit("auto/fix-issue-42", "fix: restore session state").ok());

        // PR allowlist allows fork and self-repo ONLY, permanently blocks upstream google/adk-java
        assertNull(CodingWorkspaceTools.validatePrTarget("AIKitLLC/adk-java", "auto/fix-issue-42"));
        assertNull(CodingWorkspaceTools.validatePrTarget("AIKitLLC/adk-java-maintainer-agent", "auto/arcade-self-1"));
        assertNotNull(CodingWorkspaceTools.validatePrTarget("google/adk-java", "auto/fix-issue-42"));
        assertNotNull(CodingWorkspaceTools.validatePrTarget("tuannx" + "/adk-java", "auto/fix-issue-42"));
        assertNotNull(CodingWorkspaceTools.validatePrTarget("other/repo", "auto/fix-issue-42"));
        assertNotNull(CodingWorkspaceTools.validatePrTarget("AIKitLLC/adk-java", "main"));

        assertFalse(tools.openForkPr("google/adk-java", "main", "auto/fix-issue-42", "Title", "Body").ok());
        assertTrue(tools.openForkPr("AIKitLLC/adk-java", "main", "auto/fix-issue-42", "Title", "Body").ok());
        var prCmd = gitCalls.getLast();
        assertTrue(prCmd.contains("draft=false"), "PR must never be draft");
        assertTrue(prCmd.stream().anyMatch(s -> s.contains("Seven Mandatory Axes") && s.contains("20-Vital")));
    }

    @Test
    void metaInfSpiGuardBlocksMoveDeleteAndRename(@TempDir Path tempDir) throws Exception {
        Path spiDesc = tempDir.resolve("core/src/main/resources/META-INF/services/com.example.Spi");
        Files.createDirectories(spiDesc.getParent());
        Files.writeString(spiDesc, "com.example.DefaultSpi\n", StandardCharsets.UTF_8);

        Path importsDesc = tempDir.resolve("core/src/main/resources/META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports");
        Files.createDirectories(importsDesc.getParent());
        Files.writeString(importsDesc, "com.example.MyAutoConfig\n", StandardCharsets.UTF_8);

        Path javaDir = tempDir.resolve("core/src/main/java/com/example");
        Files.createDirectories(javaDir);
        Path spiFile = javaDir.resolve("DefaultSpi.java");
        Files.writeString(spiFile, APACHE_HEADER + "package com.example;\npublic class DefaultSpi {}\n", StandardCharsets.UTF_8);

        CodingWorkspaceTools tools = new CodingWorkspaceTools(tempDir, "core");
        assertEquals(List.of("com.example.DefaultSpi"), MetaInfSpiGuard.parseDescriptorFqns(spiDesc.toString(), "com.example.DefaultSpi\n"));

        var del = tools.deleteFile("core/src/main/java/com/example/DefaultSpi.java");
        assertFalse(del.ok());
        assertTrue(del.output().contains("META-INF"));

        var mov = tools.moveFile("core/src/main/java/com/example/DefaultSpi.java", "core/src/main/java/com/example/MovedSpi.java");
        assertFalse(mov.ok());
        assertTrue(mov.output().contains("META-INF"));

        var ren = tools.editFile("core/src/main/java/com/example/DefaultSpi.java", "class DefaultSpi", "class RenamedSpi");
        assertFalse(ren.ok());
        assertTrue(ren.output().contains("META-INF"));

        assertTrue(Files.isRegularFile(spiFile));
    }
}
