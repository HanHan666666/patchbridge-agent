package io.patchbridge.agent.core.model.target;

import static org.junit.jupiter.api.Assertions.*;

import io.patchbridge.agent.core.compaction.ContextCompactionSettings;
import io.patchbridge.agent.core.conversation.*;
import io.patchbridge.agent.core.model.*;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** 切换矩阵的能力与预算边界：只检查工作上下文，失败不改写完整展示历史或旧状态。 */
class ModelHandoffServiceTest {
    /** 原会话引用不需要重新解析，切换必须验证实际的新目标。 */
    private static final ModelTargetRef SOURCE = new ModelTargetRef("source", 1);
    /** 测试中的显式新目标。 */
    private static final ModelTargetRef TARGET = new ModelTargetRef("destination", 1);

    /** 保留尾部含图片时，不支持图片的目标必须在协议预检之前拒绝。 */
    @Test
    void rejectsRetainedImageWithoutChangingSource() {
        ConversationContext source = source(Collections.singletonList(imageMessage()), null);
        RecordingAdapter adapter = new RecordingAdapter();
        ModelHandoffService service = service(false, true, 10000, adapter);

        ModelTargetException failure = assertThrows(ModelTargetException.class,
                () -> handoff(service, source));

        assertEquals("MODEL_TARGET_INCOMPATIBLE", failure.getCode());
        assertNull(adapter.validated);
        assertEquals(SOURCE, source.getModelTarget());
        assertNotNull(source.getModelContext().getModelState());
        assertTrue(source.getMessages().get(0).getBlocks().get(0) instanceof ImageBlock);
    }

    /** 已压缩的图片与工具前缀只属于展示历史，不能阻止目标接续纯文本工作尾部。 */
    @Test
    void compactedImageAndToolPrefixRemainVisibleWhenTargetOnlySupportsText() {
        AgentMessage call = new AgentMessage("assistant-tool", MessageRole.ASSISTANT,
                Collections.<ContentBlock>singletonList(new ToolCallBlock("call-1", "local.echo",
                        Collections.<String, Object>emptyMap())));
        AgentMessage result = new AgentMessage("tool-result", MessageRole.TOOL,
                Collections.<ContentBlock>singletonList(new ToolResultBlock("call-1", "local.echo",
                        ToolResultStatus.SUCCESS, ToolResultBlock.Execution.COMPLETED,
                        Collections.singletonList(new TextBlock("已完成")))));
        AgentMessage retained = new AgentMessage("retained", MessageRole.USER,
                Collections.<ContentBlock>singletonList(new TextBlock("继续文本任务")));
        ContextCompactionCheckpoint checkpoint = new ContextCompactionCheckpoint("checkpoint",
                "已识别图片并完成查询", ContextCompactionTrigger.MANUAL,
                "2026-10-03T00:00:00Z", 3000, 100, 2);
        ConversationContext source = source(Arrays.asList(imageMessage(), call, result, retained),
                new ModelContext(checkpoint, "retained", oldState(), null));
        RecordingAdapter adapter = new RecordingAdapter();

        ConversationContext candidate = handoff(service(false, false, 10000, adapter), source);

        assertEquals(source.getMessages(), candidate.getMessages());
        assertSame(checkpoint, candidate.getModelContext().getCheckpoint());
        assertEquals("retained", candidate.getModelContext().getFirstRetainedMessageId());
        assertNull(candidate.getModelContext().getModelState());
        assertEquals(0, candidate.getModelContext().getUsage().getToolDefinitionTokens());
        assertEquals(2, adapter.validated.getMessages().size());
        assertTrue(adapter.validated.getMessages().get(0).getBlocks().get(0) instanceof TextBlock);
        assertSame(retained, adapter.validated.getMessages().get(1));
        assertNull(adapter.validated.getModelState());
        assertNotNull(source.getModelContext().getModelState());
        assertEquals(SOURCE, source.getModelTarget());
    }

    /** 即使当前工具目录为空，真实保留的 Tool Call 历史仍要求新目标支持工具。 */
    @Test
    void rejectsRetainedToolHistoryWithoutToolCapability() {
        AgentMessage call = new AgentMessage("assistant-tool", MessageRole.ASSISTANT,
                Collections.<ContentBlock>singletonList(new ToolCallBlock("call-1", "local.echo",
                        Collections.<String, Object>emptyMap())));
        RecordingAdapter adapter = new RecordingAdapter();
        ModelTargetException failure = assertThrows(ModelTargetException.class,
                () -> handoff(service(true, false, 10000, adapter), source(Collections.singletonList(call), null)));
        assertEquals("MODEL_TARGET_INCOMPATIBLE", failure.getCode());
        assertNull(adapter.validated);
    }

    /** 更小窗口装不下时只能拒绝候选，不能删除历史、保存新引用或清除旧私有状态。 */
    @Test
    void rejectsSmallerWindowWithoutChangingSource() {
        AgentMessage large = new AgentMessage("large", MessageRole.USER,
                Collections.<ContentBlock>singletonList(new TextBlock(
                        String.join("", Collections.nCopies(5000, "超")))));
        ConversationContext source = source(Collections.singletonList(large), null);
        RecordingAdapter adapter = new RecordingAdapter();
        ModelTargetException failure = assertThrows(ModelTargetException.class,
                () -> handoff(service(true, true, 1000, adapter), source));
        assertEquals("MODEL_TARGET_CONTEXT_TOO_LARGE", failure.getCode());
        assertEquals(SOURCE, source.getModelTarget());
        assertSame(large, source.getMessages().get(0));
        assertNotNull(source.getModelContext().getModelState());
    }

    /** 统一使用可信 JVM 入口，不让身份构造影响本组能力与预算断言。 */
    private static ConversationContext handoff(ModelHandoffService service, ConversationContext source) {
        return service.prepare(source, TARGET, Collections.<ModelToolDefinition>emptyList(),
                ModelAccessContext.trustedJvm());
    }

    /** 创建带旧协议状态的只读源上下文。 */
    private static ConversationContext source(List<AgentMessage> messages, ModelContext context) {
        return new ConversationContext(messages, SOURCE,
                context == null ? new ModelContext(null, null, oldState(), null) : context);
    }

    /** 原始私有状态只用于确认切换没有回写源对象。 */
    private static ModelState oldState() {
        return new ModelState("source-private/v1", Collections.singletonMap("opaque", "source-state"));
    }

    /** 图片字节内容不影响目标能力检查，真正识图由 Browser 真实模型验收。 */
    private static AgentMessage imageMessage() {
        return new AgentMessage("image", MessageRole.USER,
                Collections.<ContentBlock>singletonList(new ImageBlock(ImageSource.base64("image/png", "AQID"))));
    }

    /** 只装配实际目标；出站调用与私有状态投影都不属于 handoff 的职责。 */
    private static ModelHandoffService service(boolean images, boolean tools, int window, RecordingAdapter adapter) {
        ResolvedModelTarget target = new ResolvedModelTarget(TARGET, "测试目标", "test", true,
                images, tools, new ContextCompactionSettings(window, 200, 100), adapter);
        return new ModelHandoffService(new ModelProviderRouter(
                new ImmutableModelTargetCatalog(Collections.singletonList(target), TARGET),
                (access, resolved) -> true));
    }

    /** 仅记录编码预检输入，测试必须在没有模型请求和状态翻译的情况下完成。 */
    private static final class RecordingAdapter implements ModelProtocolAdapter {
        /** 预检候选用于确认图片和工具前缀已按检查点投影。 */
        private ModelRequest validated;

        /** 保存只读请求引用；能力拒绝发生在调用此方法之前。 */
        @Override
        public void validate(ModelRequest request) {
            validated = request;
        }

        /** handoff 不允许为了验证候选而消耗真实模型调用。 */
        @Override
        public ModelCall stream(ModelRequest request, ModelStreamListener listener) {
            throw new AssertionError("切换不得调用模型");
        }

        /** 跨目标只能清除旧状态，不让原协议状态投影到新协议。 */
        @Override
        public ModelState project(ModelState state, List<AgentMessage> messages) {
            throw new AssertionError("切换不得翻译私有状态");
        }
    }
}
