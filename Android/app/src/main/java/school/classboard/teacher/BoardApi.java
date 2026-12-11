package school.classboard.teacher;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import javax.net.ssl.HttpsURLConnection;

final class BoardApi {
    final String base, token;
    BoardApi(String base,String token){this.base=base;this.token=token;}
    static String origin(String input) throws Exception {
        String s=input.trim();
        URI u=new URI(s.contains("://")?s:"https://"+s);
        if(!"https".equalsIgnoreCase(u.getScheme())||u.getHost()==null||u.getUserInfo()!=null||
           u.getPort()==0||u.getPort()>65535||u.getQuery()!=null||u.getFragment()!=null||
           !u.getPath().matches("/?|/android/?|/teacher/?"))throw new IOException("请输入学校 HTTPS 服务器地址，可包含端口。");
        return "https://"+u.getRawAuthority();
    }
    static byte[] bytes(String s){return s.getBytes(StandardCharsets.UTF_8);}
    static String form(String s)throws Exception{return URLEncoder.encode(s,"UTF-8");}
    static byte[] join(String head,byte[] data){
        byte[] prefix=bytes(head),out=new byte[prefix.length+data.length];
        System.arraycopy(prefix,0,out,0,prefix.length);System.arraycopy(data,0,out,prefix.length,data.length);return out;
    }
    static class Failure extends IOException {
        final int code;
        Failure(int c,String body){super(body.equals("input-blocked")?"Windows 拒绝了这次操作，请检查白板是否处于锁屏或管理员窗口。":body.equals("remote-stopped")?"白板端已停止远程桌面操控。":body.equals("offline")?"白板离线":body.equals("quiet")?"教室处于免打扰时段":body.equals("unconfirmed")?"未收到确认，请先查看教室状态":body.equals("voice")?"白板语音不可用":body.equals("plan-changed")?"设置已更新，请重新读取":c==403?"登录失效或教室未授权":c==409?"白板状态已改变，请重试":c==429?"操作频繁，请稍后再试":"服务器未完成操作（"+c+"）");code=c;}
    }
    String post(String path,byte[] data,String revision)throws Exception {
        return new String(exchange(path,data,revision,null,false),StandardCharsets.UTF_8);
    }
    byte[] call(String room,String action,byte[] body,String sid)throws Exception{
        if(!room.matches("[a-z0-9][a-z0-9-]{0,30}"))throw new IOException("教室编号无效");
        return exchange("/b/"+room+"/call/"+action,body,null,sid,true);
    }
    byte[] inboxImage(String room,long seq)throws Exception{
        if(!room.matches("[a-z0-9][a-z0-9-]{0,30}")||seq<=0)throw new IOException("原图编号无效");
        return exchange("/b/"+room+"/api/inboximage",bytes(Long.toString(seq)),null,null,false);
    }
    void remoteInput(String room,byte[] packet)throws Exception{
        if(!room.matches("[a-z0-9][a-z0-9-]{0,30}"))throw new IOException("教室编号无效");
        exchange("/b/"+room+"/api/scene",packet,null,null,false,10000);
    }
    private byte[] exchange(String path,byte[] data,String revision,String sid,boolean live)throws Exception{
        return exchange(path,data,revision,sid,live,live?5500:120000);
    }
    private byte[] exchange(String path,byte[] data,String revision,String sid,boolean live,int readTimeout)throws Exception{
        HttpsURLConnection c=(HttpsURLConnection)new URL(base+path).openConnection();
        try{
            c.setInstanceFollowRedirects(false);c.setConnectTimeout(live?4000:10000);c.setReadTimeout(readTimeout);
            if(sid!=null)c.setRequestProperty("X-Device-Session",sid);
            c.setRequestMethod("POST");c.setDoOutput(true);c.setUseCaches(false);
            c.setRequestProperty("X-Board-Client","1");
            c.setRequestProperty("Content-Type",path.equals("/account/login")?"application/x-www-form-urlencoded":"application/octet-stream");
            if(!token.isEmpty())c.setRequestProperty("X-Board-Key",token);
            if(revision!=null)c.setRequestProperty("X-Board-Revision",revision);
            c.setFixedLengthStreamingMode(data.length);
            try(OutputStream out=c.getOutputStream()){out.write(data);}
            int code=c.getResponseCode();
            if(live && code==204){
                try(InputStream in=c.getInputStream()){}catch(Exception ignored){}
                return new byte[0];
            }
            boolean keep=false;
            try(InputStream in=code==200?c.getInputStream():c.getErrorStream()){
                ByteArrayOutputStream out=new ByteArrayOutputStream();byte[] b=new byte[4096];int n;
                int limit=path.endsWith("/api/inboximage")?8*1024*1024:path.endsWith("/api/plan")?2097155:live?524288:262144;
                if(in!=null)while((n=in.read(b))!=-1){if(out.size()+n>limit)throw new IOException("服务器响应过大");out.write(b,0,n);}
                if(code!=200){
                    String reason=out.toString("UTF-8");
                    if(live && code==410)throw new IOException("白板未在线、通话组件未就绪，或通话已结束。");
                    if(live && reason.equals("camera-off"))throw new IOException("白板当前未启用摄像头。");
                    if(live && reason.equals("busy"))throw new IOException("其他教师正在通话。");
                    throw new Failure(code,reason);
                }
                keep=true;
                return out.toByteArray();
            }finally{if(!keep)c.disconnect();}
        }catch(Exception e){c.disconnect();throw e;}
    }
    private volatile boolean cbadOk=true;
    private final java.util.concurrent.ConcurrentHashMap<String,Integer> previewLevels=new java.util.concurrent.ConcurrentHashMap<>();
    String room(String id,String action,byte[] body,String rev)throws Exception{
        if(!id.matches("[a-z0-9][a-z0-9-]{0,30}"))throw new IOException("教室编号无效");
        return post("/b/"+id+"/api/"+action,body,rev);
    }
    byte[] planBytes(String id,String text)throws Exception{
        if(!id.matches("[a-z0-9][a-z0-9-]{0,30}"))throw new IOException("教室编号无效");
        return exchange("/b/"+id+"/api/plan",bytes(text),null,null,false);
    }
    private static android.graphics.Bitmap decodeJpeg(byte[] buf,int off,int len,int limit)throws IOException{
        android.graphics.BitmapFactory.Options o=new android.graphics.BitmapFactory.Options();o.inJustDecodeBounds=true;
        android.graphics.BitmapFactory.decodeByteArray(buf,off,len,o);
        if(o.outWidth<1||o.outHeight<1||o.outWidth>limit||o.outHeight>limit||(long)o.outWidth*o.outHeight>9000000)throw new IOException("画面尺寸无效。");
        android.graphics.Bitmap frame=android.graphics.BitmapFactory.decodeByteArray(buf,off,len);
        if(frame==null)throw new IOException("图像解码失败。");return frame;
    }
    android.graphics.Bitmap desktop(String room)throws Exception{return desktop(room,null);}
    android.graphics.Bitmap desktop(String room,String[] lastHash)throws Exception{
        Integer saved=previewLevels.get(room);
        int level=saved==null?2:saved;
        if(saved==null){
            try{if("original1".equals(room(room,"previewquality",new byte[0],null)))level=3;}
            catch(Failure failure){if(failure.code!=400&&failure.code!=404)throw failure;}
            previewLevels.put(room,level);
        }
        while(level>=2){
            String h=(lastHash!=null&&lastHash.length>0&&lastHash[0]!=null&&lastHash[0].length()==8)?lastHash[0]:"00000000";
            try{
                byte[] raw=planBytes(room,(level==3?"hdframe3|":"hdframe2|")+h);
                if(raw.length>=7&&raw[0]=='F'&&raw[1]=='3'&&raw[2]=='|'){
                    if(raw.length==7&&raw[3]=='s'&&raw[4]=='a'&&raw[5]=='m'&&raw[6]=='e')return null;
                    if(raw.length==10&&raw[3]=='s'&&raw[4]=='t'&&raw[5]=='o'&&raw[6]=='p')throw new IOException("白板端已结束预览。");
                    if(raw.length>12&&raw[11]=='|'){
                        android.graphics.Bitmap frame=decodeJpeg(raw,12,raw.length-12,level==3?8192:1920);
                        if(lastHash!=null&&lastHash.length>0)lastHash[0]=new String(raw,3,8,StandardCharsets.US_ASCII);
                        return frame;
                    }
                }
            }catch(Failure f){
                if(f.code!=400&&f.code!=404)throw f;
            }
            previewLevels.put(room,--level);
            if(lastHash!=null&&lastHash.length>0)lastHash[0]="00000000";
        }
        String reply=plan(room,"hdframe");
        if(reply.equals("F2|stopped"))throw new IOException("白板端已停止共享。");
        if(!reply.startsWith("F2|/9j/"))throw new IOException("请更新白板程序和服务端。");
        byte[] bytes=android.util.Base64.decode(reply.substring(3),android.util.Base64.DEFAULT);
        return decodeJpeg(bytes,0,bytes.length,1920);
    }
    String plan(String id,String text)throws Exception{return room(id,"plan",bytes(text),null);}
    String status(String id)throws Exception{return room(id,"status",new byte[0],null);}
    String send(String id,String action,byte[] data)throws Exception{
        String[] state=status(id).split("\\|");
        if(state.length!=2||!state[1].matches("[0-9]+"))throw new IOException("白板状态无效");
        if("offline".equals(state[0]))throw new IOException("白板离线");
        byte[] payload=data;
        if(cbadOk&&data!=null&&data.length>=65536){
            if("audio".equals(action)){byte[] c=BoardMedia.encodeCbad(data,0);if(c!=null)payload=c;}
            else if("scene".equals(action)&&data.length>46&&data[0]=='V'&&(data[1]=='0'||data[1]=='1')){
                byte[] c=BoardMedia.encodeCbad(data,2);
                if(c!=null){payload=new byte[2+c.length];payload[0]=data[0];payload[1]=data[1];System.arraycopy(c,0,payload,2,c.length);}
            }
        }
        try{return room(id,action,payload,state[1]);}
        catch(Failure f){
            if(f.code==415&&payload!=data){
                cbadOk=false;
                String[] s2=status(id).split("\\|");
                if(s2.length!=2||!s2[1].matches("[0-9]+")||"offline".equals(s2[0]))throw new IOException("白板离线");
                return room(id,action,data,s2[1]);
            }
            throw f;
        }
    }
}
