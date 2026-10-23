'use strict';

const status = document.getElementById('status');
const count = document.getElementById('open-count');
let opened = 0;

document.getElementById('open-settings').addEventListener('click', () => {
    status.classList.remove('error');
    try {
        if (!window.XiaojiNative || typeof window.XiaojiNative.openSettings !== 'function') {
            throw new Error('JSBridge 不可用，请在 Xiaoji App 的本地首页打开。');
        }
        window.XiaojiNative.openSettings();
        count.textContent = String(++opened);
        status.textContent = '已发送打开设置请求，返回后可继续验证。';
    } catch (error) {
        status.classList.add('error');
        status.textContent = '打开设置失败：' + (error.message || String(error));
    }
});
