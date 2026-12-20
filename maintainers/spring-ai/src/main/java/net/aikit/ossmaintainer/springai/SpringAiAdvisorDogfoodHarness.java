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
package net.aikit.ossmaintainer.springai;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Self-dogfooding harness modeling Spring AI's {@code CallAdvisor}/{@code StreamAdvisor} chain
 * and dynamic reflection bridge to {@code org.springframework.ai.chat.client.advisor.ToolCallingAdvisor}
 * when {@code -Pdogfood-fork} links the local {@code AIKitLLC/spring-ai} JARs.
 *
 * <p>Guards two cross-framework defects directly:
 * <ul>
 *   <li>{@code GATE-CUSTOM-SPRINGAI-ADVISOR-SYSTEM-MESSAGES} ({@code spring-projects/spring-ai#7661},
 *       {@code PROB-ALL-CONTEXT-DROP}): all {@code SystemMessage} blocks must survive in order when
 *       internal conversation history is disabled.</li>
 *   <li>{@code GATE-CUSTOM-SPRINGAI-STREAM-CONTEXT} ({@code spring-projects/spring-ai#7510} historical,
 *       {@code PROB-ALL-EMPTY-STREAM}): originating {@code sessionId} must survive empty or
 *       early-terminating stream completions.</li>
 * </ul>
 */
public final class SpringAiAdvisorDogfoodHarness {

    public static final String FORK_ADVISOR_CLASS =
            "org.springframework.ai.chat.client.advisor.ToolCallingAdvisor";

    public enum MessageRole {
        SYSTEM, USER, ASSISTANT, TOOL
    }

    public record ChatMessage(MessageRole role, String content) {}

    public record AdvisorRequest(
            List<ChatMessage> messages,
            Map<String, Object> context,
            boolean internalConversationHistoryEnabled
    ) {
        public AdvisorRequest {
            messages = List.copyOf(messages);
            context = Collections.unmodifiableMap(new LinkedHashMap<>(context));
        }

        public List<ChatMessage> systemMessages() {
            return messages.stream().filter(m -> m.role() == MessageRole.SYSTEM).toList();
        }
    }

    public record AdvisorResponse(
            List<ChatMessage> forwardedMessages,
            Map<String, Object> context,
            boolean emptyStream,
            boolean sessionPersisted
    ) {}

    public interface CallAdvisor {
        String name();
        AdvisorResponse adviseCall(AdvisorRequest request, CallAdvisorChain chain);
    }

    public interface StreamAdvisor {
        String name();
        AdvisorResponse adviseStream(AdvisorRequest request, StreamAdvisorChain chain);
    }

    @FunctionalInterface
    public interface CallAdvisorChain {
        AdvisorResponse nextCall(AdvisorRequest request);
    }

    @FunctionalInterface
    public interface StreamAdvisorChain {
        AdvisorResponse nextStream(AdvisorRequest request);
    }

    /**
     * ToolCallingAdvisor forwarding contract.
     * When {@code preserveAllSystemMessages} is {@code true}, forwards every {@code SystemMessage}
     * in exact order even when {@code internalConversationHistoryEnabled} is {@code false}.
     * Setting {@code preserveAllSystemMessages} to {@code false} reproduces the #7661 regression.
     */
    public static final class ToolCallingAdvisorModel implements CallAdvisor {
        private final boolean preserveAllSystemMessages;

        public ToolCallingAdvisorModel(boolean preserveAllSystemMessages) {
            this.preserveAllSystemMessages = preserveAllSystemMessages;
        }

        @Override
        public String name() {
            return "ToolCallingAdvisor";
        }

        @Override
        public AdvisorResponse adviseCall(AdvisorRequest request, CallAdvisorChain chain) {
            List<ChatMessage> forwarded = new ArrayList<>();
            if (!request.internalConversationHistoryEnabled()) {
                boolean sawFirstSystem = false;
                for (ChatMessage msg : request.messages()) {
                    if (msg.role() == MessageRole.SYSTEM) {
                        if (preserveAllSystemMessages || !sawFirstSystem) {
                            forwarded.add(msg);
                            sawFirstSystem = true;
                        }
                    } else if (msg.role() == MessageRole.USER) {
                        forwarded.add(msg);
                    }
                }
            } else {
                forwarded.addAll(request.messages());
            }
            return chain.nextCall(new AdvisorRequest(
                    forwarded,
                    request.context(),
                    request.internalConversationHistoryEnabled()
            ));
        }
    }

    /**
     * StreamAdvisor session-context guard contract.
     * Binds {@code conversationId}/{@code sessionId} in immutable stream context before completion
     * so empty-stream or early-cancel paths still persist trajectory and session memory.
     */
    public static final class SessionMemoryStreamAdvisorModel implements StreamAdvisor {
        public static final String SESSION_ID_KEY = "chat_memory_conversation_id";
        private final boolean bindSessionBeforeStream;

        public SessionMemoryStreamAdvisorModel(boolean bindSessionBeforeStream) {
            this.bindSessionBeforeStream = bindSessionBeforeStream;
        }

        @Override
        public String name() {
            return "SessionMemoryStreamAdvisor";
        }

        @Override
        public AdvisorResponse adviseStream(AdvisorRequest request, StreamAdvisorChain chain) {
            Map<String, Object> streamContext = new LinkedHashMap<>(request.context());
            String sessionId = streamContext.get(SESSION_ID_KEY) instanceof String s && !s.isBlank()
                    ? s
                    : null;
            AdvisorResponse downstream = chain.nextStream(request);
            Map<String, Object> mergedContext = new LinkedHashMap<>(downstream.context());
            if (bindSessionBeforeStream && sessionId != null) {
                mergedContext.putIfAbsent(SESSION_ID_KEY, sessionId);
            }
            boolean hasSession = mergedContext.get(SESSION_ID_KEY) instanceof String s && !s.isBlank();
            return new AdvisorResponse(
                    downstream.forwardedMessages(),
                    Collections.unmodifiableMap(mergedContext),
                    downstream.emptyStream(),
                    hasSession
            );
        }
    }

    public record ForkBridgeStatus(
            boolean linked,
            String advisorClassName,
            List<String> advisorMethods
    ) {}

    public ForkBridgeStatus inspectLinkedForkClass() {
        Optional<Class<?>> loaded = tryLoadForkAdvisorClass();
        if (loaded.isEmpty()) {
            return new ForkBridgeStatus(false, FORK_ADVISOR_CLASS, List.of());
        }
        List<String> methods = java.util.Arrays.stream(loaded.get().getMethods())
                .map(m -> m.getName() + "(" + m.getParameterCount() + ")")
                .distinct()
                .sorted()
                .toList();
        return new ForkBridgeStatus(true, loaded.get().getName(), methods);
    }

    private Optional<Class<?>> tryLoadForkAdvisorClass() {
        try {
            return Optional.of(Class.forName(FORK_ADVISOR_CLASS));
        } catch (ClassNotFoundException ignored) {
            return Optional.empty();
        }
    }

    public record GateOutcome(String gateId, boolean passed, String detail) {}

    public GateOutcome verifyMultiSystemMessageGate(CallAdvisor advisor) {
        AdvisorRequest request = new AdvisorRequest(
                List.of(
                        new ChatMessage(MessageRole.SYSTEM, "Base maintainer policy"),
                        new ChatMessage(MessageRole.SYSTEM, "Cached repository architecture block"),
                        new ChatMessage(MessageRole.SYSTEM, "Turn-1 rul-codegraph blast-radius rules"),
                        new ChatMessage(MessageRole.USER, "Audit ToolCallingAdvisor #7661")
                ),
                Map.of("conversation_id", "sess-7661"),
                false
        );
        AdvisorResponse response = advisor.adviseCall(
                request,
                forwarded -> new AdvisorResponse(forwarded.messages(), forwarded.context(), false, true)
        );
        List<String> expected = request.systemMessages().stream().map(ChatMessage::content).toList();
        List<String> actual = response.forwardedMessages().stream()
                .filter(m -> m.role() == MessageRole.SYSTEM)
                .map(ChatMessage::content)
                .toList();
        boolean ok = expected.equals(actual);
        return new GateOutcome(
                "GATE-CUSTOM-SPRINGAI-ADVISOR-SYSTEM-MESSAGES",
                ok,
                ok ? "Preserved " + actual.size() + "/3 SystemMessage blocks in order"
                        : "Context drop: expected " + expected.size() + " SystemMessage blocks, forwarded " + actual.size()
        );
    }

    public GateOutcome verifyEmptyStreamContextGate(StreamAdvisor advisor) {
        AdvisorRequest request = new AdvisorRequest(
                List.of(new ChatMessage(MessageRole.USER, "Stream empty completion")),
                Map.of(SessionMemoryStreamAdvisorModel.SESSION_ID_KEY, "sess-7510"),
                false
        );
        AdvisorResponse response = advisor.adviseStream(
                request,
                ignored -> new AdvisorResponse(List.of(), Map.of(), true, false)
        );
        Object survivingId = response.context().get(SessionMemoryStreamAdvisorModel.SESSION_ID_KEY);
        boolean ok = response.emptyStream() && response.sessionPersisted() && "sess-7510".equals(survivingId);
        return new GateOutcome(
                "GATE-CUSTOM-SPRINGAI-STREAM-CONTEXT",
                ok,
                ok ? "Empty stream preserved sessionId=" + survivingId
                        : "Empty stream lost sessionId (persisted=" + response.sessionPersisted() + ")"
        );
    }
}
