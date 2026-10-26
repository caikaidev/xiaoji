import { test } from 'node:test';
import assert from 'node:assert/strict';
import { Miniflare } from 'miniflare';
import { parseRequest, validateResult, mockResult, openAIConfig, openAIResult, attachSession } from '../worker.mjs';
const token = 'test_token_012345678901234567890123456';
const request = (text = '打开视频二', requestId = 'request-1') => JSON.stringify({ version: 1, type: 'voice.request', requestId, timestamp: Date.now(), payload: { text, inputType: 'text', source: 'iflytek.iat', locale: 'zh-CN' } });
const nextMessage = ws => new Promise((resolve, reject) => {
  const timer = setTimeout(() => reject(Error('未收到响应')), 2000);
  ws.addEventListener('message', event => { clearTimeout(timer); resolve(JSON.parse(event.data)); }, { once: true });
});

test('真实 Worker 运行时：鉴权、升级、Mock 动作和请求关联', async () => {
  const mf = new Miniflare({ modules: true, scriptPath: new URL('../worker.mjs', import.meta.url).pathname, compatibilityDate: '2026-08-01', bindings: { MODE: 'mock', ACCESS_TOKEN: token } });
  try {
    assert.equal((await mf.dispatchFetch('http://localhost/health')).status, 200);
    assert.equal((await mf.dispatchFetch('http://localhost/ws')).status, 426);
    assert.equal((await mf.dispatchFetch('http://localhost/ws?token=wrong', { headers: { Upgrade: 'websocket' } })).status, 401);
    assert.equal((await mf.dispatchFetch(`http://localhost/ws?token=${token}`, { headers: { Upgrade: 'websocket', Origin: 'https://evil.example' } })).status, 401);
    const response = await mf.dispatchFetch(`http://localhost/ws?token=${token}`, { headers: { Upgrade: 'websocket' } });
    assert.equal(response.status, 101);
    const ws = response.webSocket; ws.accept();
    const pending = nextMessage(ws); ws.send(request());
    const message = await pending;
    assert.equal(message.type, 'voice.response');
    assert.equal(message.requestId, 'request-1');
    assert.equal(message.result.action, 'camera.open');
    assert.equal(message.result.mode, 'ch2');
    const second = nextMessage(ws); ws.send(request('你好', 'request-2'));
    assert.equal((await second).result.action, 'reply');
    ws.close(1000);
  } finally { await mf.dispose(); }
});

test('缺少令牌时禁止建立连接', async () => {
  const mf = new Miniflare({ modules: true, scriptPath: new URL('../worker.mjs', import.meta.url).pathname, compatibilityDate: '2026-08-01' });
  try { assert.equal((await mf.dispatchFetch('http://localhost/ws', { headers: { Upgrade: 'websocket' } })).status, 503); }
  finally { await mf.dispose(); }
});

test('请求验证拒绝畸形、二进制、超长和旧协议', () => {
  assert.equal(parseRequest(request()).payload.text, '打开视频二');
  for (const input of ['{', new Uint8Array(2), request(''), request('x'.repeat(4001)), request().replace('"version":1', '"version":2'), request().replace('iflytek.iat', 'unknown')]) assert.throws(() => parseRequest(input));
});

test('所有支持动作通过白名单；危险结果失败关闭', () => {
  for (const text of ['打开全景', '打开视频一', '打开视频4', '关闭视频', '打开微信', '打开天气', '打电话给张三', '打电话给13800138000', '你好']) assert.ok(validateResult(mockResult(text)));
  assert.equal(mockResult('打开左摄像头').action, 'reply');
  for (const result of [{ action: 'shell' }, { action: 'launch_app', target: 'evil.package' }, { action: 'open_web', target: 'https://evil.example' }, { action: 'camera.open', mode: 'left' }, { action: 'call', number: '*123#' }, { action: 'call', number: '12' }, { action: 'reply', say: 'x'.repeat(1001) }]) assert.throws(() => validateResult(result));
});

test('OpenAI 适配：密钥只在 Header，输出校验且保留上游取消信号', async () => {
  const controller = new AbortController();
  const result = await openAIResult('你好', { OPENAI_API_KEY: 'secret', OPENAI_MODEL: 'test-model' }, controller, async (url, init) => {
    assert.equal(url, 'https://api.openai.com/v1/chat/completions');
    assert.equal(init.headers.Authorization, 'Bearer secret');
    assert.equal(init.signal, controller.signal);
    assert.equal(JSON.parse(init.body).messages[1].content, '你好');
    return Response.json({ choices: [{ finish_reason: 'stop', message: { content: '{"action":"reply","say":"你好"}' } }] });
  });
  assert.deepEqual(result, { action: 'reply', say: '你好' });
});

test('上游 HTTP 错误、截断、非法输出、过大响应均拒绝', async () => {
  for (const response of [new Response('secret upstream error', { status: 403 }), Response.json({ choices: [{ finish_reason: 'length' }] }), Response.json({ choices: [{ finish_reason: 'stop', message: { content: '{"action":"execute"}' } }] }), new Response('x'.repeat(65537))]) {
    await assert.rejects(openAIResult('你好', { OPENAI_API_KEY: 'secret', OPENAI_MODEL: 'test' }, new AbortController(), async () => response));
  }
});

class Socket extends EventTarget {
  sent = []; closedCode;
  send(data) { this.sent.push(JSON.parse(data)); }
  close(code) { this.closedCode = code; this.dispatchEvent(new Event('close')); }
  message(data) { this.dispatchEvent(new MessageEvent('message', { data })); }
}
const tick = () => new Promise(resolve => setImmediate(resolve));

test('处理中重复 ID 不重入，忙时响应，断线取消并抑制迟到回包', async () => {
  const socket = new Socket(); let calls = 0, signal, finish;
  attachSession(socket, { MODE: 'openai' }, async (text, env, controller) => { calls++; signal = controller.signal; return new Promise(resolve => { finish = resolve; }); });
  socket.message(request()); socket.message(request()); socket.message(request('你好', 'second'));
  assert.equal(calls, 1);
  assert.equal(socket.sent[0].error.code, 'BUSY');
  socket.close(1000); assert.equal(signal.aborted, true);
  finish({ action: 'reply', say: '迟到回复' }); await tick();
  assert.equal(socket.sent.length, 1);
});

test('完成后的重复请求不重放，限流关闭连接', async () => {
  const socket = new Socket(); attachSession(socket, { MODE: 'mock' });
  socket.message(request()); socket.message(request());
  assert.equal(socket.sent.length, 1);
  for (let i = 0; i < 20; i++) socket.message(request('你好', `id-${i}`));
  assert.equal(socket.closedCode, 1008);
});

test('超时产生错误响应，不泄露上游正文', async () => {
  const socket = new Socket(); attachSession(socket, { MODE: 'openai' }, async (text, env, controller) => { controller.abort(); throw Error('secret'); });
  socket.message(request()); await tick();
  assert.equal(socket.sent[0].error.code, 'TIMEOUT');
  assert.ok(!JSON.stringify(socket.sent).includes('secret'));
  socket.close(1000);
});

test('真实 9 秒截止时间触发 AbortController', async t => {
  t.mock.timers.enable({ apis: ['setTimeout'] });
  const controller = new AbortController();
  const pending = openAIResult('你好', { OPENAI_API_KEY: 'secret', OPENAI_MODEL: 'test' }, controller,
    async (url, init) => new Promise((resolve, reject) => init.signal.addEventListener('abort', () => reject(Error('aborted')), { once: true })));
  const rejected = assert.rejects(pending);
  t.mock.timers.tick(8999); assert.equal(controller.signal.aborted, false);
  t.mock.timers.tick(1); await rejected; assert.equal(controller.signal.aborted, true);
});

test('自定义 baseUrl 保留路径、规范尾斜杠、允许带路径的模型名称', async () => {
  const env = { OPENAI_API_KEY: 'secret', OPENAI_MODEL: 'vendor/model', OPENAI_BASE_URL: 'https://gateway.example/proxy/v1///', OPENAI_JSON_MODE: 'false' };
  assert.equal(openAIConfig(env).endpoint, 'https://gateway.example/proxy/v1/chat/completions');
  await openAIResult('你好', env, new AbortController(), async (url, init) => {
    assert.equal(url, 'https://gateway.example/proxy/v1/chat/completions');
    assert.equal(init.redirect, 'error');
    const body = JSON.parse(init.body);
    assert.equal(body.model, 'vendor/model'); assert.equal(body.stream, false);
    assert.equal(body.response_format, undefined);
    assert.equal(body.messages[0].role, 'system');
    return Response.json({ choices: [{ finish_reason: 'stop', message: { content: '{"action":"reply","say":"你好"}' } }] });
  });
});

test('配置拒绝不安全 URL、完整接口地址、缺失模型/Key 和错误开关', () => {
  const env = { OPENAI_API_KEY: 'secret', OPENAI_MODEL: 'model' };
  assert.equal(openAIConfig(env).jsonMode, true);
  for (const url of ['', 'http://gateway.example/v1', 'https://user:pass@gateway.example/v1', 'https://gateway.example/v1?key=secret', 'https://gateway.example/v1#fragment', 'https://gateway.example/v1/chat/completions/']) assert.throws(() => openAIConfig({ ...env, OPENAI_BASE_URL: url }));
  for (const override of [{ OPENAI_MODEL: '' }, { OPENAI_API_KEY: '' }, { OPENAI_API_KEY: 'secret\n' }, { OPENAI_JSON_MODE: 'yes' }]) assert.throws(() => openAIConfig({ ...env, ...override }));
});

test('拒答、工具调用和空内容不得变成客户端动作', async () => {
  for (const message of [{ content: null }, { content: '{"action":"reply","say":"你好"}', refusal: 'refused' }, { content: '{"action":"reply","say":"你好"}', tool_calls: [{}] }]) {
    await assert.rejects(openAIResult('你好', { OPENAI_API_KEY: 'secret', OPENAI_MODEL: 'model' }, new AbortController(), async () => Response.json({ choices: [{ finish_reason: 'stop', message }] })));
  }
});
