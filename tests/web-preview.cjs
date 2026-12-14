// 直接运行页面中的预览逻辑，兼顾新版帧复用和旧接口回退，避免测试与实际实现分叉。
const vm=require('vm'),fs=require('fs'),assert=require('assert');
const html=fs.readFileSync(require('node:path').join(__dirname,'../Linux/phone.html'),'utf8'),start=html.lastIndexOf("if(location.protocol==='https:')"),js=html.slice(start,html.indexOf('</script>',start));
class El{
 constructor(tag){this.tag=tag;this.children=[];this.style={};this.open=false;this.offsetWidth=400;this.clientWidth=640;this.clientHeight=360;this.naturalWidth=1920;this.naturalHeight=1080}
 append(...a){this.children.push(...a)}prepend(a){this.children.unshift(a)}get firstChild(){return this.children[0]}
 querySelector(tag){return this.children.find(n=>n.tag===tag)}removeAttribute(k){delete this[k]}
 setPointerCapture(){}hasPointerCapture(){return true}
 click(){if(this.onclick)this.onclick()}
}
const elements=Object.fromEntries(['textbox','photobox','audiobox','panel'].map(x=>[x,new El('div')]));
let last,reqs=0,cb;
vm.runInNewContext(js,{performance,location:{protocol:'https:'},document:{createElement:t=>new El(t),hidden:false,addEventListener(){}},window:{addEventListener(){}},Image:class extends El{constructor(){super('img')}},innerWidth:390,innerHeight:750,$:n=>elements[n],api:async(a,b)=>{assert.equal(b,'hdframe');reqs++;return 'F2|/9j/test'},setTimeout:f=>{cb=f},sceneControl:async v=>{last=Buffer.from(v)},Uint8Array,DataView,Math,Promise});
(async()=>{
 for(const k of ['textbox','photobox','audiobox'])assert.equal(elements[k].children[0].tag,'details');
 const v=elements.panel.firstChild,box=v.children[1];v.firstChild.click();
 assert(box.style.cssText.includes('rotate(90deg)'));box.ontoggle();await new Promise(setImmediate);
 let img=box.querySelector('img');assert(img.src.includes('/9j/'));img.onpointerdown({clientX:10,clientY:10});img.onpointermove({clientX:10,clientY:74});
 await new Promise(setImmediate);assert.equal(last[0],80);assert.equal(last.readInt16LE(1),1000);assert.equal(last.readInt16LE(3),0);
 box.open=false;box.ontoggle();assert(!img.src);cb();await new Promise(setImmediate);assert.equal(reqs,1);

 // Test hdframe2 binary JPEG + F3|same deduplication + URL revoke
 const els2=Object.fromEntries(['textbox','photobox','audiobox','panel'].map(x=>[x,new El('div')]));
 const rawReqs=[],revoked=[];let cb2,blobSeq=0;
 const replies=[Buffer.concat([Buffer.from('F3|a1b2c3d4|'),Buffer.from([0xff,0xd8,0xff,0xd9])]),Buffer.from('F3|same')];
 vm.runInNewContext(js,{performance,location:{protocol:'https:'},document:{createElement:t=>new El(t),hidden:false,addEventListener(){}},window:{addEventListener(){}},Image:class extends El{constructor(){super('img')}},innerWidth:390,innerHeight:750,$:n=>els2[n],
  api:async()=>{throw Error('should not fallback')},
  apiRaw:async(a,b)=>{rawReqs.push(b);return new Uint8Array(replies[rawReqs.length-1])},
  URL:{createObjectURL:()=>'blob:f'+(++blobSeq),revokeObjectURL:u=>revoked.push(u)},
  Blob,setTimeout:f=>{cb2=f},sceneControl:async()=>{},Uint8Array,DataView,Math,Promise});
 const v2=els2.panel.firstChild,box2=v2.children[1];v2.firstChild.click();box2.ontoggle();await new Promise(setImmediate);
 const img2=box2.querySelector('img');assert.equal(rawReqs[0],'hdframe2|00000000');assert.equal(img2.src,'blob:f1');
 cb2();await new Promise(setImmediate);assert.equal(rawReqs[1],'hdframe2|a1b2c3d4');assert.equal(img2.src,'blob:f1');assert.equal(blobSeq,1);
 box2.open=false;box2.ontoggle();assert(!img2.src);assert.deepEqual(revoked,['blob:f1']);
 console.log('PASS web UI logic: 3 inline entries, portrait rotation, normalized drag, hdframe2 + F3|same + fallback, stop');
})();

// 校验管理员磁盘告警边界，子 GiB 和比例阈值独立判断。
{
 const admin=require('node:fs').readFileSync(require.resolve('../Linux/admin.html'),'utf8');
 const warning=vm.runInNewContext(admin.slice(admin.indexOf('function diskWarning('),admin.indexOf('async function sampleRuntime('))+';diskWarning');
 const gib=1024**3;
 assert.equal(warning(gib,10*gib),'');
 assert(warning(gib-1,2*gib));
 assert(warning(2*gib,30*gib));
 assert(warning(-1,-1).includes('无法读取'));
}

// 模拟取帧耗时，覆盖正常、静止降频、操控和请求时间超过周期的情况。
{
 const page=fs.readFileSync(require.resolve('../Linux/teacher.html'),'utf8');
 const wait=vm.runInNewContext(page.slice(page.indexOf('function previewWait('),page.indexOf('async function openBoardModal('))+';previewWait');
 assert.equal(wait(false,0,100),550);
 assert.equal(wait(false,2,100),900);
 assert.equal(wait(false,4,100),1300);
 assert.equal(wait(true,4,100),80);
 assert.equal(wait(true,0,20),140);
 assert.equal(wait(true,0,1200),80);
}
