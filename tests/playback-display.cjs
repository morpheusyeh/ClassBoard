// 两个页面共用边界用例。分别覆盖磁盘页长 20 和显示批次 30 的前后相邻值。
// Run both shipped playback panels against 20-row H2 archive blocks.
const fs=require('node:fs'),vm=require('node:vm'),assert=require('node:assert/strict');
async function check(file,total){
 const html=fs.readFileSync(file,'utf8');
 const start=html.indexOf('let readingReceipts='),end=html.indexOf('setInterval(',start);
 assert(start>=0&&end>start);
 const nodes={}, $=id=>nodes[id]??={open:true,replaceChildren(...items){this.items=items}};
 const context={key:'session',cloudMode:true,$,
  document:{createElement:()=>({append(title){this.title=title.textContent}})},
  playbackRecord:row=>({title:row,details:[]}),
  async api(action,body){
   const top=body?Number(body.split('|')[1]):total;
   const count=top===total?(top%20||Math.min(top,20)):20;
   return 'H2|0\n'+Array.from({length:count},(_,i)=>(top-i)+'|test\n').join('');
  }};
 vm.runInNewContext(html.slice(start,end),context);
 function verify(n){
  const rows=$('receiptList').items;
  assert.equal(rows.length,n);
  rows.forEach((r,i)=>assert.equal(r.title,(total-i)+'|test'));
  assert.equal($('olderLogs').hidden,n===total);
  assert.equal($('foldLogs').hidden,n<=30);
 }
 await context.readReceipts();verify(Math.min(30,total));
 for(let n=30;n<total;n+=30){await context.readReceipts(true);verify(Math.min(total,n+30))}
 $('foldLogs').onclick();verify(Math.min(total,30));
 if(total>30){await context.readReceipts(true);verify(Math.min(total,60))}
 await $('refreshReceipts').onclick();verify(Math.min(30,total));
}
(async()=>{
 for(const file of ['Linux/phone.html','Windows-Receiver/source/phone.html'])
  for(const total of [0,1,20,21,29,30,31,59,60,61,77,207])await check(file,total);
 console.log('PASS: both playback panels, 30-row batches, order, end, collapse, re-expand and refresh');
})().catch(error=>{console.error(error);process.exitCode=1});
