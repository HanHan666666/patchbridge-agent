package io.patchbridge.agent.model.openai;

import io.patchbridge.agent.core.error.ModelGatewayException;
import io.patchbridge.agent.core.model.*;
import io.patchbridge.agent.core.model.target.ModelTargetRef;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 工具别名只存在于供应商请求中，名称碰撞、长名称和目录变化不能破坏稳定身份。 */
class OpenAiToolNamesTest {
    /** 合法名称预留后再分配别名；目录与历史中的同名工具必须共享编码。 */
    @Test
    void mapsQualifiedAndLongNamesWithoutCollisions() {
        String longName = String.join("", Collections.nCopies(80, "a"));
        ModelRequest request = new ModelRequest("response", new ModelTargetRef("test", 1),
                Collections.singletonList(new AgentMessage("history", MessageRole.ASSISTANT,
                        Collections.<ContentBlock>singletonList(new ToolCallBlock("call", "old.tool",
                                Collections.<String, Object>emptyMap())))),
                Arrays.asList(tool("local.echo"), tool("local_echo"), tool("patchbridge_tool_0"),
                        tool(longName)), null, null, null);
        OpenAiToolNames names = new OpenAiToolNames(request);
        List<String> canonical = Arrays.asList("local.echo", "local_echo", "patchbridge_tool_0",
                longName, "old.tool");
        for (String name : canonical) {
            assertTrue(names.encode(name).matches("[a-zA-Z0-9_-]{1,64}"));
            assertEquals(name, names.decode(names.encode(name)));
        }
        assertEquals("local_echo", names.encode("local_echo"));
        assertEquals("patchbridge_tool_0", names.encode("patchbridge_tool_0"));
        assertEquals("patchbridge_tool_1", names.encode("local.echo"));
        assertTrue(names.describe(tool("local.echo")).contains("local.echo"));
        assertEquals("回显", names.describe(tool("local_echo")));
        assertEquals("local.echo", request.getTools().get(0).getName());
    }

    /** 未知供应商名称不可猜测为框架名称，防止错误调用被包装成合法事件。 */
    @Test
    void rejectsUnknownWireNames() {
        OpenAiToolNames names = new OpenAiToolNames(new ModelRequest("response",
                new ModelTargetRef("test", 1), Collections.<AgentMessage>emptyList(),
                Collections.singletonList(tool("local.echo")), null, null, null));
        assertThrows(ModelGatewayException.class, () -> names.decode("unknown"));
    }

    /** 创建仅用于名称映射的最小目录定义。 */
    private static ModelToolDefinition tool(String name) {
        return new ModelToolDefinition(name, "回显",
                Collections.<String, Object>singletonMap("type", "object"));
    }
}
