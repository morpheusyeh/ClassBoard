"""用无外部网络的 Chromium 画布校验网页真实 JPEG 合成和换班失效。"""
from pathlib import Path
import shutil
from playwright.sync_api import sync_playwright

html = (Path(__file__).resolve().parents[1]/'Linux/teacher.html').read_text()
paint = html[html.index('async function paintBoard'):html.index('async function openBoardModal')]
with sync_playwright() as driver:
    browser = driver.chromium.launch(executable_path=shutil.which('chromium'), headless=True)
    page = browser.new_page()
    page.set_content('<canvas id="boardImg"></canvas>')
    page.evaluate('''async () => {
        const el=id=>document.getElementById(id);
        let boardSeq=1;
        '''+paint+'''
        async function jpeg(color,size){
            const canvas=document.createElement("canvas");
            canvas.width=canvas.height=size;
            const g=canvas.getContext("2d");
            g.fillStyle=color;
            g.fillRect(0,0,size,size);
            const blob=await new Promise(resolve=>canvas.toBlob(resolve,'image/jpeg'));
            return new Uint8Array(await blob.arrayBuffer());
        }
        const full=await jpeg('red',256), small=await jpeg('blue',64);
        const patch=new Uint8Array([68,49,64,0,128,0,0,1,0,1,...small]);
        await paintBoard(full,1);
        await paintBoard(patch,1);
        const g=el('boardImg').getContext('2d');
        if(g.getImageData(65,129,1,1).data[2]<240||g.getImageData(63,129,1,1).data[0]<240)throw Error('patch placement');
        boardSeq++;
        if(await paintBoard(full,1))throw Error('stale frame');
        patch[6]=1;
        let rejected=false;
        try{await paintBoard(patch,2)}catch{rejected=true}
        if(!rejected)throw Error('canvas bounds');
    }''')
    # 教师页网络恢复后重新请求整帧，收到拒绝后立即停止，不能继续轮询。
    modal = html[html.index('async function openBoardModal('):html.index('let boardPhotoSocket=')]
    page.evaluate('''async () => {
        let boardRoom, boardRotated, boardSeq=0, boardCtrl=true,boardWake;
        const nodes={},el=id=>nodes[id]??={},layoutBoardModal=()=>{},closeBoardModal=()=>{},stopPhotoSocket=()=>{};
        const endpoint=()=>'',previewWait=()=>1,paintBoard=async()=>true;
        const requests=[];
        async function timedPost(path,body){
            requests.push(body);
            if(requests.length===1)return new TextEncoder().encode('F3|1234abcd|image');
            if(requests.length===2)throw new TypeError('offline');
            if(requests.length>3)throw Error('请更新');
            throw Object.assign(Error('denied'),{code:403});
        }
        '''+modal+'''
        await openBoardModal({id:'1',name:'test'});
        if(requests.join()!=='hdframe4|00000000,hdframe4|1234abcd,hdframe4|00000000')throw Error(requests);
    }''')
    # 手机网页编辑页也有独立预览实现，两处都使用真实解码器和 DOM。
    mobile = (Path(__file__).resolve().parents[1]/'Linux/phone.html').read_text()
    panel = mobile[mobile.index(' function screenPanel('):mobile.index(" for(const id of ['textbox','photobox','audiobox'])screenPanel")]
    page.evaluate('''async () => {
        let closeCurrent=()=>{}, step=0, disconnected=false;
        const root=document.createElement('div');
        document.body.append(root);
        async function apiRaw(action, request){
            // 第一帧后模拟断网，恢复时必须先要整帧，再接收局部帧。
            if(step===1&&!disconnected){disconnected=true;throw new TypeError('offline')}
            if(step===1&&request!=='hdframe4|00000000')throw Error('stale base');
            const tile=step++>1;
            if(!request.startsWith('hdframe4|'))throw Error(request);
            const canvas=document.createElement('canvas');
            canvas.width=canvas.height=tile?32:128;
            const ctx=canvas.getContext('2d');
            ctx.fillStyle=tile?'blue':'red';
            ctx.fillRect(0,0,canvas.width,canvas.height);
            const jpeg=await new Promise(resolve=>canvas.toBlob(resolve,'image/jpeg'));
            return new Uint8Array([...new TextEncoder().encode('F3|1234abcd|'),
               ...(tile?[68,49,32,0,64,0,128,0,128,0]:[]),...new Uint8Array(await jpeg.arrayBuffer())]);
        }
        '''+panel+'''
        screenPanel(root,true);
        root.querySelector('details').open=true;
        for(let i=0;step<3&&i<40;i++)await new Promise(resolve=>setTimeout(resolve,100));
        if(step<3||!disconnected)throw Error('no recovery');
        await new Promise(resolve=>setTimeout(resolve,100));
        const ctx=root.querySelector('canvas').getContext('2d');
        if(ctx.getImageData(32,64,1,1).data[2]<240||ctx.getImageData(20,20,1,1).data[0]<240)throw Error('mobile patch');
        closeCurrent();
    }''')
    browser.close()
print('PASS: Chromium JPEG full frame, D1 compositing, stale frame rejection and bounds')
