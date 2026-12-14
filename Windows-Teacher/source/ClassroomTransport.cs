// 学校会话只负责获取当前班级的临时直连凭据。直连失败时，先区分可重试读取和可能已经执行的写入。
using System;
using System.Collections.Generic;
using System.Globalization;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Http;
using System.Net.WebSockets;
using System.Security.Cryptography;
using System.Text;
using System.Threading;
using System.Threading.Tasks;

sealed partial class Teacher {
    const int LanRevisionBase=1000000000;
    static readonly byte[] EmptyRequest=new byte[0];
    readonly HttpClient lanHttp=new HttpClient(new HttpClientHandler {
        AllowAutoRedirect=false,UseCookies=false,UseProxy=false
    }) {Timeout=TimeSpan.FromSeconds(15)};
    readonly Dictionary<string,LanRoute> lanRoutes=new Dictionary<string,LanRoute>();
    readonly Dictionary<string,Task<LanRoute>> lanProbes=new Dictionary<string,Task<LanRoute>>();
    readonly Dictionary<string,DateTime> lanRetry=new Dictionary<string,DateTime>();

    sealed class LanRoute {
        public string Id;
        public byte[] Key;
        public Uri Address;
        public DateTime Expires;
        public int Sequence;

        public async Task<LanResponse> Exchange(HttpClient http,string action,byte[] body,int? revision,CancellationToken cancel){
            int sequence=++Sequence;
            var seq=sequence.ToString(CultureInfo.InvariantCulture);
            var rev=(revision??-1).ToString(CultureInfo.InvariantCulture);
            using(var request=new HttpRequestMessage(HttpMethod.Post,new Uri(Address,"/api/"+action))){
                request.Content=new ByteArrayContent(body);
                request.Headers.Add("X-Board-Client","1");
                request.Headers.Add("X-Lan-Grant",Id);
                request.Headers.Add("X-Lan-Sequence",seq);
                request.Headers.Add("X-Lan-Mac",Signature("request|"+Id+"|"+seq+"|"+action+"|"+rev+"|",body));
                if(revision.HasValue)request.Headers.Add("X-Board-Revision",rev);
                using(var reply=await http.SendAsync(request,cancel)){
                    var response=await reply.Content.ReadAsByteArrayAsync();
                    int code=(int)reply.StatusCode;
                    IEnumerable<string> headers;
                    string proof=reply.Headers.TryGetValues("X-Lan-Mac",out headers)?headers.FirstOrDefault():null;
                    string expected=Signature("response|"+Id+"|"+seq+"|"+code.ToString(CultureInfo.InvariantCulture)+"|",response);
                    if(!SameSignature(proof,expected))throw new IOException("局域网白板回执校验失败。");
                    return new LanResponse{Code=code,Body=response};
                }
            }
        }

        string Signature(string prefix,byte[] body){
            using(var hash=SHA256.Create())using(var hmac=new HMACSHA256(Key)){
                var signed=Encoding.ASCII.GetBytes(prefix+Hex(hash.ComputeHash(body)));
                return Hex(hmac.ComputeHash(signed));
            }
        }

        static bool SameSignature(string actual,string expected){
            if(actual==null||actual.Length!=expected.Length)return false;
            int difference=0;
            for(int i=0;i<expected.Length;i++)difference|=actual[i]^expected[i];
            return difference==0;
        }

        static string Hex(byte[] data){return BitConverter.ToString(data).Replace("-","").ToLowerInvariant();}
    }
    sealed class LanResponse {
        public int Code;
        public byte[] Body;
    }

    static bool PrivateBoardIp(string value){
        IPAddress address;
        if(!IPAddress.TryParse(value,out address)||address.ToString()!=value)return false;
        var ip=address.GetAddressBytes();
        return ip.Length==4&&(ip[0]==10||ip[0]==172&&ip[1]>=16&&ip[1]<=31||
            ip[0]==192&&ip[1]==168||ip[0]==169&&ip[1]==254);
    }
    async Task<LanRoute> ProbeBoardLan(string path){
        string offer;
        using(var deadline=new CancellationTokenSource(TimeSpan.FromSeconds(2))){
            try{offer=await Post(path+"plan",new ByteArrayContent(Encoding.ASCII.GetBytes("lan1")),cancellation:deadline.Token);}
            catch(HttpRequestException){return null;}catch(ApiException){return null;}catch(OperationCanceledException){return null;}
        }
        var fields=offer.Split('|');
        if(fields.Length<4||fields[0]!="L1"||fields[1].Length!=32||fields[2].Length!=64||
           !fields[1].All(Uri.IsHexDigit)||!fields[2].All(Uri.IsHexDigit))return null;
        var route=new LanRoute{
            Id=fields[1],Expires=DateTime.UtcNow.AddSeconds(23),
            Key=Enumerable.Range(0,32).Select(i=>Convert.ToByte(fields[2].Substring(2*i,2),16)).ToArray()
        };
        foreach(var ip in fields.Skip(3).Where(PrivateBoardIp).Distinct().Take(4)){
            route.Address=new Uri("http://"+ip+":18765");
            using(var deadline=new CancellationTokenSource(TimeSpan.FromMilliseconds(400))){
                try{
                    if((await route.Exchange(lanHttp,"status",EmptyRequest,null,deadline.Token)).Code==200)return route;
                }catch(HttpRequestException){}catch(IOException){}catch(OperationCanceledException){}
            }
        }
        return null;
    }
    async Task<LanRoute> BoardLan(string path,bool cachedOnly=false){
        string identity=origin.AbsoluteUri+"|"+key+"|"+path;
        LanRoute route;
        if(lanRoutes.TryGetValue(identity,out route)&&route.Expires>DateTime.UtcNow)return route;
        // 点击不能排在多地址探测之后。未命中缓存时由学校连接处理，取帧继续负责探测。
        if(cachedOnly)return null;
        Task<LanRoute> pending;
        if(lanProbes.TryGetValue(identity,out pending))return await pending;
        DateTime deadline;
        if(lanRetry.TryGetValue(identity,out deadline)&&deadline>DateTime.UtcNow)return null;
        foreach(var expired in lanRoutes.Where(pair=>pair.Value.Expires<=DateTime.UtcNow).Select(pair=>pair.Key).ToList())lanRoutes.Remove(expired);
        foreach(var expired in lanRetry.Where(pair=>pair.Value<=DateTime.UtcNow).Select(pair=>pair.Key).ToList())lanRetry.Remove(expired);
        pending=ProbeBoardLan(path);
        lanProbes[identity]=pending;
        try{
            route=await pending;
            if(route==null)lanRetry[identity]=DateTime.UtcNow.AddSeconds(12);
            else lanRoutes[identity]=route;
            return route;
        }finally{lanProbes.Remove(identity);}
    }

    // 请求中的版本也可能是收件翻页序号。只有展示操作才能把它解释成局域网修订号。
    async Task<byte[]> RoomTransport(string path,string action,byte[] body,string revision,CancellationToken cancellation){
        int rev;
        bool localRevision=Int32.TryParse(revision,out rev)&&rev>=LanRevisionBase&&action!="inbox"&&action!="replyhistory";
        bool direct=!localRoom&&(localRevision||(revision==null&&
            (action=="status"||action=="plan"||action=="scene"||action=="addtask"||action=="hide"||action=="receiptdetails")));
        if(direct){
            var server=origin;
            string account=key;
            bool input=action=="scene"&&body.Length>0&&body[0]=='M';
            var route=await BoardLan(path,input);
            cancellation.ThrowIfCancellationRequested();
            if(origin!=server||key!=account)throw new OperationCanceledException();
            if(route!=null){
                string localAction=action=="receiptdetails"?"plan":action;
                byte[] payload=action=="receiptdetails"?Encoding.ASCII.GetBytes("receipts2"):body;
                bool read=action=="status"||action=="receiptdetails"||
                    action=="plan"&&(Encoding.ASCII.GetString(body).StartsWith("hdframe",StringComparison.Ordinal));
                LanResponse response=null;
                try{
                    using(var deadline=CancellationTokenSource.CreateLinkedTokenSource(cancellation)){
                        if(input)deadline.CancelAfter(2000);
                        response=await route.Exchange(lanHttp,localAction,payload,localRevision?(int?)(rev-LanRevisionBase):null,deadline.Token);
                    }
                }
                catch(Exception ex) when(ex is HttpRequestException||ex is IOException||ex is OperationCanceledException){
                    cancellation.ThrowIfCancellationRequested();
                    route.Expires=DateTime.MinValue;
                    lanRetry[origin.AbsoluteUri+"|"+key+"|"+path]=DateTime.UtcNow.AddSeconds(4);
                    if(!read&&!(action=="scene"&&body.Length!=0&&body[0]=='U'))
                        throw new IOException("局域网连接已失效。请重试。",ex);
                }
                if(response!=null){
                    // 预览 JPEG 无需按 UTF-8 解码，尤其避免在 UI 线程分配整帧字符串。
                    if(response.Code==200&&action!="status"&&action!="scene")return response.Body;
                    var result=Encoding.UTF8.GetString(response.Body);
                    if(response.Code!=200)
                        throw new ApiException(response.Code,result,result=="remote-stopped"?"白板端已停止远程桌面操控。":result=="upload-expired"?"续传已过期，请重新发送。":result=="upload-changed"?"白板展示已改变，请重新发送。":response.Code==409?"画面刚刚改变，请再点一次。":"白板操作失败（"+response.Code+"）。");
                    int remoteRev;
                    var pieces=result.Split('|');
                    if((action=="status"||action=="scene")&&pieces.Length==2&&Int32.TryParse(pieces[1],out remoteRev))
                        return Encoding.UTF8.GetBytes(pieces[0]+"|"+(remoteRev+LanRevisionBase).ToString(CultureInfo.InvariantCulture));
                    return response.Body;
                }
            }
            if(localRevision)throw new IOException("局域网连接已失效。请重试。");
        }
        return await PostBytes(path+action,new ByteArrayContent(body),revision,cancellation);
    }

    sealed class PhotoSocket : IDisposable {
        ClientWebSocket socket;
        string identity;
        DateTime lastUsed,retryAt;
        bool disposed;
        void CloseConnection(){if(socket!=null){socket.Dispose();socket=null;}}
        public void Dispose(){disposed=true;CloseConnection();}
        async Task<string> Read(ClientWebSocket active,CancellationToken cancel){
            var data=new byte[125];
            var result=await active.ReceiveAsync(new ArraySegment<byte>(data),cancel);
            if(result.MessageType!=WebSocketMessageType.Text||!result.EndOfMessage)
                throw new IOException("图片控制已断开，请重新拖动。");
            return Encoding.ASCII.GetString(data,0,result.Count);
        }
        public async Task<bool> Move(Uri endpoint,string bearer,int revision,byte[] movement){
            if(disposed)throw new ObjectDisposedException(nameof(PhotoSocket));
            string current=endpoint.AbsoluteUri+"|"+bearer;
            if(identity!=current){CloseConnection();identity=current;retryAt=DateTime.MinValue;}
            if(DateTime.UtcNow-lastUsed>TimeSpan.FromSeconds(20)||socket?.State!=WebSocketState.Open)CloseConnection();
            if(socket==null&&DateTime.UtcNow>=retryAt){
                var next=new ClientWebSocket();
                next.Options.SetRequestHeader("X-Board-Key",bearer);
                using(var deadline=new CancellationTokenSource(TimeSpan.FromSeconds(3))){
                    try{
                        await next.ConnectAsync(endpoint,deadline.Token);
                        if(await Read(next,deadline.Token)!="photo1")throw new IOException("连接未确认。");
                        if(disposed){next.Dispose();throw new ObjectDisposedException(nameof(PhotoSocket));}
                        socket=next;
                    }catch(Exception ex) when(ex is WebSocketException||ex is IOException||ex is OperationCanceledException){
                        next.Dispose();retryAt=DateTime.UtcNow.AddSeconds(30);
                    }
                }
            }
            var active=socket;
            if(active==null)return false;
            var frame=new byte[9];
            for(int i=0;i<4;i++)frame[i]=(byte)(revision>>(24-8*i));
            Buffer.BlockCopy(movement,0,frame,4,5);
            using(var deadline=new CancellationTokenSource(TimeSpan.FromSeconds(10))){
                try{
                    await active.SendAsync(new ArraySegment<byte>(frame),WebSocketMessageType.Binary,true,deadline.Token);
                    if(!(await Read(active,deadline.Token)).StartsWith("200|photo|",StringComparison.Ordinal))
                        throw new IOException("白板的图片展示已经改变。");
                    lastUsed=DateTime.UtcNow;
                    return true;
                }catch{CloseConnection();throw;}
            }
        }
    }

    // 图片移动只传位置变化。切换教室或断线后不能复用旧教室的 WebSocket。
    async Task MoveBoardPhoto(PhotoSocket channel,byte[] movement,Item room){
        var state=(await Api("status",room:room)).Split('|');
        int rev;
        if(state.Length!=2||state[0]!="photo"||!Int32.TryParse(state[1],out rev))
            throw new IOException("请先确认白板正在展示图片。");
        if(!localRoom&&rev<LanRevisionBase){
            var builder=new UriBuilder(new Uri(origin,"/b/"+room.Id+"/api/photo-ws")){Scheme="wss",Port=origin.Port};
            if(await channel.Move(builder.Uri,key,rev,movement))return;
        }
        await Api("scene",movement,state[1],room);
    }
}
