/* Xiaoji Bridge v1：无第三方依赖；所有业务调用走固定 JSON 消息入口。 */
(function (global) {
    'use strict';
    if (global.XiaojiBridge) return;
    const MAX_SIZE = 32768, MAX_PENDING = 32;
    const pending = new Map(), listeners = new Map(), handlers = new Map(), replies = new Map();
    let sessionId = null, sequence = 0, lastNative = 0, readyPromise = null;
    const failure = (code, message) => Object.assign(new Error(message), {code});
    function trace(stage, msg) {
        if (global.console && global.console.info) global.console.info('H5Bridge ' + JSON.stringify({
            stage: stage, id: msg.id, type: msg.type, method: msg.method,
            ok: msg.ok, code: msg.error && msg.error.code
        }));
    }
    global.addEventListener('error', function (event) {
        if (global.console) global.console.error('H5 script error: ' + event.message);
    });
    global.addEventListener('unhandledrejection', function (event) {
        if (global.console) global.console.error('H5 unhandled rejection: ' +
            (event.reason && (event.reason.code || event.reason.name) || 'unknown'));
    });
    function post(message) {
        trace('post', message);
        const raw = JSON.stringify(message);
        if (raw.length > MAX_SIZE) throw failure('PAYLOAD_TOO_LARGE', '消息超出长度限制');
        if (!global.XiaojiNative || typeof global.XiaojiNative.postMessage !== 'function') {
            throw failure('BRIDGE_UNAVAILABLE', '请在 Xiaoji App 的可信本地页面打开');
        }
        global.XiaojiNative.postMessage(raw);
    }
    function request(method, params, timeoutMs) {
        if (pending.size >= MAX_PENDING) return Promise.reject(failure('BUSY', '未完成请求过多'));
        if (typeof method !== 'string' || !params || typeof params !== 'object' || Array.isArray(params)) {
            return Promise.reject(failure('INVALID_PARAMS', 'method/params 无效'));
        }
        const id = 'h5:' + (++sequence);
        return new Promise((resolve, reject) => {
            const timer = global.setTimeout(() => {
                pending.delete(id);
                trace('timeout', {id: id, method: method});
                reject(failure('TIMEOUT', method + ' 回复超时；不自动重试有副作用的操作'));
            }, Math.max(100, Math.min(timeoutMs || 5000, 30000)));
            pending.set(id, {resolve, reject, timer, method});
            try { post({v: 1, type: 'request', sessionId, id, method, params}); }
            catch (error) { global.clearTimeout(timer); pending.delete(id); reject(error); }
        });
    }
    function ready() {
        if (!readyPromise) {
            readyPromise = request('bridge.ready', {}, 5000).catch(error => { readyPromise = null; throw error; });
        }
        return readyPromise;
    }
    function call(method, params = {}, options = {}) {
        return ready().then(() => request(method, params, options.timeoutMs));
    }
    function on(name, listener) {
        if (typeof listener !== 'function') throw new TypeError('listener 必须是函数');
        if (!listeners.has(name)) listeners.set(name, new Set());
        listeners.get(name).add(listener);
        return () => { const group = listeners.get(name); if (group) group.delete(listener); };
    }
    function handle(method, handler) {
        if (typeof method !== 'string' || typeof handler !== 'function') throw new TypeError('method/handler 无效');
        if (handlers.has(method)) throw failure('DUPLICATE_HANDLER', '方法已注册');
        handlers.set(method, handler);
        return () => handlers.delete(method);
    }
    // 会话拒绝可能来自新原生会话，不能先按旧 sessionId 丢弃。
    // 不采用回包中的新会话，下一次操作仍须完整握手；不重放业务请求。
    function invalidateSession(code) {
        sessionId = null; readyPromise = null; lastNative = 0;
        for (const p of pending.values()) {
            global.clearTimeout(p.timer);
            p.reject(failure(code, '页面会话已失效，请再次点击重试'));
        }
        pending.clear();
        for (const entry of replies.values()) global.clearTimeout(entry.timer);
        replies.clear();
    }
    function dispose() {
        sessionId = null; readyPromise = null;
        for (const p of pending.values()) { global.clearTimeout(p.timer); p.reject(failure('PAGE_UNLOADED', '页面已离开')); }
        for (const entry of replies.values()) global.clearTimeout(entry.timer);
        pending.clear(); replies.clear(); listeners.clear();
    }
    function receive(msg) {
        if (msg && msg.type !== 'event') trace('receive', msg);
        if (!msg || msg.v !== 1 || typeof msg.sessionId !== 'string') return;
        if (msg.type === 'response') {
            const p = pending.get(msg.id);
            if (!p || typeof msg.ok !== 'boolean') return;
            const handshake = p.method === 'bridge.ready';
            if (msg.ok && (!msg.result || typeof msg.result !== 'object')) return;
            if (!msg.ok && (!msg.error || typeof msg.error.code !== 'string')) return;
            if (!handshake && !msg.ok &&
                (msg.error.code === 'SESSION_EXPIRED' || msg.error.code === 'NOT_READY')) {
                trace('invalidate_session', msg);
                invalidateSession(msg.error.code);
                return;
            }
            if (!handshake && msg.sessionId !== sessionId) {
                trace('drop_stale_response', msg);
                return;
            }
            if (handshake && msg.ok) {
                if (msg.result.sessionId !== msg.sessionId || msg.result.protocolVersion !== 1) return;
                sessionId = msg.sessionId; lastNative = 0; replies.clear();
            }
            global.clearTimeout(p.timer); pending.delete(msg.id);
            if (msg.ok) p.resolve(msg.result);
            else p.reject(failure(msg.error.code, msg.error.message || '原生调用失败'));
            return;
        }
        if (!sessionId || msg.sessionId !== sessionId) return;
        if (msg.type === 'event') {
            for (const listener of listeners.get(msg.event) || []) {
                try { listener(msg.data); } catch (error) {
                    if (global.console) global.console.error('Xiaoji event listener failed', error);
                }
            }
            return;
        }
        if (msg.type !== 'request' || !/^native:[1-9][0-9]{0,14}$/.test(msg.id)) return;
        const fingerprint = JSON.stringify([msg.method, msg.params]);
        const previous = replies.get(msg.id);
        if (previous) { if (previous.fingerprint === fingerprint && previous.message) post(previous.message); return; }
        const number = Number(msg.id.split(':')[1]);
        const capturedSession = sessionId;
        const entry = {fingerprint, message: null};
        function finish(result, error) {
            if (capturedSession !== sessionId || entry.message) return;
            const message = {v: 1, type: 'response', sessionId, id: msg.id, ok: !error};
            if (error) message.error = {code: error.code || 'H5_ERROR', message: String(error.message || error)};
            else message.result = result && typeof result === 'object' ? result : {};
            if (JSON.stringify(message).length > MAX_SIZE) {
                message.ok = false; delete message.result;
                message.error = {code: 'PAYLOAD_TOO_LARGE', message: 'H5 回复超出长度限制'};
            }
            entry.message = message;
            try { post(message); } catch (_) { /* 原生由请求超时结束。 */ }
            while (replies.size > 64) {
                const done = [...replies].find(([, value]) => value.message);
                if (!done) break;
                replies.delete(done[0]);
            }
        }
        if (number <= lastNative) { finish(null, failure('STALE_REQUEST', '请求序号已过期')); return; }
        if ([...replies.values()].filter(value => !value.message).length >= MAX_PENDING) {
            finish(null, failure('BUSY', 'H5 未完成请求过多')); return;
        }
        lastNative = number; replies.set(msg.id, entry);
        const handler = handlers.get(msg.method);
        const timer = global.setTimeout(() => finish(null, failure('TIMEOUT', 'H5 处理超时')), 5000);
        entry.timer = timer;
        Promise.resolve().then(() => {
            if (!handler) throw failure('METHOD_NOT_FOUND', 'H5 未注册方法');
            return handler(msg.params);
        }).then(result => {
            global.clearTimeout(timer); finish(result);
        }, error => {
            global.clearTimeout(timer); finish(null, error);
        });
    }
    handle('bridge.ping', () => ({pong: true, side: 'h5'}));
    global.XiaojiBridge = Object.freeze({ready, call, on, handle, _receive: receive, dispose});
    global.addEventListener('pagehide', dispose);
})(window);

