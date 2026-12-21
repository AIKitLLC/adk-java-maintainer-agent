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
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OsmMcpServerTest {

    @Test
    void initializesListsAndInvokesAllSixOsmTools(@TempDir Path tempDir) throws Exception {
        Files.writeString(
                tempDir.resolve("lessons.json"),
                """
                {
                  "schema_version": "1.0",
                  "project": "adk-java",
                  "lessons": [
                    {"lesson_id": "LESSON-ADK-1", "problem_id": "PROB-ALL-PERSISTENCE-ASYMMETRY", "gate_ids": ["GATE-CUSTOM-ADK-SESSION-EVENT-SYMMETRY"]}
                  ]
                }
                """,
                StandardCharsets.UTF_8
        );
        Path srcDir = tempDir.resolve("src/main/java");
        Files.createDirectories(srcDir);
        Files.writeString(
                srcDir.resolve("Demo.java"),
                "/* Copyright 2026 AI Kit LLC. Licensed under the Apache License, Version 2.0 */\npublic class Demo {}\n",
                StandardCharsets.UTF_8
        );

        OsmMcpServer server = new OsmMcpServer(tempDir);

        Map<String, Object> init = MiniJson.parseObject(server.handleJsonRpcMessage(
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2024-11-05\"}}"));
        assertEquals("2024-11-05", MiniJson.asObject(init.get("result")).get("protocolVersion"));

        Map<String, Object> listResp = MiniJson.parseObject(server.handleJsonRpcMessage(
                "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\",\"params\":{}}"));
        List<Object> tools = MiniJson.asList(MiniJson.asObject(listResp.get("result")).get("tools"));
        assertEquals(6, tools.size());

        for (String tool : OsmMcpServer.EXPOSED_TOOLS) {
            String args = tool.equals(OsmMcpServer.TOOL_SELF_REBUILD_RERUN) ? "{\"dry_run\":true}" : "{}";
            Map<String, Object> resp = MiniJson.parseObject(server.handleJsonRpcMessage(
                    "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{\"name\":\"" + tool + "\",\"arguments\":" + args + "}}"));
            Map<String, Object> result = MiniJson.asObject(resp.get("result"));
            assertFalse(MiniJson.asBoolean(result.get("isError"), true), "Tool failed: " + tool + " -> " + result);
            assertFalse(MiniJson.asObject(result.get("structuredContent")).isEmpty());
        }

        // Verify query_lessons filter works
        Map<String, Object> lessonsResp = MiniJson.parseObject(server.handleJsonRpcMessage(
                "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\",\"params\":{\"name\":\"osm.query_lessons\",\"arguments\":{\"problem_id\":\"PROB-ALL-PERSISTENCE-ASYMMETRY\"}}}"));
        Map<String, Object> sc = MiniJson.asObject(MiniJson.asObject(lessonsResp.get("result")).get("structuredContent"));
        assertEquals(1, MiniJson.asList(sc.get("lessons")).size());

        // Verify unknown tool returns JSON-RPC -32602
        Map<String, Object> errResp = MiniJson.parseObject(server.handleJsonRpcMessage(
                "{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"tools/call\",\"params\":{\"name\":\"osm.nope\",\"arguments\":{}}}"));
        assertEquals(-32602, MiniJson.asInt(MiniJson.asObject(errResp.get("error")).get("code"), 0));
        assertTrue(OsmMcpServer.EXPOSED_TOOLS.contains("osm.list_pairs"));
    }
}
