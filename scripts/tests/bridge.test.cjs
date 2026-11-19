const test = require('node:test');
const assert = require('node:assert/strict');
const vm = require('node:vm');
const fs = require('node:fs');
const path = require('node:path');
const code = fs.readFileSync(path.join(__dirname, '../../app/src/main/assets/home/xiaoji-bridge.js'), 'utf8');
function fixture(transport = true) {
    const sent = [], timers = new Map(); let serial = 0;
    const w = {console, addEventListener(){}, setTimeout(fn){timers.set(++serial,fn);return serial;}, clearTimeout(id){timers.delete(id);}};
    if (transport) w.XiaojiNative = {postMessage(raw){sent.push(JSON.parse(raw));}};
    w.window=w;vm.createContext(w);vm.runInContext('Promise.prototype.finally = undefined;',w);vm.runInContext(code,w);
    const api=w.XiaojiBridge;
    function response(id, result = {}, options = {}) {
        api._receive({v:1,type:'response',sessionId:'session-a',id,ok:true,result,...options});
    }
    async function ready(){const p=api.ready();response(sent.at(-1).id,{sessionId:'session-a',protocolVersion:1});await p;}
    return {sent,timers,api,response,ready};
}
const flush=()=>new Promise(resolve=>setImmediate(resolve));
test('handshake and twenty calls preserve correlation',async()=>{
 const f=fixture();await f.ready();
 for(let i=0;i<20;i++){const p=f.api.call('settings.open');await flush();const id=f.sent.at(-1).id;f.response(id,{accepted:true});assert.equal((await p).accepted,true);}
 assert.equal(f.sent.length,21);assert.equal(f.timers.size,0);
});
test('missing transport and timeout report stable errors',async()=>{
 await assert.rejects(fixture(false).api.ready(),e=>e.code==='BRIDGE_UNAVAILABLE');
 const f=fixture();await f.ready();const p=f.api.call('slow');await flush();for(const fn of [...f.timers.values()])fn();
 await assert.rejects(p,e=>e.code==='TIMEOUT');
});
test('native error, stale session and duplicate response',async()=>{
 const f=fixture();await f.ready();let resolved=false;const p=f.api.call('test').then(()=>{resolved=true});await flush();const id=f.sent.at(-1).id;
 f.response(id,{}, {sessionId:'stale'});await flush();assert.equal(resolved,false);
 f.response(id);await p;f.response(id);assert.equal(f.timers.size,0);
 const q=f.api.call('unknown');await flush();f.response(f.sent.at(-1).id,null,{ok:false,error:{code:'METHOD_NOT_FOUND',message:'unknown'}});
 await assert.rejects(q,e=>e.code==='METHOD_NOT_FOUND');
});
test('events unsubscribe and never execute injected text',async()=>{
 const f=fixture();await f.ready();let received;
 const off=f.api.on('voice.recognized',data=>received=data.text);
 const text='\");globalThis.pwned=true;//\u2028';
 f.api._receive({v:1,type:'event',sessionId:'session-a',event:'voice.recognized',data:{text}});assert.equal(received,text);
 off();f.api._receive({v:1,type:'event',sessionId:'session-a',event:'voice.recognized',data:{text:'other'}});assert.equal(received,text);
});
test('native to H5 request, duplicate and unknown handler',async()=>{
 const f=fixture();await f.ready();let calls=0;f.api.handle('h5.test',()=>{calls++;return {value:'ok'}});
 const msg={v:1,type:'request',sessionId:'session-a',id:'native:1',method:'h5.test',params:{}};
 f.api._receive(msg);f.api._receive(msg);await flush();assert.equal(calls,1);assert.equal(f.sent.at(-1).result.value,'ok');
 f.api._receive(msg);assert.equal(calls,1);
 f.api._receive({...msg,id:'native:2',method:'missing'});await flush();assert.equal(f.sent.at(-1).error.code,'METHOD_NOT_FOUND');assert.equal(f.timers.size,0);
});
test('page unload rejects calls and drops late native handler result',async()=>{
 const f=fixture();await f.ready();const p=f.api.call('slow');await flush();let complete;
 f.api.handle('h5.slow',()=>new Promise(resolve=>complete=resolve));
 f.api._receive({v:1,type:'request',sessionId:'session-a',id:'native:1',method:'h5.slow',params:{}});await flush();
 f.api.dispose();await assert.rejects(p,e=>e.code==='PAGE_UNLOADED');const n=f.sent.length;
 complete({});await flush();assert.equal(f.sent.length,n);
});
test('oversize payload is rejected before transport',async()=>{
 const f=fixture();await f.ready();await assert.rejects(f.api.call('test',{text:'a'.repeat(40000)}),e=>e.code==='PAYLOAD_TOO_LARGE');assert.equal(f.sent.length,1);
});

test('mock observes voice state without requesting or executing decisions', async () => {
 const handlers = new Map(), calls = [], events = new Map(), nodes = new Map();
 const document = {createElement(){return {textContent:''};},getElementById(id) {
   if (!nodes.has(id)) nodes.set(id, {textContent:'', value:id === 'ws-template' ? 'tts' : '', dataset:{}, classList:{add(){},remove(){}}, addEventListener(){}, appendChild(){}});
   return nodes.get(id);
 }};
 const bridge = {
   handle(name, handler){handlers.set(name, handler);},
   on(name, handler){events.set(name, handler);},
   ready(){return Promise.resolve({protocolVersion:1});},
   call(method){calls.push(method);return Promise.resolve({});},
 };
 const source = fs.readFileSync(path.join(__dirname, '../../app/src/main/assets/home/mock.js'),'utf8');
 vm.runInNewContext(source, {document,window:{XiaojiBridge:bridge}});
 await flush();
 assert.equal(handlers.has('voice.handle'), false);
 events.get('voice.state')({active:true,answer:'你好，我在。'});
 assert.equal(nodes.get('voice-state').textContent, '你好，我在。');
 assert.deepEqual(calls, ['debug.getState']);
 events.get('debug.state')({status:'CONNECTED',description:'已连接',deviceTokenStatus:'已获取设备令牌',equipCode:'device',retryDelayMillis:0});
 assert.match(nodes.get('ws-summary').textContent, /已连接/);
 const receipt={id:1,atMillis:Date.now(),source:'真实 WS',type:'app',cmdType:'tts',chars:30,outcome:'待接入执行'};
 events.get('debug.downlink')(receipt);
 events.get('debug.downlink')(receipt);
 assert.equal(nodes.get('downlink-events').textContent.split('\n').length, 1);
 assert.match(nodes.get('downlink-events').textContent, /真实 WS.*未执行/);
 events.get('debug.downlink')({...receipt, executed:true, outcome:'播放完成'});
 assert.equal(nodes.get('downlink-events').textContent.split('\n').length, 1);
 assert.match(nodes.get('downlink-events').textContent, /播放完成.*已执行/);
 assert.deepEqual(calls, ['debug.getState']);
});


test('session rejection from new native session fails promptly and next click handshakes', async () => {
 for (const code of ['SESSION_EXPIRED', 'NOT_READY']) {
  const f=fixture();await f.ready();
  const first=f.api.call('settings.open');const second=f.api.call('camera.open');
  const rejectedFirst=assert.rejects(first,e=>e.code===code);
  const rejectedSecond=assert.rejects(second,e=>e.code===code);
  await flush();
  const oldId=f.sent.at(-2).id;
  f.response(oldId,null,{sessionId:'session-b',ok:false,error:{code,message:'重新握手'}});
  await Promise.all([rejectedFirst,rejectedSecond]);
  assert.equal(f.timers.size,0);
  assert.equal(f.sent.length,3); // 不自动重放业务调用。
  const next=f.api.call('settings.open');await flush();
  assert.equal(f.sent.at(-1).method,'bridge.ready');
  f.response(f.sent.at(-1).id,{sessionId:'session-b',protocolVersion:1},{sessionId:'session-b'});
  await flush();
  assert.equal(f.sent.at(-1).method,'settings.open');
  assert.equal(f.sent.at(-1).sessionId,'session-b');
  f.response(f.sent.at(-1).id,{accepted:true},{sessionId:'session-b'});
  assert.equal((await next).accepted,true);
  assert.equal(f.timers.size,0);
 }
});

test('unmatched session error cannot invalidate an established session', async () => {
 const f=fixture();await f.ready();
 f.response('h5:999',null,{sessionId:'other',ok:false,error:{code:'SESSION_EXPIRED'}});
 const p=f.api.call('settings.open');await flush();
 assert.equal(f.sent.at(-1).method,'settings.open');
 f.response(f.sent.at(-1).id,{accepted:true});await p;
});
