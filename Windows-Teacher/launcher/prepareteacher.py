# 负载与标识文件必须从同一份教师端二进制生成，避免启动器误用上次构建的缓存。
from pathlib import Path
import hashlib
from asm import assemble
d=Path('payload');d.mkdir(exist_ok=True)
src=Path('../source')
for p in sorted(src.iterdir()):
 if p.suffix not in ['.cs','.dll','.ico']:continue
 data=p.read_bytes()
 if p.suffix=='.cs':
  s=data.decode('utf-8-sig')
  if p.name=='Teacher.cs':s=s.replace('return c.SelectedItem as Item ?? throw new Exception("请先读取并选择项目。");','var item=c.SelectedItem as Item;if(item==null)throw new Exception("请先读取并选择项目。");return item;')
  if p.name=='Media.cs':
   start=s.index('        try{',s.index('bool opened=false;Exception micFailure=null;'))
   s=s[:start]+'        System.Runtime.ExceptionServices.ExceptionDispatchInfo failure=null;\n'+s[start:]
   s=s.replace('}catch(OperationCanceledException){if(!stop.IsCancellationRequested)throw new IOException("教室连接超时。");}\n        finally{','}catch(OperationCanceledException){if(!stop.IsCancellationRequested)failure=System.Runtime.ExceptionServices.ExceptionDispatchInfo.Capture(new IOException("教室连接超时。"));}\n        catch(Exception ex){failure=System.Runtime.ExceptionServices.ExceptionDispatchInfo.Capture(ex);}\n        {')
   s=s.replace('        if(micFailure!=null)','        if(failure!=null)failure.Throw();\n        if(micFailure!=null)')
  data=s.encode('utf-8-sig')
 (d/p.name).write_bytes(data)
refs=['System','System.Core','System.Net.Http','System.Windows.Forms','System.Drawing','System.Security','System.IO.Compression']
args=['/nologo','/codepage:65001','/utf8output','/langversion:5','/target:winexe','/platform:anycpu','/optimize+','/win32icon:ClassBoard.ico','/out:ClassBoardTeacher.exe']+['/reference:'+k+'.dll' for k in refs]
for p in sorted(d.glob('*.dll')):args+=['/reference:'+p.name,'/resource:'+p.name+','+p.name]
font_dir=Path(__file__).resolve().parents[2]/'Windows-Receiver'/'source'/'fonts'
for name in ('ClassBoardSans-Regular.ttf','ClassBoardSans-Bold.ttf','OFL.txt'):
    font=font_dir/name
    if font.is_file():
        (d/name).write_bytes(font.read_bytes())
        args.append(f'/resource:{name},{name}')
args.extend(p.name for p in sorted(d.glob('*.cs')))
(d/'teacher.rsp').write_bytes(('\r\n'.join(args)+'\r\n').encode('ascii'))
a=['.section .rdata,"dr"','.balign 8','.globl files','files:'];data=[];sig=hashlib.sha256()
for i,p in enumerate(sorted(d.iterdir())):
 sig.update(p.name.encode()+p.read_bytes());a+=[f'.quad name{i},data{i},{p.stat().st_size}']
 data += [f'name{i}:', '.byte '+','.join(map(str,(p.name+'\x00').encode('utf-16le'))),f'data{i}:',f'.incbin "{p}"']
assemble('\n'.join(a+['.quad 0,0,0']+data)+'\n','payload.obj')
Path('tag.h').write_text('#define TAG L"\\\\'+sig.hexdigest()[:20]+'"\n')
