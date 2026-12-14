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
    # 手机网页编辑页也有独立预览实现，两处都使用真实解码器和 DOM。
    mobile = (Path(__file__).resolve().parents[1]/'Linux/phone.html').read_text()
    panel = mobile[mobile.index(' function screenPanel('):mobile.index(" for(const id of ['textbox','photobox','audiobox'])screenPanel")]
    page.evaluate('''async () => {
        let closeCurrent=()=>{}, step=0;
        const root=document.createElement('div');
        document.body.append(root);
        async function apiRaw(action, request){
            const tile=step++>0;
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
        await new Promise(resolve=>setTimeout(resolve,1600));
        const ctx=root.querySelector('canvas').getContext('2d');
        if(ctx.getImageData(32,64,1,1).data[2]<240||ctx.getImageData(20,20,1,1).data[0]<240)throw Error('mobile patch');
        closeCurrent();
    }''')
    browser.close()
print('PASS: Chromium JPEG full frame, D1 compositing, stale frame rejection and bounds')
