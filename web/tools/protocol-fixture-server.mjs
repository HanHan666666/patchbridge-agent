/**
 * 协议矩阵的受控上游：只绑定本机，用真实 Demo 页面验证难以稳定触发的分片和故障。
 *
 * 本脚本不访问真实模型，不记录请求正文或凭据。Demo 必须使用独立数据库和
 * fixture-only 测试凭据；真实图片理解和重启续接仍由真实模型单独验收。
 * 启动：node web/tools/protocol-fixture-server.mjs 18081。
 * 标准输入支持 mode <场景>、status、stop；场景切换不进入产品 API。
 */
import { createServer } from 'node:http';
import { createInterface } from 'node:readline';

/** 显式传入监听端口，避免误占真实模型或业务服务的端口。 */
const port = Number(process.argv[2]);
if (!Number.isInteger(port) || port < 1024 || port > 65535) {
  throw new Error('必须传入 1024–65535 范围的本机测试端口');
}

/** 仅覆盖本轮明确验收的故障，不提供自动切换到成功响应的备用行为。 */
const modes = new Set(['interleave', 'http-error', 'stream-error', 'truncated', 'invalid-batch', 'slow']);
/** 初始场景为工具交错；stdin 可以在下一次请求前显式切换。 */
let mode = 'interleave';
/** 只记录请求计数、场景和终止类型，不保留模型内容或认证头。 */
let requests = 0;
/** 客户端在完整终态前关闭连接的次数，用于核对取消真的到达上游。 */
let aborted = 0;

/** 发送符合厂商格式的 SSE；框架仍须通过实际 Provider 转换为中立事件。 */
function event(response, anthropic, value) {
  response.write(`${anthropic ? `event: ${value.type}\n` : ''}data: ${JSON.stringify(value)}\n\n`);
}

/** 给出两种厂商协议都可以表达的正常文本回答。 */
function textReply(response, anthropic, text) {
  if (anthropic) {
    event(response, true, { type: 'content_block_start', index: 0, content_block: { type: 'text', text: '' } });
    event(response, true, { type: 'content_block_delta', index: 0, delta: { type: 'text_delta', text } });
    event(response, true, { type: 'content_block_stop', index: 0 });
    event(response, true, { type: 'message_delta', delta: { stop_reason: 'end_turn' }, usage: { output_tokens: 8 } });
    event(response, true, { type: 'message_stop' });
  } else {
    event(response, false, { choices: [{ delta: { content: text }, finish_reason: 'stop' }],
      usage: { prompt_tokens: 20, completion_tokens: 8, total_tokens: 28 } });
    response.write('data: [DONE]\n\n');
  }
  response.end();
}

/** 从真实请求目录选择 Demo 两个只读工具；直接使用请求中的合法 wire 名称。 */
function selectTools(body, anthropic) {
  const definitions = body.tools.map(tool => anthropic ? tool : tool.function);
  const get = definitions.find(tool => tool.description.includes('根据设备序列号'));
  const list = definitions.find(tool => tool.description.includes('按关键字模糊查询设备列表'));
  if (get == null || list == null) throw new Error('夹具要求 Demo 的 device_get 与 device_list 工具目录');
  return [get.name, list.name];
}

/** 参数交错；正常批次逆序关闭，非法批次先封闭合法工具以检验整批执行门。 */
function toolReply(response, anthropic, names, invalid) {
  const ids = ['matrix-get', 'matrix-list'];
  const prefixes = ['{"sn":"', '{"keyword":"'];
  const suffixes = ['100000000001"}', invalid ? '注塑"' : '注塑"}'];
  if (anthropic) {
    for (let index = 0; index < 2; index++) {
      event(response, true, { type: 'content_block_start', index,
        content_block: { type: 'tool_use', id: ids[index], name: names[index], input: {} } });
    }
    for (let index = 0; index < 2; index++) {
      event(response, true, { type: 'content_block_delta', index,
        delta: { type: 'input_json_delta', partial_json: prefixes[index] } });
    }
    for (const index of invalid ? [0, 1] : [1, 0]) {
      event(response, true, { type: 'content_block_delta', index,
        delta: { type: 'input_json_delta', partial_json: suffixes[index] } });
      event(response, true, { type: 'content_block_stop', index });
    }
    event(response, true, { type: 'message_delta', delta: { stop_reason: 'tool_use' }, usage: { output_tokens: 8 } });
    event(response, true, { type: 'message_stop' });
  } else {
    for (let index = 0; index < 2; index++) {
      event(response, false, { choices: [{ delta: { tool_calls: [{ index, id: ids[index],
        function: { name: names[index], arguments: prefixes[index] } }] } }] });
    }
    for (const index of [1, 0]) {
      event(response, false, { choices: [{ delta: { tool_calls: [{ index,
        function: { arguments: suffixes[index] } }] } }] });
    }
    event(response, false, { choices: [{ delta: {}, finish_reason: 'tool_calls' }],
      usage: { prompt_tokens: 20, completion_tokens: 8, total_tokens: 28 } });
    response.write('data: [DONE]\n\n');
  }
  response.end();
}

/** 模拟首个稳定内容块尚未封闭时断流或上游 SSE 错误，禁止把 EOF 当成功。 */
function incompleteReply(response, anthropic, streamError) {
  if (anthropic) {
    event(response, true, { type: 'content_block_start', index: 0,
      content_block: { type: 'thinking', thinking: '' } });
    event(response, true, { type: 'content_block_delta', index: 0,
      delta: { type: 'thinking_delta', thinking: '尚未封闭的思考' } });
    if (streamError) event(response, true, { type: 'error', error: { type: 'overloaded_error', message: 'fixture failure' } });
  } else {
    event(response, false, { choices: [{ delta: { reasoning_content: '尚未封闭的思考' } }] });
    if (streamError) event(response, false, { error: { type: 'server_error', message: 'fixture failure' } });
  }
  response.end();
}

/** 请求结束后再判断是否存在两条工具结果，不能用消息总数猜测工具循环阶段。 */
function isToolContinuation(body, anthropic) {
  const last = body.messages[body.messages.length - 1];
  const lastTwo = body.messages.slice(-2);
  return anthropic
    ? Array.isArray(last.content) && last.content.filter(block => block.type === 'tool_result').length === 2
    : lastTwo.length === 2 && lastTwo.every(message => message.role === 'tool');
}

/** 受控 HTTP 上游；任何夹具构造错误都明确失败，不转发或改成正常回答。 */
const server = createServer(async (request, response) => {
  try {
    if (request.method !== 'POST' || !['/openai/chat/completions', '/anthropic/v1/messages'].includes(request.url)) {
      response.writeHead(404).end();
      return;
    }
    const anthropic = request.url.startsWith('/anthropic/');
    const chunks = [];
    let bytes = 0;
    for await (const chunk of request) {
      bytes += chunk.length;
      if (bytes > 8 * 1024 * 1024) throw new Error('夹具请求超过 8 MiB');
      chunks.push(chunk);
    }
    const body = JSON.parse(Buffer.concat(chunks).toString('utf8'));
    const currentMode = mode;
    requests++;
    console.log(JSON.stringify({ request: requests, protocol: anthropic ? 'anthropic' : 'openai', mode: currentMode }));
    response.on('close', () => {
      if (!response.writableEnded) {
        aborted++;
        console.log(JSON.stringify({ aborted }));
      }
    });
    if (currentMode === 'http-error') {
      response.writeHead(503, { 'Content-Type': 'application/json' }).end(JSON.stringify({ error: { message: 'fixture unavailable' } }));
      return;
    }
    response.writeHead(200, { 'Content-Type': 'text/event-stream', 'Cache-Control': 'no-cache' });
    if (anthropic) event(response, true, { type: 'message_start', message: {
      role: 'assistant', content: [], usage: { input_tokens: 20, output_tokens: 0 } } });
    if (currentMode === 'truncated' || currentMode === 'stream-error') {
      incompleteReply(response, anthropic, currentMode === 'stream-error');
    } else if (currentMode === 'slow') {
      if (!anthropic) event(response, false, { choices: [{ delta: { content: '' } }] });
      const timer = setTimeout(() => textReply(response, anthropic, '延迟响应完成'), 30_000);
      response.on('close', () => clearTimeout(timer));
    } else if (isToolContinuation(body, anthropic)) {
      textReply(response, anthropic, '矩阵测试：已收到两个独立工具结果。');
    } else {
      toolReply(response, anthropic, selectTools(body, anthropic), currentMode === 'invalid-batch');
    }
  } catch (error) {
    console.error(JSON.stringify({ failure: 'fixture construction failed', type: error.name }));
    if (!response.headersSent) response.writeHead(500, { 'Content-Type': 'application/json' });
    response.end(JSON.stringify({ error: { message: 'fixture construction failed' } }));
  }
});

server.listen(port, '127.0.0.1', () => console.log(JSON.stringify({ listening: port, mode })));

/** 场景控制只接受已列出的模式，未知输入不会改变测试服务器状态。 */
const input = createInterface({ input: process.stdin });
input.on('line', line => {
  if (line.startsWith('mode ') && modes.has(line.slice(5))) {
    mode = line.slice(5);
    console.log(JSON.stringify({ mode }));
  } else if (line === 'status') {
    console.log(JSON.stringify({ mode, requests, aborted }));
  } else if (line === 'stop') {
    server.close();
    server.closeAllConnections();
    input.close();
  } else {
    console.error('未知夹具控制命令');
  }
});
