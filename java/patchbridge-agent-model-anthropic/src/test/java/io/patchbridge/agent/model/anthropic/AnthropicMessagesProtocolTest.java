package io.patchbridge.agent.model.anthropic;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.patchbridge.agent.core.error.ModelGatewayException;
import io.patchbridge.agent.core.model.*;
import io.patchbridge.agent.core.model.target.ModelTargetException;
import io.patchbridge.agent.core.model.target.ModelTargetRef;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Messages 协议的真实流事件形状回归：签名只进私有状态，完整终止后才能续接。 */
class AnthropicMessagesProtocolTest {
    /** 使用固定引用，验证编码时不将会话路由字段发送给上游。 */
    private static final ModelTargetRef TARGET = new ModelTargetRef("messages-test", 1);

    /** 协议实现每次请求创建独立 Decoder。 */
    private final AnthropicMessagesProtocol protocol =
            new AnthropicMessagesProtocol(new ObjectMapper());

    /** URL 与内嵌图片必须分别编码为 Messages 的来源结构，不能混入框架字段。 */
    @Test
    void encodesBothImageSources() {
        AgentMessage user = new AgentMessage("image-user", MessageRole.USER,
                Arrays.<ContentBlock>asList(new TextBlock("识别图片"),
                        new ImageBlock(ImageSource.url("https://example.com/image.png")),
                        new ImageBlock(ImageSource.base64("image/png", "AQID"))));
        Map<String, Object> body = protocol.prepare(request(null, Collections.singletonList(user)), "deepseek-flash");
        com.fasterxml.jackson.databind.JsonNode encoded = new ObjectMapper().valueToTree(body);
        assertEquals("url", encoded.at("/messages/0/content/1/source/type").asText());
        assertEquals("https://example.com/image.png", encoded.at("/messages/0/content/1/source/url").asText());
        assertEquals("base64", encoded.at("/messages/0/content/2/source/type").asText());
        assertEquals("image/png", encoded.at("/messages/0/content/2/source/media_type").asText());
        assertEquals("AQID", encoded.at("/messages/0/content/2/source/data").asText());
        assertFalse(body.toString().contains("image-user"));
    }

    /** index 是内容块身份；两个工具的参数交错、逆序关闭不能混合或提前封闭消息。 */
    @Test
    void interleavedToolBlocksKeepTheirIdentityAndArguments() throws Exception {
        ModelRequest request = twoToolRequest();
        List<?> definitions = (List<?>) protocol.prepare(request, "deepseek-flash").get("tools");
        String first = (String) ((Map<?, ?>) definitions.get(0)).get("name");
        String second = (String) ((Map<?, ?>) definitions.get(1)).get("name");
        List<ModelStreamEvent> events = new ArrayList<ModelStreamEvent>();
        ModelStreamListener listener = listener(events);
        AnthropicMessagesProtocol.Decoder decoder = protocol.decoder(request);
        startMessage(decoder, listener);
        startTool(decoder, listener, 0, "call-a", first);
        toolDelta(decoder, listener, 0, "{\"serial\":\"");
        startTool(decoder, listener, 1, "call-b", second);
        toolDelta(decoder, listener, 1, "{\"workshop\":\"");
        toolDelta(decoder, listener, 0, "A-1\"}");
        toolDelta(decoder, listener, 1, "B-2\"}");
        feed(decoder, listener, "content_block_stop", "{\"type\":\"content_block_stop\",\"index\":1}");
        assertTrue(events.stream().noneMatch(event -> event instanceof ModelMessageStopEvent));
        feed(decoder, listener, "content_block_stop", "{\"type\":\"content_block_stop\",\"index\":0}");
        feed(decoder, listener, "message_delta", "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"tool_use\"},\"usage\":{\"output_tokens\":7}}");
        assertTrue(decoder.accept("message_stop", "{\"type\":\"message_stop\"}", listener));
        decoder.finish();
        Map<Integer, StringBuilder> arguments = new LinkedHashMap<Integer, StringBuilder>();
        List<String> identities = new ArrayList<String>();
        for (ModelStreamEvent event : events) {
            if (event instanceof ModelBlockStartEvent) {
                ModelBlockStartEvent start = (ModelBlockStartEvent) event;
                identities.add(start.getBlock().getCallId() + ":" + start.getBlock().getName());
                arguments.put(start.getIndex(), new StringBuilder());
            } else if (event instanceof ModelBlockDeltaEvent) {
                ModelBlockDeltaEvent delta = (ModelBlockDeltaEvent) event;
                arguments.get(delta.getIndex()).append(delta.getDelta().getArgumentsDelta());
            }
        }
        assertEquals(Arrays.asList("call-a:local.echo", "call-b:local.lookup"), identities);
        assertEquals("{\"serial\":\"A-1\"}", arguments.get(0).toString());
        assertEquals("{\"workshop\":\"B-2\"}", arguments.get(1).toString());
        assertEquals(1, events.stream().filter(event -> event instanceof ModelMessageStopEvent).count());
    }

    /** 上游错误和带半截参数的 EOF 都不能发布可保存的消息终态。 */
    @Test
    void streamErrorAndIncompleteToolInputDoNotPublishSuccess() throws Exception {
        for (boolean streamError : Arrays.asList(false, true)) {
            ModelRequest request = twoToolRequest();
            String alias = (String) ((Map<?, ?>) ((List<?>) protocol.prepare(request, "deepseek-flash").get("tools")).get(0)).get("name");
            List<ModelStreamEvent> events = new ArrayList<ModelStreamEvent>();
            ModelStreamListener listener = listener(events);
            AnthropicMessagesProtocol.Decoder decoder = protocol.decoder(request);
            startMessage(decoder, listener);
            startTool(decoder, listener, 0, "pending", alias);
            toolDelta(decoder, listener, 0, "{\"serial\":");
            if (streamError) {
                assertThrows(ModelGatewayException.class, () -> decoder.accept("error",
                        "{\"type\":\"error\",\"error\":{\"type\":\"overloaded_error\"}}", listener));
            } else {
                assertThrows(ModelGatewayException.class, decoder::finish);
            }
            assertTrue(events.stream().noneMatch(event -> event instanceof ModelMessageStopEvent));
        }
    }

    /** 私有块按内容数组顺序重放，关闭顺序和公开块编号不能改变签名位置。 */
    @Test
    void thinkingStateKeepsWireOrderWhenBlocksCloseInReverseOrder() {
        List<ModelStreamEvent> events = new ArrayList<ModelStreamEvent>();
        ModelStreamListener listener = listener(events);
        AnthropicMessagesProtocol.Decoder decoder = protocol.decoder(twoToolRequest());
        startMessage(decoder, listener);
        feed(decoder, listener, "content_block_start", "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"thinking\",\"thinking\":\"\"}}");
        feed(decoder, listener, "content_block_start", "{\"type\":\"content_block_start\",\"index\":1,\"content_block\":{\"type\":\"redacted_thinking\",\"data\":\"opaque-block\"}}");
        feed(decoder, listener, "content_block_stop", "{\"type\":\"content_block_stop\",\"index\":1}");
        feed(decoder, listener, "content_block_delta", "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"thinking_delta\",\"thinking\":\"原始思考\"}}");
        feed(decoder, listener, "content_block_delta", "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"signature_delta\",\"signature\":\"original-signature\"}}");
        feed(decoder, listener, "content_block_stop", "{\"type\":\"content_block_stop\",\"index\":0}");
        feed(decoder, listener, "message_delta", "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":3}}");
        assertTrue(decoder.accept("message_stop", "{\"type\":\"message_stop\"}", listener));
        ModelMessageStopEvent stop = (ModelMessageStopEvent) events.get(events.size() - 1);
        com.fasterxml.jackson.databind.JsonNode state = new ObjectMapper().valueToTree(stop.getModelState().getData());
        assertEquals("thinking", state.at("/thinkingByMessageId/a1/0/type").asText());
        assertEquals("original-signature", state.at("/thinkingByMessageId/a1/0/signature").asText());
        assertEquals("redacted_thinking", state.at("/thinkingByMessageId/a1/1/type").asText());
        assertEquals("opaque-block", state.at("/thinkingByMessageId/a1/1/data").asText());
        assertEquals(1, events.stream().filter(event -> event instanceof ModelBlockStartEvent).count());
    }

    /** 未开始或已关闭的 index 必须拒绝，不能将迟到参数拼入仍打开的另一个工具。 */
    @Test
    void rejectsUnknownAndClosedBlockIndexes() throws Exception {
        for (boolean closed : Arrays.asList(false, true)) {
            ModelRequest request = twoToolRequest();
            String alias = (String) ((Map<?, ?>) ((List<?>) protocol.prepare(request, "deepseek-flash").get("tools")).get(0)).get("name");
            List<ModelStreamEvent> events = new ArrayList<ModelStreamEvent>();
            ModelStreamListener listener = listener(events);
            AnthropicMessagesProtocol.Decoder decoder = protocol.decoder(request);
            startMessage(decoder, listener);
            startTool(decoder, listener, 0, "call-a", alias);
            if (closed) {
                feed(decoder, listener, "content_block_stop", "{\"type\":\"content_block_stop\",\"index\":0}");
            }
            assertThrows(ModelGatewayException.class, () -> toolDelta(decoder, listener, closed ? 0 : 1, "{}"));
            assertTrue(events.stream().noneMatch(event -> event instanceof ModelMessageStopEvent));
        }
    }

    /** 工具思考缺失原始签名时拒绝切换；合法续接只使用私有状态，保留展示块的独立边界。 */
    @Test
    void rejectsReasoningToolHistoryWithoutSignedState() {
        List<AgentMessage> history =
                Arrays.asList(
                        new AgentMessage(
                                "u1",
                                MessageRole.USER,
                                Collections.<ContentBlock>singletonList(new TextBlock("查询设备"))),
                        new AgentMessage(
                                "a1",
                                MessageRole.ASSISTANT,
                                Arrays.<ContentBlock>asList(
                                        new ReasoningBlock("展示思考"),
                                        new ToolCallBlock(
                                                "call1",
                                                "local.device_list",
                                                Collections.<String, Object>emptyMap()))));
        ModelTargetException failure =
                assertThrows(
                        ModelTargetException.class,
                        () -> protocol.prepare(request(null, history), "deepseek-flash"));
        assertEquals("MODEL_TARGET_INCOMPATIBLE", failure.getCode());

        Map<String, Object> thinking = new LinkedHashMap<String, Object>();
        thinking.put("type", "thinking");
        thinking.put("thinking", "原始协议思考");
        thinking.put("signature", "原始签名");
        ModelState state =
                new ModelState(
                        AnthropicMessagesProtocol.STATE_FORMAT,
                        Collections.<String, Object>singletonMap(
                                "thinkingByMessageId",
                                Collections.singletonMap(
                                        "a1", Collections.singletonList(thinking))));
        Map<String, Object> encoded = protocol.prepare(request(state, history), "deepseek-flash");
        assertTrue(encoded.toString().contains("原始签名"));
        assertFalse(encoded.toString().contains("展示思考"));
    }

    /** 一批工具的独立历史消息必须编码到同一条 user 消息，后续正常消息仍保持边界。 */
    @Test
    void toolResultBatchUsesOneWireMessageWithoutChangingHistory() {
        List<AgentMessage> history =
                Arrays.asList(
                        new AgentMessage(
                                "u1",
                                MessageRole.USER,
                                Collections.<ContentBlock>singletonList(new TextBlock("查询设备"))),
                        new AgentMessage(
                                "a1",
                                MessageRole.ASSISTANT,
                                Arrays.<ContentBlock>asList(
                                        new ToolCallBlock(
                                                "call1",
                                                "local.device_list",
                                                Collections.<String, Object>emptyMap()),
                                        new ToolCallBlock(
                                                "call2",
                                                "frontend.device_search",
                                                Collections.<String, Object>emptyMap()))),
                        new AgentMessage(
                                "t1",
                                MessageRole.TOOL,
                                Collections.<ContentBlock>singletonList(
                                        new ToolResultBlock(
                                                "call1",
                                                "local.device_list",
                                                ToolResultStatus.SUCCESS,
                                                ToolResultBlock.Execution.COMPLETED,
                                                Collections.singletonList(new TextBlock("设备结果"))))),
                        new AgentMessage(
                                "t2",
                                MessageRole.TOOL,
                                Collections.<ContentBlock>singletonList(
                                        new ToolResultBlock(
                                                "call2",
                                                "frontend.device_search",
                                                ToolResultStatus.ERROR,
                                                ToolResultBlock.Execution.NOT_EXECUTED,
                                                Collections.singletonList(new TextBlock("用户拒绝"))))),
                        new AgentMessage(
                                "a2",
                                MessageRole.ASSISTANT,
                                Collections.<ContentBlock>singletonList(new TextBlock("查询完成"))),
                        new AgentMessage(
                                "u2",
                                MessageRole.USER,
                                Collections.<ContentBlock>singletonList(new TextBlock("继续"))));

        Map<String, Object> encoded = protocol.prepare(request(null, history), "deepseek-flash");
        List<?> messages = (List<?>) encoded.get("messages");
        assertEquals(5, messages.size());
        Map<?, ?> combined = (Map<?, ?>) messages.get(2);
        assertEquals("user", combined.get("role"));
        List<?> results = (List<?>) combined.get("content");
        assertEquals(2, results.size());
        assertEquals("call1", ((Map<?, ?>) results.get(0)).get("tool_use_id"));
        assertEquals(false, ((Map<?, ?>) results.get(0)).get("is_error"));
        assertEquals("call2", ((Map<?, ?>) results.get(1)).get("tool_use_id"));
        assertEquals(true, ((Map<?, ?>) results.get(1)).get("is_error"));
        assertEquals("assistant", ((Map<?, ?>) messages.get(3)).get("role"));
        assertEquals("user", ((Map<?, ?>) messages.get(4)).get("role"));
        assertEquals(6, history.size());
        assertEquals(1, history.get(2).getBlocks().size());
        assertEquals(1, history.get(3).getBlocks().size());
    }

    /** DeepSeek Messages 返回的思考、签名与正文必须分离并可精确续接。 */
    @Test
    void signedThinkingStreamRoundTripsWithoutLeakingSignature() {
        ModelRequest request =
                request(
                        null,
                        Collections.singletonList(
                                new AgentMessage(
                                        "u1",
                                        MessageRole.USER,
                                        Collections.<ContentBlock>singletonList(
                                                new TextBlock("你好")))));
        List<ModelStreamEvent> events = new ArrayList<ModelStreamEvent>();
        AnthropicMessagesProtocol.Decoder decoder = protocol.decoder(request);
        ModelStreamListener listener = listener(events);

        feed(
                decoder,
                listener,
                "message_start",
                "{\"type\":\"message_start\",\"message\":{\"role\":\"assistant\",\"content\":[],\"usage\":{\"input_tokens\":5,\"output_tokens\":0}}}");
        feed(
                decoder,
                listener,
                "content_block_start",
                "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"thinking\",\"thinking\":\"\"}}");
        feed(
                decoder,
                listener,
                "content_block_delta",
                "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"thinking_delta\",\"thinking\":\"先想\"}}");
        feed(
                decoder,
                listener,
                "content_block_delta",
                "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"signature_delta\",\"signature\":\"signed-value\"}}");
        feed(
                decoder,
                listener,
                "content_block_stop",
                "{\"type\":\"content_block_stop\",\"index\":0}");
        feed(
                decoder,
                listener,
                "content_block_start",
                "{\"type\":\"content_block_start\",\"index\":1,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}");
        feed(
                decoder,
                listener,
                "content_block_delta",
                "{\"type\":\"content_block_delta\",\"index\":1,\"delta\":{\"type\":\"text_delta\",\"text\":\"答案\"}}");
        feed(
                decoder,
                listener,
                "content_block_stop",
                "{\"type\":\"content_block_stop\",\"index\":1}");
        feed(
                decoder,
                listener,
                "message_delta",
                "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":3}}");
        assertTrue(decoder.accept("message_stop", "{\"type\":\"message_stop\"}", listener));
        decoder.finish();

        assertEquals(7, events.size());
        ModelBlockDeltaEvent reasoning = (ModelBlockDeltaEvent) events.get(1);
        assertEquals("先想", reasoning.getDelta().getText());
        ModelMessageStopEvent stop = (ModelMessageStopEvent) events.get(6);
        assertEquals(ModelStopReason.END_TURN, stop.getStopReason());
        assertEquals(8L, stop.getUsage().getTotalTokens());
        assertEquals(AnthropicMessagesProtocol.STATE_FORMAT, stop.getModelState().getFormat());
        AgentMessage assistant =
                new AgentMessage(
                        "a1",
                        MessageRole.ASSISTANT,
                        Arrays.<ContentBlock>asList(new ReasoningBlock("先想"), new TextBlock("答案")));
        Map<String, Object> encoded =
                protocol.prepare(
                        request(
                                stop.getModelState(),
                                Arrays.asList(
                                        request.getMessages().get(0),
                                        assistant,
                                        new AgentMessage(
                                                "u2",
                                                MessageRole.USER,
                                                Collections.<ContentBlock>singletonList(
                                                        new TextBlock("继续"))))),
                        "deepseek-flash");
        assertFalse(encoded.containsKey("modelTarget"));
        assertTrue(encoded.toString().contains("signed-value"));
    }

    /** 断流不得把不完整的签名或 usage 当作成功结果保存。 */
    @Test
    void incompleteStreamCannotBecomeSuccess() {
        AnthropicMessagesProtocol.Decoder decoder =
                protocol.decoder(
                        request(
                                null,
                                Collections.singletonList(
                                        new AgentMessage(
                                                "u1",
                                                MessageRole.USER,
                                                Collections.<ContentBlock>singletonList(
                                                        new TextBlock("你好"))))));
        feed(
                decoder,
                listener(new ArrayList<ModelStreamEvent>()),
                "message_start",
                "{\"type\":\"message_start\",\"message\":{\"role\":\"assistant\",\"content\":[],\"usage\":{\"input_tokens\":1,\"output_tokens\":0}}}");
        assertThrows(ModelGatewayException.class, decoder::finish);
    }

    /** 点分 Tool 全名映射为合法长度的别名，回包必须恢复原名。 */
    @Test
    void toolAliasFitsMessagesLimitAndRoundTrips() {
        String original = "local.inventory.device_get";
        ModelToolDefinition tool =
                new ModelToolDefinition(
                        original,
                        "读取设备",
                        Collections.<String, Object>singletonMap("type", "object"));
        ModelRequest base =
                request(
                        null,
                        Collections.singletonList(
                                new AgentMessage(
                                        "u1",
                                        MessageRole.USER,
                                        Collections.<ContentBlock>singletonList(
                                                new TextBlock("读取设备")))));
        ModelRequest request =
                new ModelRequest(
                        "a1",
                        TARGET,
                        base.getMessages(),
                        Collections.singletonList(tool),
                        null,
                        null,
                        64);
        Map<String, Object> encoded = protocol.prepare(request, "deepseek-flash");
        Map<?, ?> definition = (Map<?, ?>) ((List<?>) encoded.get("tools")).get(0);
        String alias = (String) definition.get("name");
        assertEquals(64, alias.length());
        assertTrue(alias.matches("[A-Za-z0-9_-]{1,64}"));

        List<ModelStreamEvent> events = new ArrayList<ModelStreamEvent>();
        ModelStreamListener listener = listener(events);
        AnthropicMessagesProtocol.Decoder decoder = protocol.decoder(request);
        feed(
                decoder,
                listener,
                "message_start",
                "{\"type\":\"message_start\",\"message\":{\"role\":\"assistant\",\"content\":[],\"usage\":{\"input_tokens\":5,\"output_tokens\":0}}}");
        feed(
                decoder,
                listener,
                "content_block_start",
                "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"tool_use\",\"id\":\"call-1\",\"name\":\""
                        + alias
                        + "\",\"input\":{}}}");
        feed(
                decoder,
                listener,
                "content_block_delta",
                "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"device\\\":\\\"x\\\"}\"}}");
        feed(
                decoder,
                listener,
                "content_block_stop",
                "{\"type\":\"content_block_stop\",\"index\":0}");
        feed(
                decoder,
                listener,
                "message_delta",
                "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"tool_use\"},\"usage\":{\"output_tokens\":7}}");
        assertTrue(decoder.accept("message_stop", "{\"type\":\"message_stop\"}", listener));
        assertEquals(original, ((ModelBlockStartEvent) events.get(0)).getBlock().getName());
        assertEquals(
                ModelStopReason.TOOL_USE,
                ((ModelMessageStopEvent) events.get(events.size() - 1)).getStopReason());
    }

    /** 两工具目录用于验证按 index 隔离参数，避免只有一个工具时掩盖串流问题。 */
    private static ModelRequest twoToolRequest() {
        return new ModelRequest("a1", TARGET,
                Collections.singletonList(new AgentMessage("u1", MessageRole.USER,
                        Collections.<ContentBlock>singletonList(new TextBlock("查询")))),
                Arrays.asList(new ModelToolDefinition("local.echo", "回显", Collections.<String, Object>singletonMap("type", "object")),
                        new ModelToolDefinition("local.lookup", "查询", Collections.<String, Object>singletonMap("type", "object"))),
                null, null, 64);
    }

    /** 工具流测试共享的消息起点；usage 与完整结束分别验证。 */
    private static void startMessage(AnthropicMessagesProtocol.Decoder decoder, ModelStreamListener listener) {
        feed(decoder, listener, "message_start", "{\"type\":\"message_start\",\"message\":{\"role\":\"assistant\",\"content\":[],\"usage\":{\"input_tokens\":5,\"output_tokens\":0}}}");
    }

    /** 打开具备稳定身份但尚未提供完整参数的工具块。 */
    private static void startTool(AnthropicMessagesProtocol.Decoder decoder, ModelStreamListener listener,
            int index, String callId, String alias) {
        feed(decoder, listener, "content_block_start", "{\"type\":\"content_block_start\",\"index\":" + index
                + ",\"content_block\":{\"type\":\"tool_use\",\"id\":\"" + callId + "\",\"name\":\"" + alias + "\",\"input\":{}}}");
    }

    /** JSON 编码参数片段，避免测试夹具本身把反斜杠或中文转义错。 */
    private static void toolDelta(AnthropicMessagesProtocol.Decoder decoder, ModelStreamListener listener,
            int index, String partial) throws Exception {
        feed(decoder, listener, "content_block_delta", "{\"type\":\"content_block_delta\",\"index\":" + index
                + ",\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":" + new ObjectMapper().writeValueAsString(partial) + "}}");
    }

    /** 统一构造显式目标的请求。 */
    private static ModelRequest request(ModelState state, List<AgentMessage> messages) {
        return new ModelRequest(
                "a1",
                TARGET,
                messages,
                Collections.<ModelToolDefinition>emptyList(),
                state,
                null,
                64);
    }

    /** 将具名 SSE 事件送入实际 Decoder。 */
    private static void feed(
            AnthropicMessagesProtocol.Decoder decoder,
            ModelStreamListener listener,
            String type,
            String data) {
        assertFalse(decoder.accept(type, data, listener));
    }

    /** 保留领域事件以检查公开正文和私有状态边界。 */
    private static ModelStreamListener listener(List<ModelStreamEvent> events) {
        return new ModelStreamListener() {
            /** 收集已解码事件。 */
            @Override
            public void onEvent(ModelStreamEvent event) {
                events.add(event);
            }

            /** 协议内核不负责 HTTP 完成通知。 */
            @Override
            public void onCompleted() {}

            /** 测试输入不触发网络错误。 */
            @Override
            public void onError(Throwable error) {
                throw new AssertionError(error);
            }
        };
    }
}
