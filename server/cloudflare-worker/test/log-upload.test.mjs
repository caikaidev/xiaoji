import { test } from 'node:test';
import assert from 'node:assert/strict';
import { Miniflare } from 'miniflare';
import { uploadLogs, nextLogQuota } from '../worker.mjs';
const token = 'a'.repeat(64);
function runtime(overrides = {}) {
  return new Miniflare({ modules: true, scriptPath: new URL('../worker.mjs', import.meta.url).pathname,
    compatibilityDate: '2026-08-01', r2Buckets: ['LOG_BUCKET'],
    durableObjects: { LOG_UPLOAD_GATE: { className: 'LogUploadGate', useSQLite: true } },
    bindings: { MODE: 'mock', ACCESS_TOKEN: 'ws_test_012345678901234567890123456', LOG_UPLOAD_ENABLED: 'true', LOG_UPLOAD_TOKEN: token, ...overrides } });
}
function upload(mf, headers = {}, body = new Uint8Array([80, 75, 3, 4, 0])) {
  return mf.dispatchFetch('https://test.example/logs/upload', { method: 'POST', body,
    headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/zip', 'Content-Length': String(body.byteLength), ...headers } });
}
test('上传入私有 R2、随机报告编号、禁止下载和无鉴权请求', async () => {
  const mf = runtime();
  try {
    assert.equal((await upload(mf, { Authorization: 'Bearer wrong' })).status, 401);
    assert.equal((await upload(mf, { Authorization: 'Bearer ws_test_012345678901234567890123456' })).status, 401);
    assert.equal((await upload(mf, { Origin: 'https://example.com' })).status, 401);
    assert.equal((await upload(mf, { 'Content-Type': 'text/plain' })).status, 415);
    const response = await upload(mf);
    assert.equal(response.status, 201);
    const { reportId } = await response.json();
    const bucket = await mf.getR2Bucket('LOG_BUCKET');
    const objects = (await bucket.list()).objects;
    assert.equal(objects.length, 1);
    assert.ok(objects[0].key.endsWith(`/${reportId}.zip`));
    assert.equal((await bucket.get(objects[0].key)).size, 5);
    assert.equal((await mf.dispatchFetch(`https://test.example/logs/${reportId}`)).status, 404);
    assert.equal((await mf.dispatchFetch('https://test.example/logs/upload')).status, 405);
    assert.equal((await mf.dispatchFetch('https://test.example/health')).status, 200);
  } finally { await mf.dispose(); }
});
test('错误签名和超过 20 MiB 都拒绝且不残留对象', async () => {
  const mf = runtime();
  try {
    assert.equal((await upload(mf, {}, new Uint8Array([1, 2, 3, 4, 5]))).status, 400);
    assert.equal((await uploadLogs(new Request('https://test.example/logs/upload', { method: 'POST', headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/zip', 'Content-Length': String(20 * 1024 * 1024 + 1) }, body: 'test' }), { LOG_UPLOAD_ENABLED: 'true', LOG_UPLOAD_TOKEN: token, LOG_UPLOAD_GATE: {}, LOG_BUCKET: {} })).status, 413);
    assert.equal((await (await mf.getR2Bucket('LOG_BUCKET')).list()).objects.length, 0);
  } finally { await mf.dispose(); }
});
test('全局分钟配额和日配额独立生效', async () => {
  const mf = runtime();
  try {
    for (let i = 0; i < 5; i++) assert.equal((await upload(mf)).status, 201);
    assert.equal((await upload(mf)).status, 429);
  } finally { await mf.dispose(); }
});
test('未启用时失败关闭，不影响 WS health', async () => {
  const mf = runtime({ LOG_UPLOAD_ENABLED: 'false' });
  try {
    assert.equal((await upload(mf)).status, 503);
    assert.equal((await mf.dispatchFetch('https://test.example/health')).status, 200);
  } finally { await mf.dispose(); }
});

test('日配额跨分钟仍保持，次日重置；分钟配额边界', () => {
  const now = 10 * 86400000 + 300000;
  assert.equal(nextLogQuota({ minute: -1, day: 10, m: 5, d: 100 }, now), null);
  assert.equal(nextLogQuota({ minute: Math.floor(now / 60000), day: 10, m: 5, d: 5 }, now), null);
  assert.equal(nextLogQuota({ minute: -1, day: 9, m: 5, d: 100 }, now).d, 1);
});
