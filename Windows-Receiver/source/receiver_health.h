// 手动检查即使遇到已安装或此前启动失败的包，也需要重新校验安装内容。
static int skip_release(const char *hash,int automatic){
    if(!automatic)return 0;
    W installedHash[1024];
    _snwprintf(installedHash,1024,L"%lsClassBoard-update.sha256",installDir);
    return blocked_release(hash)||same_file(installedHash,(const unsigned char *)hash,64);
}
/* 更新重启时按更新前的主窗口状态选择 --reconnect（恢复主窗）或 --autostart（保持托盘/隐藏锁定）。 */
// 新进程在主消息循环开始后创建就绪事件，进程退出时系统自动回收句柄。
static void announce_receiver_ready(void){
    W name[100];
    _snwprintf(name,100,L"Local\\ClassBoardReady-%u",GetCurrentProcessId());
    CreateEventW(0,1,1,name);
}
enum {BOOT_FAILED,BOOT_READY,BOOT_UNCERTAIN};
static int restart_main(int verify){
    if(updateRestoreWindow)AllowSetForegroundWindow((U)-1);
    UpdateShell launch={.size=sizeof launch,.mask=0x40|0x400,.verb=L"open",.file=mainExe,
        .parameters=updateRestoreWindow?L"--reconnect":L"--autostart",.directory=installDir,.show=1};
    if(!ShellExecuteExW(&launch))return BOOT_FAILED;
    if(!launch.process)return BOOT_UNCERTAIN;
    if(!verify){CloseHandle(launch.process);return BOOT_READY;}
    U pid=GetProcessId(launch.process);
    W name[100];_snwprintf(name,100,L"Local\\ClassBoardReady-%u",pid);
    int state=BOOT_UNCERTAIN,stable=0;
    // 最多等待约 20 秒。仅在确认进程已退出时回滚，超时不得替换仍在运行的程序。
    for(int i=0;i<200;i++){
        update_status(L"正在确认新版白板启动状态…");
        U wait=WaitForSingleObject(launch.process,100);
        if(wait==0){state=BOOT_FAILED;break;}
        if(wait!=258)break;
        if(!stable){
            H ready=OpenEventW(0x100000,0,name);
            if(!ready)continue;
            CloseHandle(ready);
        }
        if(++stable>=31){state=BOOT_READY;break;}
    }
    CloseHandle(launch.process);return state;
}
static const W *apply_update(H parent,H event,int *applied,const char *hash){
    int count=0;for(U i=0;i<PARTS;i++)count+=partsList[i].changed;
    if(!count){*applied=1;return L"当前白板程序和资源已是服务器发布的版本。";}
    update_status(L"正在安装，请稍候…");
    if(!SetEvent(event)||WaitForSingleObject(parent,15000)!=0){ResetEvent(event);return L"白板程序尚未退出，未替换任何文件。";}
    for(U i=0;i<PARTS;i++){
        UpdatePart *p=partsList+i;if(!p->changed)continue;
        if(p->exists&&!CopyFileW(p->dest,p->old,1))goto rollback;
        if(!MoveFileExW(p->fresh,p->dest,1|8))goto rollback;
        p->installed=1;
    }
    int boot=restart_main(1);
    if(boot==BOOT_READY){*applied=1;return L"更新完成，白板已启动并确认就绪。";}
    int recorded=record_release(L"ClassBoard-failed.sha256",hash);
    if(boot==BOOT_UNCERTAIN){
        keepBackup=1;
        return L"无法确认新版启动状态，已保留 ClassBoard-stage 备份。请核对运行情况后手动检查更新。";
    }
    if(!recorded)update_status(L"未能记录启动失败的版本，正在恢复原程序…");
rollback:
    for(int i=PARTS-1;i>=0;i--){UpdatePart *p=partsList+i;if(!p->installed)continue;
        if(!(p->exists?MoveFileExW(p->old,p->dest,1|8):DeleteFileW(p->dest)))keepBackup=1;
    }
    if(keepBackup)return L"恢复未完全成功，备份保留在安装目录的 ClassBoard-stage 文件夹中。";
    if(restart_main(0)==BOOT_FAILED)return L"已还原文件。请从安装目录重新打开 ClassBoard.exe。";
    return L"安装失败，已恢复先前文件并重新启动。请检查目录权限或被占用的文件。";
}
