/*
 * Copyright 2026 Conductor Authors.
 * <p>
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 * <p>
 * http://www.apache.org/licenses/LICENSE-2.0
 * <p>
 * Unless required by applicable law or agreed to in writing, software distributed under the License is distributed on
 * an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations under the License.
 */
package org.conductoross.conductor.ai;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.LoggerConfig;
import org.apache.logging.log4j.core.config.Property;
import org.conductoross.conductor.ai.providers.openai.OpenAI;
import org.conductoross.conductor.ai.providers.openai.OpenAIConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.core.env.StandardEnvironment;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * LLM-layer defects found while running the JavaScript SDK guardrail suite (suite 17) against a
 * local server. Each test asserts the correct behavior. On {@code main} both tests fail.
 */
class LLMDefectsTest {

    /**
     * A tool result is a valid last message for every provider. A "Please continue where you left
     * off." prompt after it reads as a new user request, and models then call the tool again with
     * that text.
     */
    @Test
    void nothingIsAppendedAfterAToolResult() {
        List<Message> messages = new ArrayList<>();
        messages.add(new UserMessage("Fetch the order"));
        messages.add(
                ToolResponseMessage.builder()
                        .responses(
                                List.of(
                                        new ToolResponseMessage.ToolResponse(
                                                "call_1", "fetch", "ORDER-42")))
                        .build());

        LLMHelper.ensureLastMessageIsFromUser(messages);

        assertThat(messages).hasSize(2);
        assertThat(messages.getLast()).isInstanceOf(ToolResponseMessage.class);
    }

    /** A provider that fails to start must not write its API key to the server log. */
    @Test
    void providerInitFailureDoesNotLogTheApiKey() {
        String apiKey = "sk-test-not-a-real-key-0123456789";
        FailingOpenAIConfiguration config = new FailingOpenAIConfiguration();
        config.setApiKey(apiKey);

        LoggerContext context = (LoggerContext) LogManager.getContext(false);
        LoggerConfig loggerConfig =
                context.getConfiguration().getLoggerConfig(AIModelProvider.class.getName());
        CapturingAppender appender = new CapturingAppender();
        appender.start();
        loggerConfig.addAppender(appender, null, null);
        context.updateLoggers();
        try {
            new AIModelProvider(List.of(config), new StandardEnvironment());
        } finally {
            loggerConfig.removeAppender(appender.getName());
            context.updateLoggers();
        }

        assertThat(appender.messages).as("log messages").isNotEmpty();
        assertThat(appender.messages).noneMatch(message -> message.contains(apiKey));
    }

    /** Collects the formatted messages that reach it. */
    static class CapturingAppender extends AbstractAppender {
        final List<String> messages = new CopyOnWriteArrayList<>();

        CapturingAppender() {
            super("llm-defects-capture", null, null, true, Property.EMPTY_ARRAY);
        }

        @Override
        public void append(LogEvent event) {
            messages.add(event.getMessage().getFormattedMessage());
        }
    }

    /** An OpenAI configuration whose model cannot start. */
    static class FailingOpenAIConfiguration extends OpenAIConfiguration {
        @Override
        public OpenAI get() {
            throw new IllegalStateException("cannot reach the provider");
        }
    }
}
