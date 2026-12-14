"""编译实际托盘动作，用模拟窗口和存储检查隐藏、取消验证、恢复及退出的边界。"""
from pathlib import Path
import subprocess
import tempfile

src=Path(__file__).resolve().parents[1]/'Windows-Receiver/source'
tray=(src/'tray.h').read_text()
assert 'choice==3)hide_tray_icon()' in tray
assert 'choice==2)management(EXIT_RECEIVER)' in tray
assert 'choice==1)management(RESTORE_WINDOW)' in tray
code=(src/'traylock.h').read_text()
fixture=r'''
#include <assert.h>
#include <wchar.h>
typedef int IP;
typedef unsigned U;
typedef wchar_t W;
static int trayHidden,lockWindow,lockRecord,dialogs,approved,save,deleted,restored,exited,removed;
#define write_atomic(...) save
#define Shell_NotifyIconW(action,icon) (removed+=(action)==2)
#define ShowWindow(...) ((void)0)
#define focus_lock_dialog(...) ((void)0)
#define MessageBoxW(...) ((void)0)
#define DialogBoxIndirectParamW(...) (++dialogs,approved)
#define DestroyWindow(...) (++exited)
#define task_path(...) ((void)0)
#define DeleteFileW(...) (++deleted)
#define tray_restore() (++restored)
'''
fixture+=code[code.index('enum { SET_PASSWORD'):code.index('static void load_management')]
fixture+=code[code.index('static void hide_tray_icon'):]
fixture+='''
int main(void){
    for(int mode=0;mode<3;mode++){
        hasPassword=mode!=0;
        save=mode!=1;
        approved=dialogs=removed=restored=deleted=0;
        hide_tray_icon();
        assert(!dialogs&&removed==1&&classroomLocked&&trayHidden);
        assert(hiddenSaved==(mode==2));
        management(RESTORE_WINDOW);
        assert(dialogs==1&&!restored&&classroomLocked&&!deleted);
        approved=1;
        management(RESTORE_WINDOW);
        assert(dialogs==2&&restored==1&&!classroomLocked&&deleted==(mode==2));
    }
    approved=0;
    management(EXIT_RECEIVER);
    assert(dialogs==3&&!exited);
    approved=1;
    management(EXIT_RECEIVER);
    assert(dialogs==4&&exited==1);
}
'''
with tempfile.TemporaryDirectory() as tmp:
    subprocess.run(['cc','-std=c11','-x','c','-','-o','tray'],cwd=tmp,input=fixture,text=True,check=True)
    subprocess.run(['./tray'],cwd=tmp,check=True)
print('PASS: hide tray without prompt, restore and exit still require confirmation')
