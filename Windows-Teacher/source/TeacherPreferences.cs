// 只恢复用户选择和操作偏好，恢复界面时不能触发发送、录音或通话。
using System;
using System.Collections.Generic;
using System.Globalization;
using System.IO;
using System.Linq;
using System.Text;
using System.Windows.Forms;

sealed partial class Teacher {
    readonly Dictionary<string,Action<string>> restoreTeacherOptions=new Dictionary<string,Action<string>>();
    Dictionary<string,string> teacherOptions;
    string teacherOptionsPath;

    Dictionary<string,string> ReadTeacherOptions(){
        var options=new Dictionary<string,string>();
        try{
            var file=new FileInfo(Path.Combine(ShelfDirectory(),"controller.preferences"));
            if(!file.Exists||file.Length>65536)return options;
            foreach(var line in File.ReadLines(file.FullName)){
                var fields=line.Split('\t');
                if(fields.Length!=2)continue;
                try{options[fields[0]]=Encoding.UTF8.GetString(Convert.FromBase64String(fields[1]));}
                catch(FormatException){}
            }
        }catch(IOException){}catch(UnauthorizedAccessException){}
        return options;
    }
    void SaveTeacherOption(string name,string value){
        if(teacherOptions==null||key=="")return;
        if(teacherOptions.TryGetValue(name,out var old)&&old==value)return;
        teacherOptions[name]=value;
        try{Atomic(teacherOptionsPath,Utf(string.Join("\n",teacherOptions.Select(p=>p.Key+"\t"+Convert.ToBase64String(Utf(p.Value))))));}
        catch(IOException){}catch(UnauthorizedAccessException){}
    }
    // 旧版本可能没有新增选项。未保存的字段应保留当前控件的默认选择。
    void RestoreTeacherOptions(){
        teacherOptions=null;
        var options=ReadTeacherOptions();
        foreach(var setting in restoreTeacherOptions){
            options.TryGetValue(setting.Key,out var value);
            setting.Value(value);
        }
        checkedIds.Clear();
        if(options.TryGetValue("targets",out var ids)){
            var allowed=new HashSet<string>(rooms.Items.Cast<Item>().Select(x=>x.Id));
            checkedIds.UnionWith(ids.Split(',').Where(allowed.Contains));
        }
        SelectPage("白板画面");
        if(options.TryGetValue("page",out var page)&&page!="账号连接")SelectPage(page);
        try{teacherOptionsPath=Path.Combine(ShelfDirectory(),"controller.preferences");}
        catch(IOException){return;}catch(UnauthorizedAccessException){return;}
        teacherOptions=options;
        SaveCurrentTeacherRoom();
    }
    void SaveCurrentTeacherRoom(){
        if(rooms.SelectedItem is Item room)SaveTeacherOption("room",room.Id);
    }
    void SaveTeacherTargets(){SaveTeacherOption("targets",string.Join(",",checkedIds.OrderBy(id=>id,StringComparer.Ordinal)));}

    void RememberOption(string name,ComboBox box){
        int initial=box.SelectedIndex;
        restoreTeacherOptions[name]=value=>box.SelectedIndex=int.TryParse(value,out var i)&&i>=0&&i<box.Items.Count?i:initial;
        box.SelectedIndexChanged+=(s,e)=>SaveTeacherOption(name,box.SelectedIndex.ToString(CultureInfo.InvariantCulture));
    }
    void RememberOption(string name,NumericUpDown box){
        decimal initial=box.Value;
        restoreTeacherOptions[name]=value=>box.Value=decimal.TryParse(value,NumberStyles.Number,CultureInfo.InvariantCulture,out var n)&&n>=box.Minimum&&n<=box.Maximum?n:initial;
        box.ValueChanged+=(s,e)=>SaveTeacherOption(name,box.Value.ToString(CultureInfo.InvariantCulture));
    }
    void RememberOption(string name,CheckBox box){
        bool initial=box.Checked;
        restoreTeacherOptions[name]=value=>box.Checked=bool.TryParse(value,out var state)?state:initial;
        box.CheckedChanged+=(s,e)=>SaveTeacherOption(name,box.Checked.ToString());
    }
    void RememberOption(string name,TextBox box){
        string initial=box.Text;
        restoreTeacherOptions[name]=value=>box.Text=value!=null&&value.Length<=box.MaxLength&&!value.Any(char.IsControl)?value:initial;
        box.TextChanged+=(s,e)=>SaveTeacherOption(name,box.Text);
    }
    int TeacherDays(){
        int mask=0;
        foreach(int index in days.CheckedIndices)mask|=1<<index;
        return mask;
    }
    void InitTeacherOptions(ComboBox duration,CheckBox ask,CheckBox speak,TextBox first,TextBox second){
        RememberOption("notice.duration",duration);
        RememberOption("notice.ask",ask);
        RememberOption("notice.speak",speak);
        RememberOption("notice.first",first);
        RememberOption("notice.second",second);
        RememberOption("notice.count",count);
        RememberOption("delivery.expiry",ttl);
        RememberOption("delivery.mode",mode);
        RememberOption("audio.finishDisplay",closeImage);
        RememberOption("task.kind",taskKind);
        RememberOption("task.hold",hold);
        RememberOption("task.cycle",cycle);
        RememberOption("timer.hours",hours);
        RememberOption("timer.minutes",minutes);
        RememberOption("timer.seconds",seconds);
        RememberOption("timer.bell",bell);
        int initialDays=TeacherDays();
        restoreTeacherOptions["task.days"]=value=>{
            int mask=int.TryParse(value,out var n)&&n>=0&&n<(1<<days.Items.Count)?n:initialDays;
            for(int i=0;i<days.Items.Count;i++)days.SetItemChecked(i,(mask&(1<<i))!=0);
        };
        days.ItemCheck+=(s,e)=>{
            int mask=TeacherDays(),bit=1<<e.Index;
            SaveTeacherOption("task.days",(e.NewValue==CheckState.Checked?mask|bit:mask&~bit).ToString(CultureInfo.InvariantCulture));
        };
        rooms.SelectionChangeCommitted+=(s,e)=>SaveCurrentTeacherRoom();
        tabs.SelectedIndexChanged+=(s,e)=>{
            string page=tabs.SelectedTab?.Text;
            if(!string.IsNullOrEmpty(page)&&page!="账号连接")SaveTeacherOption("page",page);
        };
    }
}
