package io.patchbridge.agent.model.openai;

import io.patchbridge.agent.core.error.ModelGatewayException;
import io.patchbridge.agent.core.model.AgentMessage;
import io.patchbridge.agent.core.model.ContentBlock;
import io.patchbridge.agent.core.model.ModelRequest;
import io.patchbridge.agent.core.model.ModelToolDefinition;
import io.patchbridge.agent.core.model.ToolCallBlock;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * 单次 OpenAI 请求的工具名称映射，隔离供应商名称限制与框架的稳定工具身份。
 *
 * <p>合法名称原样编码；其余名称使用请求内唯一别名。历史调用与当前目录共用映射，
 * SSE 解码后立即还原完整名称，不把别名写入 Core 事件、会话或 Tool Registry。
 */
final class OpenAiToolNames {
    /** 框架名称到供应商名称的唯一映射。 */
    private final Map<String, String> outbound = new LinkedHashMap<String, String>();

    /** 供应商名称到框架名称的反向映射。 */
    private final Map<String, String> inbound = new LinkedHashMap<String, String>();

    /** 在分配别名前预留全部合法名称，避免与宿主自定义工具产生冲突。 */
    OpenAiToolNames(ModelRequest request) {
        Set<String> names = new LinkedHashSet<String>();
        for (ModelToolDefinition tool : request.getTools()) names.add(tool.getName());
        for (AgentMessage message : request.getMessages()) {
            for (ContentBlock block : message.getBlocks()) {
                if (block instanceof ToolCallBlock) names.add(((ToolCallBlock) block).getName());
            }
        }
        Set<String> reserved = new LinkedHashSet<String>();
        for (String name : names) {
            if (name.matches("[a-zA-Z0-9_-]{1,64}")) reserved.add(name);
        }
        int nextAlias = 0;
        for (String name : names) {
            String wireName = name;
            if (!reserved.contains(name)) {
                do {
                    wireName = "patchbridge_tool_" + nextAlias++;
                } while (reserved.contains(wireName));
                reserved.add(wireName);
            }
            outbound.put(name, wireName);
            inbound.put(wireName, name);
        }
    }

    /** 目录定义和历史调用必须使用同一别名，不能临时修改稳定名称。 */
    String encode(String name) {
        String value = outbound.get(name);
        if (value == null) throw new ModelGatewayException("工具名称不在本次请求映射中", false);
        return value;
    }

    /** 参数开始后工具身份已完整；无法还原的名称必须明确失败。 */
    String decode(String name) {
        String value = inbound.get(name);
        if (value == null) throw new ModelGatewayException("模型返回了未知工具名称", false);
        return value;
    }

    /** 使用别名时仍向模型说明完整名称，便于识别用户显式指定的框架工具。 */
    String describe(ModelToolDefinition tool) {
        return encode(tool.getName()).equals(tool.getName())
                ? tool.getDescription()
                : "工具完整名称：" + tool.getName() + "\n" + tool.getDescription();
    }
}
