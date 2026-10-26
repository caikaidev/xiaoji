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
    show('双向 Bridge 已就绪，语音由服务器处理，协议 v' + result.protocolVersion);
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
