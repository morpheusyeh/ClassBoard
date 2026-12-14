// 从实际网页截取轮询逻辑，用模拟时钟跨过旧服务器回退期，避免依赖真实等待。
// Exercise the actual web poller with a deterministic clock and two granted rooms.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const html = fs.readFileSync(require.resolve('../Linux/teacher.html'), 'utf8');
const start = html.indexOf('let inboxHeadsRetryAt=');
const end = html.indexOf('setInterval(pollInbox', start);
assert(start >= 0 && end > start);

async function check() {
  const events = [], reads = [], storage = new Map();
  let clock = 100, code = 200, heads = 0, latest = {a: 7,b: 0};
  const context = {
    owner:'teacher',token:'session',checkingInbox:false,
    rooms:[{id:'a'},{id:'b'}],document:{hidden:false},Date:{now:()=>clock},
    localStorage:{getItem:key=>storage.get(key) ?? null,setItem:(key,value)=>storage.set(key,value)},
    inboxDialog:{open:false,showModal(){}},inboxTitle:{},el:()=>({}),closeInboxReply(){},
    renderInboxPopup:(_,rows)=>events.push(...rows.map(r=>r.seq)),
    async timedPost(path,body) {
      assert.equal(path,'/account/inbox-heads');
      assert.equal(body,'');
      heads++;
      if(code!==200)throw Object.assign(Error(),{code});
      return Object.entries(latest).map(([id,n])=>id+'\t'+n+'\n').join('');
    },
    async fetchInbox({id}) {
      reads.push(id);
      return latest[id] ? [{seq:latest[id]}] : [];
    }
  };
  const poll = vm.runInNewContext(html.slice(start,end)+'\npollInbox',context);
  await poll();await poll();
  assert.equal(heads,2);
  assert.deepEqual(reads,[]);
  assert.deepEqual(events,[]);
  latest.b=8;
  code=503;
  await poll();
  assert.deepEqual(reads,[]);
  code=200;
  await poll();await poll();
  assert.deepEqual(reads,['b']);
  assert.deepEqual(events,[8]);
  latest.a=0;latest.b=6;
  await poll();
  assert.deepEqual(reads,['b']);
  latest.a=9;latest.b=10;
  await poll();
  assert.deepEqual(events,[8,9,10]);
  code=404;
  await poll();
  const count=heads;
  clock+=299999;
  latest.a=11;
  await poll();
  assert.equal(heads,count);
  assert.deepEqual(reads.slice(-4),['a','b','a','b']);
  assert.deepEqual(events,[8,9,10,11]);
  clock++;code=200;
  await poll();
  assert.equal(heads,count+1);
  assert.equal(reads.length,7);
  // 验证 /account/inbox-heads 返回新增授权教室时自动触发一次列表刷新且不重复刷新。
  let loads = 0;
  context.load = async () => { loads++; context.rooms.push({id:'c'}); };
  context.document.hidden = false;
  latest.c = 0;
  await poll();
  assert.equal(loads, 1);
  assert.deepEqual(context.rooms.map(r => r.id), ['a', 'b', 'c']);
  await poll();
  assert.equal(loads, 1);
  context.document.hidden=true;
  await poll();
  assert.equal(heads,count+3);
  console.log('PASS: idle, per-room changes, 503, clear/delete, legacy fallback, recovery and new-room auto-sync');
}
check().catch(error=>{console.error(error);process.exitCode=1;});

async function checkHistory() {
  const pages = html.slice(html.indexOf('async function historyPages('),html.indexOf('async function fetchInbox('));
  let calls = 0,legacy = false;
  const read = vm.runInNewContext(pages+'\nhistoryPages',{
    token:'active',endpoint:(_,action)=>action,
    async post(action,body,before){
      assert(++calls<20);
      const top = legacy || before===null ? 235 : before-1;
      return Array.from({length:Math.min(top,action==='inbox'?30:50)},(_,i)=>(top-i)+'\tdata\n').join('');
    }
  });
  for(const action of ['inbox','replyhistory']){
    calls=0;
    // 摘要只请求首页，历史读取仍可取回全部记录。
    const summary=await read({id:'a'},action,'',0,true);
    assert.equal(calls,1);
    assert.equal(summary.trim().split('\n').length,action==='inbox'?30:50);
    calls=0;
    const rows=(await read({id:'a'},action,'')).trim().split('\n');
    assert.equal(rows.length,235);
    assert.equal(new Set(rows).size,235);
  }
  calls=0;
  await read({id:'a'},'inbox','',190);
  assert.equal(calls,2);
  calls=0;legacy=true;
  assert.equal((await read({id:'a'},'inbox','')).trim().split('\n').length,30);
  assert.equal(calls,2);
  console.log('PASS: 235 rows, offline catch-up and legacy cursor fallback');
}
checkHistory().catch(error=>{console.error(error);process.exitCode=1;});

// 在不同等待点切换账号。旧刷新既不能继续发请求，也不能重建新账号的教室和模板列表。
async function checkStaleLoad(){
  const loadSource=html.slice(html.indexOf('async function load(){'),html.indexOf('async function run(fn)'));
  const optionsSource=html.slice(html.indexOf('async function options(type,id)'),html.indexOf('function bindShelf('));
  for(const pause of ['who','rooms','shelf','keys']){
    const calls=[],current=[{id:'new'}];
    const change=()=>{ctx.token='new';ctx.owner='new';ctx.rooms=current};
    const ctx=vm.createContext({
      token:'old',owner:'old',rooms:[],el:id=>{assert.equal(id,'rooms');return {}},
      post:async path=>{
        calls.push(path);
        if(path==='/account/'+pause)change();
        return 'old';
      },
      shelf:null,IDBKeyRange:{bound:()=>null},
      openShelf:async()=>{
        if(pause==='shelf')queueMicrotask(change);
        return {transaction:()=>({objectStore:()=>({getAllKeys:()=>{
          assert.equal(pause,'keys');
          const req={result:[]};
          queueMicrotask(()=>{change();req.onsuccess()});
          return req;
        }})})};
      }
    });
    await vm.runInContext(loadSource+optionsSource+';load()',ctx);
    assert.equal(ctx.owner,'new');
    assert.equal(ctx.rooms,current);
    assert.equal(calls.length,pause==='who'?1:2);
  }
  console.log('PASS: stale classroom refresh discarded at identity, rooms, shelf and keys');
}
checkStaleLoad().catch(error=>{console.error(error);process.exitCode=1;});
