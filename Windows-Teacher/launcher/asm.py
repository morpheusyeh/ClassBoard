# 打包阶段借助 LLVM 生成启动器链接所需的目标文件，目标架构需要与最终启动器一致。
import sys,re,ctypes as c
from pathlib import Path
lib=c.CDLL('libLLVM.so.19.1')
P=c.c_void_p;S=c.c_char_p;I=c.c_int
def call(n,r,args,*v):
 f=getattr(lib,n);f.restype=r;f.argtypes=args;return f(*v)
def assemble(s,out):
 for t in ('TargetInfo','Target','TargetMC','AsmParser','AsmPrinter'):call('LLVMInitializeX86'+t,None,[])
 triple=b'x86_64-pc-windows-msvc';target=P();err=S()
 assert not call('LLVMGetTargetFromTriple',I,[S,c.POINTER(P),c.POINTER(S)],triple,c.byref(target),c.byref(err))
 machine=call('LLVMCreateTargetMachine',P,[P,S,S,S,I,I,I],target,triple,b'x86-64',b'',2,0,0)
 m=call('LLVMModuleCreateWithName',P,[S],b'win');call('LLVMSetTarget',None,[P,S],m,triple)
 s=s.encode();call('LLVMSetModuleInlineAsm2',None,[P,S,c.c_size_t],m,s,len(s))
 assert not call('LLVMTargetMachineEmitToFile',I,[P,P,S,I,c.POINTER(S)],machine,m,out.encode(),1,c.byref(err)),err.value
def translate(s):
 res=[];bss=[]
 for l in s.splitlines():
  d=l.strip()
  if re.match(r'\.(type|size|file|ident|local)\b',d):continue
  if d.startswith('.section'):
   if '.rodata' in d:l='.section .rdata,"dr"'
   elif '.note' in d:continue
   elif '.data.rel' in d:l='.data'
   else:raise ValueError(l)
  if d.startswith('.comm'):
   name,n,align=d.split()[1].split(',');bss.extend(['.balign '+align,name+':','.zero '+n]);continue
  res.append(l.replace('.value\t','.short\t').replace('@PLT',''))
 return '\n'.join(res+['.bss']+bss)+'\n'
if __name__=='__main__':assemble(translate(Path(sys.argv[1]).read_text()),sys.argv[2])
