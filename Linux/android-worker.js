// 网页快捷入口复用教师工作台。涉及会话、消息和媒体的请求必须从当前网络获取。
'use strict';
// Keep commands, recordings and account data off the offline path.
self.addEventListener('install',event=>event.waitUntil(self.skipWaiting()));
self.addEventListener('activate',event=>event.waitUntil(self.clients.claim()));
self.addEventListener('fetch',event=>{
 const req=event.request,url=new URL(req.url);
 if(req.method!=='GET'||req.mode!=='navigate'||url.origin!==self.location.origin||
    !(url.pathname==='/android'||/^\/b\/[a-z0-9-]+\/?$/.test(url.pathname)))return;
 event.respondWith(fetch(req).catch(()=>new Response(
  '<!doctype html><html lang="zh-CN"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>课堂白板</title><main><h1>暂时无法连接学校服务器</h1><p>恢复网络后可重新进入教室。</p><a href="/android">重新连接</a></main></html>',
  {headers:{'Content-Type':'text/html; charset=utf-8','Cache-Control':'no-store'}})));
});
