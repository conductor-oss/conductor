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
package org.conductoross.conductor.ai.providers.anthropic;

import java.util.List;

import org.conductoross.conductor.ai.providers.anthropic.api.AnthropicMessagesApi;
import org.conductoross.conductor.ai.providers.anthropic.api.AnthropicMessagesApi.MessagesRequest;
import org.conductoross.conductor.ai.providers.anthropic.api.AnthropicMessagesApi.MessagesResponse;
import org.conductoross.conductor.ai.providers.anthropic.api.AnthropicMessagesApi.ResponseContentBlock;
import org.conductoross.conductor.ai.providers.anthropic.api.AnthropicMessagesApi.ResponseUsage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.prompt.Prompt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * reasoningEffort "none" turns thinking off. Recent Claude models think by default when the
 * thinking field is omitted, and each line has its own off switch: Sonnet 5.5 takes {@code
 * between_tools} (it rejects {@code disabled}), Sonnet 5 / Haiku 5.x / Opus 5 take {@code
 * disabled}, Opus 5.5 / Fable / Mythos cannot turn it off (lowest effort instead), and the 4.x
 * lines do not think unless asked.
 */
class AnthropicThinkingOffTest {

    /** The request a "none" call sends for {@code model}, with an optional thinking budget. */
    private static MessagesRequest send(String model, Integer budget) throws Exception {
        AnthropicMessagesApi api = mock(AnthropicMessagesApi.class);
        when(api.createMessage(any(MessagesRequest.class)))
                .thenReturn(
                        new MessagesResponse(
                                "msg_1",
                                "message",
                                "assistant",
                                List.of(
                                        new ResponseContentBlock(
                                                "text", "ok", null, null, null, null, null, null,
                                                null)),
                                model,
                                "end_turn",
                                null,
                                new ResponseUsage(1, 1, null, null)));
        var options = AnthropicChatOptions.builder().model(model).reasoningEffort("none");
        if (budget != null) {
            options.thinkingBudgetTokens(budget);
        }
        new AnthropicChatModel(api).call(new Prompt("hi", options.build()));
        ArgumentCaptor<MessagesRequest> captor = ArgumentCaptor.forClass(MessagesRequest.class);
        verify(api).createMessage(captor.capture());
        return captor.getValue();
    }

    @ParameterizedTest
    @CsvSource(
            value = {
                "claude-sonnet-5-5, between_tools, ",
                "claude-sonnet-5-5-20261001, between_tools, ",
                "claude-sonnet-5, disabled, ",
                "claude-haiku-5-5, disabled, ",
                "claude-opus-5, disabled, ",
                "claude-opus-5-5, , low",
                "claude-fable-5-2, , low",
                "claude-mythos-5-1, , low",
                "claude-opus-4-8, , ",
                "claude-sonnet-4-6, , ",
                "claude-haiku-4-5, , "
            })
    void eachLineGetsItsOwnOffSwitch(String model, String thinking, String effort) {
        AnthropicChatModel.ThinkingOff off = AnthropicChatModel.thinkingOff(model);
        assertEquals(thinking, off.thinking() == null ? null : off.thinking().type(), model);
        assertEquals(effort, off.effort(), model);
    }

    @Test
    void sonnet55SendsBetweenToolsAndNoEffort() throws Exception {
        MessagesRequest request = send("claude-sonnet-5-5", null);
        assertEquals("between_tools", request.thinking().type());
        assertNull(request.thinking().budgetTokens());
        assertNull(
                request.outputConfig(), "between_tools rejects xhigh and max; no effort is sent");
    }

    @Test
    void anOffSwitchReplacesAThinkingBudget() throws Exception {
        MessagesRequest request = send("claude-haiku-5-5", 8000);
        assertEquals("disabled", request.thinking().type());
        assertNull(request.thinking().budgetTokens());
    }

    @Test
    void opus55CannotTurnThinkingOffAndGetsTheLowestEffort() throws Exception {
        MessagesRequest request = send("claude-opus-5-5", null);
        assertNull(request.thinking());
        assertEquals("low", request.outputConfig().effort());
    }

    @Test
    void earlierModelsSendNothing() throws Exception {
        MessagesRequest request = send("claude-sonnet-4-6", null);
        assertNull(request.thinking());
        assertNull(request.outputConfig());
    }
}
