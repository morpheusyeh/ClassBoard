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
vm.runInNewContext(js,{location:{protocol:'https:'},document:{createElement:t=>new El(t),hidden:false,addEventListener(){}},window:{addEventListener(){}},Image:class extends El{constructor(){super('img')}},innerWidth:390,innerHeight:750,$:n=>elements[n],api:async(a,b)=>{assert.equal(b,'hdframe');reqs++;return 'F2|/9j/test'},setTimeout:f=>{cb=f},sceneControl:async v=>{last=Buffer.from(v)},Uint8Array,DataView,Math,Promise});
(async()=>{
 for(const k of ['textbox','photobox','audiobox'])assert.equal(elements[k].children[0].tag,'details');
 const v=elements.panel.firstChild,box=v.children[1];v.firstChild.click();
 assert(box.style.cssText.includes('rotate(90deg)'));box.ontoggle();await new Promise(setImmediate);
 let img=box.querySelector('img');assert(img.src.includes('/9j/'));img.onpointerdown({clientX:10,clientY:10});img.onpointermove({clientX:10,clientY:74});
 await new Promise(setImmediate);assert.equal(last[0],80);assert.equal(last.readInt16LE(1),1000);assert.equal(last.readInt16LE(3),0);
 box.open=false;box.ontoggle();assert(!img.src);cb();await new Promise(setImmediate);assert.equal(reqs,1);
 console.log('PASS web UI logic: 3 inline entries, portrait rotation, normalized drag, stop');})();
