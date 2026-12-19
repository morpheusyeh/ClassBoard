package school.classboard.teacher;

import android.content.Context;
import android.graphics.*;
import android.media.*;
import android.net.Uri;
import java.io.*;
import java.nio.*;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

final class BoardMedia {
    // 录音上限 120 秒；本地语音素材上限 10 分钟（与 iOS 端一致，24 kHz 16-bit 单声道）。
    static final int RATE=24000, REC_LIMIT=RATE*120, MAX_VOICE_PCM=600*RATE*2, MAX_PCM=MAX_VOICE_PCM;
    static volatile int recordPeak;
    static byte[] jpeg(Context context,Uri uri)throws IOException{
        BitmapFactory.Options opt=new BitmapFactory.Options();opt.inJustDecodeBounds=true;
        try(InputStream in=context.getContentResolver().openInputStream(uri)){BitmapFactory.decodeStream(in,null,opt);}
        if(opt.outWidth<1||opt.outHeight<1)throw new IOException("无法读取图片");
        opt.inSampleSize=1;
        while(Math.max(opt.outWidth,opt.outHeight)/opt.inSampleSize>5400 || (long)opt.outWidth*opt.outHeight/opt.inSampleSize/opt.inSampleSize>16000000)opt.inSampleSize*=2;
        opt.inJustDecodeBounds=false;
        try(InputStream in=context.getContentResolver().openInputStream(uri)){
            Bitmap bmp=BitmapFactory.decodeStream(in,null,opt);if(bmp==null)throw new IOException("图片解码失败");
            try{return jpeg(bmp);}finally{bmp.recycle();}
        }
    }
    static byte[] jpeg(Bitmap b)throws IOException{
        double scale=Math.min(1,3840.0/Math.max(b.getWidth(),b.getHeight()));
        Bitmap image=scale==1?b:Bitmap.createScaledBitmap(b,Math.max(1,(int)Math.round(b.getWidth()*scale)),Math.max(1,(int)Math.round(b.getHeight()*scale)),true);
        try{for(int q:new int[]{92,86,78}){ByteArrayOutputStream out=new ByteArrayOutputStream();
            if(image.compress(Bitmap.CompressFormat.JPEG,q,out)&&out.size()<=7*1024*1024)return out.toByteArray();}
            throw new IOException("图片编码失败或超过大小限制。");
        }finally{if(image!=b)image.recycle();}
    }
    // 发送前将本机待发图片顺时针或逆时针旋转 90° 并重新编码为 JPEG。
    static byte[] rotateJpeg(byte[] source,boolean clockwise)throws IOException{
        if(source==null||source.length==0)throw new IOException("没有可旋转的图片");
        Bitmap bmp=BitmapFactory.decodeByteArray(source,0,source.length);
        if(bmp==null)throw new IOException("图片解码失败");
        try{
            Matrix m=new Matrix();
            m.postRotate(clockwise?90f:-90f);
            Bitmap rotated=Bitmap.createBitmap(bmp,0,0,bmp.getWidth(),bmp.getHeight(),m,true);
            try{return jpeg(rotated);}finally{if(rotated!=bmp)rotated.recycle();}
        }finally{bmp.recycle();}
    }
    // 将勾选的多张图片合成为 1920x1080 黑底拼图 JPEG。
    static byte[] buildCollage(List<byte[]> photos)throws IOException{
        if(photos==null||photos.isEmpty())throw new IOException("请先勾选至少一张图片");
        int count=photos.size();
        int cols=(int)Math.ceil(Math.sqrt(count));
        int rows=(count+cols-1)/cols;
        Bitmap sheet=Bitmap.createBitmap(1920,1080,Bitmap.Config.ARGB_8888);
        try{
            Canvas canvas=new Canvas(sheet);
            canvas.drawColor(Color.BLACK);
            float cellW=1920f/cols, cellH=1080f/rows;
            Paint paint=new Paint(Paint.FILTER_BITMAP_FLAG|Paint.ANTI_ALIAS_FLAG);
            for(int i=0;i<count;i++){
                byte[] raw=photos.get(i);
                Bitmap img=BitmapFactory.decodeByteArray(raw,0,raw.length);
                if(img==null)continue;
                try{
                    float scale=Math.min((cellW-8f)/img.getWidth(),(cellH-8f)/img.getHeight());
                    float w=img.getWidth()*scale, h=img.getHeight()*scale;
                    float left=(i%cols)*cellW+(cellW-w)/2f;
                    float top=(i/cols)*cellH+(cellH-h)/2f;
                    canvas.drawBitmap(img,null,new RectF(left,top,left+w,top+h),paint);
                }finally{img.recycle();}
            }
            ByteArrayOutputStream out=new ByteArrayOutputStream();
            if(!sheet.compress(Bitmap.CompressFormat.JPEG,86,out))throw new IOException("拼图编码失败");
            return out.toByteArray();
        }finally{sheet.recycle();}
    }
    static byte[] wave(byte[] pcm)throws IOException{
        if(pcm.length<2||pcm.length>MAX_PCM)throw new IOException("本地语音不能超过 10 分钟。");
        ByteBuffer b=ByteBuffer.allocate(44+pcm.length).order(ByteOrder.LITTLE_ENDIAN);
        b.put(BoardApi.bytes("RIFF")).putInt(pcm.length+36).put(BoardApi.bytes("WAVEfmt ")).putInt(16);
        b.putShort((short)1).putShort((short)1).putInt(RATE).putInt(RATE*2).putShort((short)2).putShort((short)16);
        b.put(BoardApi.bytes("data")).putInt(pcm.length).put(pcm);return b.array();
    }
    private static final int[] IMA_IDX={-1,-1,-1,-1,2,4,6,8,-1,-1,-1,-1,2,4,6,8};
    private static final int[] IMA_STEP={7,8,9,10,11,12,13,14,16,17,19,21,23,25,28,31,34,37,41,45,50,55,60,66,73,80,88,97,107,118,130,143,157,173,190,209,230,253,279,307,337,371,408,449,494,544,598,658,724,796,876,963,1060,1166,1282,1411,1552,1707,1878,2066,2272,2499,2749,3024,3327,3660,4026,4428,4871,5358,5894,6484,7132,7845,8630,9493,10442,11487,12635,13899,15289,16818,18500,20350,22385,24623,27086,29794,32767};
    static byte[] encodeCbad(byte[] wav,int offset){
        int len=wav.length-offset;
        if(len<=44||wav[offset]!='R'||wav[offset+1]!='I'||wav[offset+2]!='F'||wav[offset+3]!='F')return null;
        int samples=(len-44)>>1;
        if(samples<1)return null;
        byte[] dst=new byte[16+(samples>>1)];
        dst[0]='C';dst[1]='B';dst[2]='A';dst[3]='D';
        dst[4]=(byte)(RATE&255);dst[5]=(byte)((RATE>>8)&255);dst[6]=(byte)((RATE>>16)&255);dst[7]=(byte)((RATE>>24)&255);
        dst[8]=(byte)(samples&255);dst[9]=(byte)((samples>>8)&255);dst[10]=(byte)((samples>>16)&255);dst[11]=(byte)((samples>>24)&255);
        int pred=(short)((wav[offset+44]&255)|((wav[offset+45]&255)<<8)),idx=0;
        dst[12]=(byte)(pred&255);dst[13]=(byte)((pred>>8)&255);dst[14]=0;dst[15]=0;
        for(int i=1;i<samples;i++){
            int o=offset+44+i*2;
            int s=(short)((wav[o]&255)|((wav[o+1]&255)<<8));
            int diff=s-pred,sign=diff<0?8:0;if(sign!=0)diff=-diff;
            int step=IMA_STEP[idx],nib=sign,vp=step>>3;
            if(diff>=step){nib|=4;diff-=step;vp+=step;}
            step>>=1;if(diff>=step){nib|=2;diff-=step;vp+=step;}
            step>>=1;if(diff>=step){nib|=1;vp+=step;}
            pred=sign!=0?pred-vp:pred+vp;if(pred>32767)pred=32767;else if(pred<-32768)pred=-32768;
            idx+=IMA_IDX[nib];if(idx<0)idx=0;else if(idx>88)idx=88;
            int p=16+((i-1)>>1);if(((i-1)&1)!=0)dst[p]|=(byte)(nib<<4);else dst[p]=(byte)nib;
        }
        return dst;
    }
    static byte[] record(AtomicBoolean running)throws Exception{
        recordPeak=0;
        int size=AudioRecord.getMinBufferSize(RATE,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT);
        if(size<=0)throw new IOException("此设备不支持录音采样率");
        // 权限可能在界面授权和后台录音之间被撤销，失败时不生成空语音。
        AudioRecord mic=null;
        try{
            mic=new AudioRecord(MediaRecorder.AudioSource.MIC,RATE,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT,Math.max(size,8192));
            mic.startRecording();
            if(mic.getRecordingState()!=AudioRecord.RECORDSTATE_RECORDING)throw new IOException("无法打开麦克风");
            ByteArrayOutputStream out=new ByteArrayOutputStream();byte[] chunk=new byte[4096];
            while(running.get()&&out.size()<REC_LIMIT*2){
                int n=mic.read(chunk,0,Math.min(chunk.length,REC_LIMIT*2-out.size()));
                if(n<0)throw new IOException("录音中断");
                int peak=0;
                for(int i=0;i+1<n;i+=2){
                    int s=(short)((chunk[i]&255)|(chunk[i+1]<<8));
                    int a=s==Short.MIN_VALUE?32767:Math.abs(s);
                    if(a>peak)peak=a;
                }
                recordPeak=Math.min(100,peak*100/15000);
                out.write(chunk,0,n);
            }
            return wave(out.toByteArray());
        }catch(SecurityException denied){
            throw new IOException("请允许麦克风权限后重试。",denied);
        }finally{
            recordPeak=0;
            if(mic!=null)mic.release();
        }
    }
    static byte[] decode(Context context,Uri uri)throws Exception{
        MediaExtractor ex=new MediaExtractor();MediaCodec codec=null;
        try{
            ex.setDataSource(context,uri,null);MediaFormat fmt=null;String mime=null;
            for(int i=0;i<ex.getTrackCount();i++){MediaFormat f=ex.getTrackFormat(i);String m=f.getString(MediaFormat.KEY_MIME);
                if(m!=null&&m.startsWith("audio/")){ex.selectTrack(i);fmt=f;mime=m;break;}}
            if(fmt==null)throw new IOException("找不到音轨");
            codec=MediaCodec.createDecoderByType(mime);codec.configure(fmt,null,null,0);codec.start();
            int rate=fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE),channels=fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
            boolean inputEnd=false,outputEnd=false;long phase=0,deadline=android.os.SystemClock.elapsedRealtime()+180000;
            MediaCodec.BufferInfo info=new MediaCodec.BufferInfo();ByteArrayOutputStream pcm=new ByteArrayOutputStream();
            while(!outputEnd){
                if(Thread.currentThread().isInterrupted()||android.os.SystemClock.elapsedRealtime()>deadline)throw new IOException("解码超时");
                if(!inputEnd){
                    int i=codec.dequeueInputBuffer(10000);if(i>=0){ByteBuffer buf=codec.getInputBuffer(i);buf.clear();int n=ex.readSampleData(buf,0);
                        inputEnd=n<0;codec.queueInputBuffer(i,0,Math.max(0,n),inputEnd?0:ex.getSampleTime(),inputEnd?MediaCodec.BUFFER_FLAG_END_OF_STREAM:0);if(!inputEnd)ex.advance();}
                }
                int i=codec.dequeueOutputBuffer(info,10000);
                if(i==MediaCodec.INFO_OUTPUT_FORMAT_CHANGED){
                    MediaFormat f=codec.getOutputFormat();rate=f.getInteger(MediaFormat.KEY_SAMPLE_RATE);channels=f.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                    if(rate<1||channels<1||channels>32||(f.containsKey("pcm-encoding")&&f.getInteger("pcm-encoding")!=2))throw new IOException("不支持此音频格式");
                }else if(i>=0){
                    ByteBuffer buf=codec.getOutputBuffer(i).duplicate().order(ByteOrder.LITTLE_ENDIAN);
                    buf.position(info.offset);buf.limit(info.offset+info.size);
                    while(buf.remaining()>=2*channels){int sum=0;for(int k=0;k<channels;k++)sum+=buf.getShort();int val=sum/channels;
                        phase+=RATE;while(phase>=rate){if(pcm.size()>=MAX_PCM)throw new IOException("本地语音不能超过 10 分钟。");pcm.write(val);pcm.write(val>>8);phase-=rate;}}
                    outputEnd=(info.flags&MediaCodec.BUFFER_FLAG_END_OF_STREAM)!=0;codec.releaseOutputBuffer(i,false);
                }
            }
            return wave(pcm.toByteArray());
        }finally{if(codec!=null)codec.release();ex.release();}
    }
}
