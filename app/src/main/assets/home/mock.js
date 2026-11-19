'use strict';

const status = document.getElementById('status');
const log = document.getElementById('events');
let opened = 0;
function show(value) { status.textContent = typeof value === 'string' ? value : JSON.stringify(value); }
function error(value) { status.classList.add('error'); show(value.code + '：' + value.message); }
function action(id, method, params = {}) {
    document.getElementById(id).addEventListener('click', async () => {
        status.classList.remove('error');
        try {
            const result = await window.XiaojiBridge.call(method, params);
            show(result);
            if (method === 'settings.open') document.getElementById('open-count').textContent = String(++opened);
        } catch (value) { error(value); }
    });
}
action('open-settings', 'settings.open');
action('ping-h5', 'bridge.pingH5');
action('camera-state', 'camera.getState');
action('camera-close', 'camera.close');
for (const mode of ['overview', 'ch1', 'ch2', 'ch3', 'ch4']) action('camera-' + mode, 'camera.open', {mode});
for (const event of ['app.state', 'app.visibilityChanged', 'camera.stateChanged', 'voice.recognized', 'voice.state']) {
    window.XiaojiBridge.on(event, data => {
        log.textContent = (event + ': ' + JSON.stringify(data) + '\n' + log.textContent).slice(0, 6000);
    });
}
window.XiaojiBridge.on('voice.state', state => {
    document.getElementById('voice-state').textContent = !state.active ? '等待语音唤醒' :
        (state.error || state.answer || state.text || '正在听…');
});
action('voice-cancel', 'voice.cancel');
window.XiaojiBridge.ready().then(async result => {
    show('页面通信已连接 · 协议 v' + result.protocolVersion);
}).catch(error);

// 预览覆盖首页后也通过 H5 调用切换和关闭，便于没有 adb 的设备联调。
document.getElementById('camera-demo').addEventListener('click', async () => {
    const button = document.getElementById('camera-demo');
    button.disabled = true;
    status.classList.remove('error');
    try {
        await window.XiaojiBridge.call('camera.open', {mode: 'overview'});
        await new Promise(resolve => window.setTimeout(resolve, 2000));
        await window.XiaojiBridge.call('camera.open', {mode: 'ch2'});
        await new Promise(resolve => window.setTimeout(resolve, 2000));
        await window.XiaojiBridge.call('camera.close');
        show('已发送打开、切换、关闭请求；请核对事件日志和实际画面。');
    } catch (value) { error(value); }
    finally { button.disabled = false; }
});


// 诊断页观察原生常驻连接，不在 H5 中创建网络连接。
const downlinks = [];
let debugReady = false;
const debugButtons = ['ws-refresh'];
debugButtons.forEach(id => { document.getElementById(id).disabled = true; });
function renderConnection(state) {
    const summary = document.getElementById('ws-summary');
    summary.dataset.state = state.status;
    summary.textContent = state.description + ' · ' + state.deviceTokenStatus;
    const rows = [
        ['报文模式', state.packetMode], ['请求关联', state.requestCorrelation ? '已启用' : '未启用'], ['执行回执', state.commandAck ? '已启用' : '未启用'], ['WS 地址', state.url], ['设备 code', state.equipCode], ['版本', state.version],
        ['连接编号', state.connectionId], ['重试次数', state.retryAttempt],
        ['重试等待', state.retryDelayMillis + ' ms'], ['问题分类', state.problem],
        ['HTTP 状态', state.httpCode == null ? '—' : state.httpCode], ['真实收包数', state.receivedMessages],
        ['最近收包', state.lastMessageAtMillis ? new Date(state.lastMessageAtMillis).toLocaleTimeString() : '暂无']
    ];
    const details = document.getElementById('ws-details');
    details.textContent = '';
    rows.forEach(([label, value]) => {
        const dt = document.createElement('dt'), dd = document.createElement('dd');
        dt.textContent = label; dd.textContent = String(value);
        details.appendChild(dt); details.appendChild(dd);
    });
    (state.commandHistory || []).forEach(recordDownlink);
    document.getElementById('request-events').textContent = (state.requestHistory || []).slice().reverse().map(item =>
        item.requestId + ' · ' + item.stage + ' · ' + item.outcome).join('\n') || '暂无语音请求记录';
}
function receiptLine(data) {
    return new Date(data.atMillis).toLocaleTimeString() + ' [' + data.source + '] ' +
        (data.type || '未知类型') + ' / ' + (data.cmdType || '未知指令') +
        ' · ' + data.chars + ' 字符 · ' + data.outcome + (data.executed ? '（已执行）' : '（未执行）');
}
function recordDownlink(data) {
    const existing = downlinks.findIndex(item => item.id === data.id);
    if (existing >= 0) downlinks[existing].line = receiptLine(data);
    else downlinks.unshift({id: data.id, line: receiptLine(data)});
    downlinks.splice(60);
    document.getElementById('downlink-events').textContent = downlinks.map(item => item.line).join('\n');
}
async function debugCall(buttonId, outputId, method, params) {
    const button = document.getElementById(buttonId), output = document.getElementById(outputId);
    if (!debugReady) { output.textContent = '页面尚未就绪，请稍后重试'; return; }
    button.disabled = true; output.textContent = '正在处理…';
    try {
        const result = await window.XiaojiBridge.call(method, params, {timeoutMs: 30000});
        if (method === 'debug.getState') renderConnection(result);
        else output.textContent = JSON.stringify(result, null, 2);
    } catch (error) { output.textContent = (error.code || 'ERROR') + '：' + error.message; }
    finally { button.disabled = false; }
}
window.XiaojiBridge.on('debug.state', renderConnection);
window.XiaojiBridge.on('debug.downlink', recordDownlink);
document.getElementById('ws-refresh').addEventListener('click', () => debugCall('ws-refresh', 'ws-summary', 'debug.getState', {}));
document.getElementById('downlink-clear').addEventListener('click', () => {
    downlinks.length = 0; document.getElementById('downlink-events').textContent = '暂无下发消息';
});
window.XiaojiBridge.ready().then(async () => {
    const state = await window.XiaojiBridge.call('debug.getState');
    renderConnection(state); debugReady = true;
    debugButtons.forEach(id => { document.getElementById(id).disabled = false; });
}).catch(error => {
    document.getElementById('ws-summary').textContent = '诊断不可用：' + error.message + '；请在 App 内置页面中打开';
});

