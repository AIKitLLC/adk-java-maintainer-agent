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
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * Native Google ADK Java idioms ({@code LlmAgent}, {@code InMemoryRunner}, {@code FunctionTool},
 * {@code BaseSessionService}, {@code AdkSession}, {@code AdkEvent}) with symmetric JSON serialization
 * and a dynamic reflection bridge to {@code com.google.adk.*} when {@code -Pdogfood-fork} is active.
 */
public final class AdkRuntimeModel {

    public static final String FORK_LLM_AGENT_CLASS = "com.google.adk.agents.LlmAgent";
    public static final String FORK_RUNNER_CLASS = "com.google.adk.runner.InMemoryRunner";
    public static final String FORK_SESSION_SERVICE_CLASS = "com.google.adk.sessions.BaseSessionService";

    private AdkRuntimeModel() {}

    public record AdkEvent(
            String eventId,
            String invocationId,
            String author,
            String content,
            long timestampEpochMs
    ) {}

    public record AdkSession(
            String sessionId,
            String appName,
            String userId,
            Map<String, Object> state,
            List<AdkEvent> events,
            long lastUpdateEpochMs
    ) {
        public AdkSession {
            state = new LinkedHashMap<>(state);
            events = List.copyOf(events);
        }

        public AdkSession appendEvent(AdkEvent event, Map<String, Object> stateDelta) {
            Map<String, Object> nextState = new LinkedHashMap<>(state);
            if (stateDelta != null) {
                nextState.putAll(stateDelta);
            }
            List<AdkEvent> nextEvents = new ArrayList<>(events);
            nextEvents.add(event);
            long ts = Math.max(lastUpdateEpochMs, event.timestampEpochMs());
            return new AdkSession(sessionId, appName, userId, nextState, nextEvents, ts);
        }

        public String serialize() {
            Map<String, Object> root = new LinkedHashMap<>();
            root.put("session_id", sessionId);
            root.put("app_name", appName);
            root.put("user_id", userId);
            root.put("state", state);
            root.put("last_update_epoch_ms", lastUpdateEpochMs);
            List<Map<String, Object>> eventMaps = new ArrayList<>();
            for (AdkEvent e : events) {
                Map<String, Object> em = new LinkedHashMap<>();
                em.put("event_id", e.eventId());
                em.put("invocation_id", e.invocationId());
                em.put("author", e.author());
                em.put("content", e.content());
                em.put("timestamp_epoch_ms", e.timestampEpochMs());
                eventMaps.add(em);
            }
            root.put("events", eventMaps);
            return MiniJson.stringify(root);
        }

        public static AdkSession deserialize(String json) {
            Map<String, Object> root = MiniJson.parseObject(json);
            List<AdkEvent> events = new ArrayList<>();
            for (Object item : MiniJson.asList(root.get("events"))) {
                Map<String, Object> em = MiniJson.asObject(item);
                events.add(new AdkEvent(
                        MiniJson.asString(em.get("event_id"), ""),
                        MiniJson.asString(em.get("invocation_id"), ""),
                        MiniJson.asString(em.get("author"), ""),
                        MiniJson.asString(em.get("content"), ""),
                        MiniJson.asLong(em.get("timestamp_epoch_ms"), 0L)
                ));
            }
            return new AdkSession(
                    MiniJson.asString(root.get("session_id"), ""),
                    MiniJson.asString(root.get("app_name"), ""),
                    MiniJson.asString(root.get("user_id"), ""),
                    new LinkedHashMap<>(MiniJson.asObject(root.get("state"))),
                    events,
                    MiniJson.asLong(root.get("last_update_epoch_ms"), 0L)
            );
        }
    }

    public record FunctionTool(
            String name,
            String description,
            Function<Map<String, Object>, Map<String, Object>> handler
    ) {
        public Map<String, Object> invoke(Map<String, Object> args) {
            return handler.apply(args == null ? Map.of() : args);
        }
    }

    public interface BaseSessionService {
        AdkSession createSession(String appName, String userId, String sessionId, Map<String, Object> initialState);

        Optional<AdkSession> getSession(String appName, String userId, String sessionId);

        AdkSession appendEvent(AdkSession session, AdkEvent event, Map<String, Object> stateDelta);
    }

    public static final class InMemorySessionService implements BaseSessionService {
        private final Map<String, AdkSession> store = new ConcurrentHashMap<>();

        private static String key(String appName, String userId, String sessionId) {
            return appName + "\0" + userId + "\0" + sessionId;
        }

        @Override
        public AdkSession createSession(String appName, String userId, String sessionId, Map<String, Object> initialState) {
            AdkSession session = new AdkSession(
                    sessionId,
                    appName,
                    userId,
                    initialState == null ? Map.of() : initialState,
                    List.of(),
                    System.currentTimeMillis()
            );
            store.put(key(appName, userId, sessionId), session);
            return session;
        }

        @Override
        public Optional<AdkSession> getSession(String appName, String userId, String sessionId) {
            return Optional.ofNullable(store.get(key(appName, userId, sessionId)));
        }

        @Override
        public AdkSession appendEvent(AdkSession session, AdkEvent event, Map<String, Object> stateDelta) {
            AdkSession updated = session.appendEvent(event, stateDelta);
            store.put(key(updated.appName(), updated.userId(), updated.sessionId()), updated);
            return updated;
        }
    }

    public record LlmAgent(
            String name,
            String model,
            String instruction,
            List<FunctionTool> tools
    ) {
        public LlmAgent {
            tools = List.copyOf(tools);
        }

        public Optional<FunctionTool> findTool(String toolName) {
            return tools.stream().filter(t -> t.name().equals(toolName)).findFirst();
        }
    }

    public static final class InMemoryRunner {
        private final LlmAgent agent;
        private final BaseSessionService sessionService;

        public InMemoryRunner(LlmAgent agent, BaseSessionService sessionService) {
            this.agent = agent;
            this.sessionService = sessionService;
        }

        public LlmAgent agent() {
            return agent;
        }

        public BaseSessionService sessionService() {
            return sessionService;
        }

        public AdkSession invokeTool(
                AdkSession session,
                String invocationId,
                String toolName,
                Map<String, Object> args
        ) {
            FunctionTool tool = agent.findTool(toolName)
                    .orElseThrow(() -> new IllegalArgumentException("Unknown ADK FunctionTool: " + toolName));
            Map<String, Object> result = tool.invoke(args);
            AdkEvent event = new AdkEvent(
                    invocationId + "-" + (session.events().size() + 1),
                    invocationId,
                    agent.name(),
                    MiniJson.stringify(Map.of("tool", toolName, "result", result)),
                    System.currentTimeMillis()
            );
            return sessionService.appendEvent(session, event, Map.of("last_tool", toolName));
        }
    }

    public record ForkBridgeStatus(
            boolean llmAgentLinked,
            boolean runnerLinked,
            boolean sessionServiceLinked,
            String llmAgentClass,
            String runnerClass,
            String sessionServiceClass
    ) {}

    public static ForkBridgeStatus inspectForkBridge() {
        return new ForkBridgeStatus(
                tryLoad(FORK_LLM_AGENT_CLASS).isPresent(),
                tryLoad(FORK_RUNNER_CLASS).isPresent(),
                tryLoad(FORK_SESSION_SERVICE_CLASS).isPresent(),
                FORK_LLM_AGENT_CLASS,
                FORK_RUNNER_CLASS,
                FORK_SESSION_SERVICE_CLASS
        );
    }

    private static Optional<Class<?>> tryLoad(String name) {
        try {
            return Optional.of(Class.forName(name));
        } catch (ClassNotFoundException ignored) {
            return Optional.empty();
        }
    }
}
