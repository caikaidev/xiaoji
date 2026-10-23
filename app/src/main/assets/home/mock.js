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
for (const event of ['app.state', 'app.visibilityChanged', 'camera.stateChanged', 'voice.recognized']) {
    window.XiaojiBridge.on(event, data => {
        log.textContent = (event + ': ' + JSON.stringify(data) + '\n' + log.textContent).slice(0, 6000);
    });
}
window.XiaojiBridge.ready().then(result => show('双向 Bridge 已就绪，协议 v' + result.protocolVersion)).catch(error);
