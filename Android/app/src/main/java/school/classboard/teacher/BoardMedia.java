package school.classboard.teacher;

import android.content.Context;
import android.graphics.*;
import android.media.*;
import android.net.Uri;
import java.io.*;
import java.nio.*;
import java.util.concurrent.atomic.AtomicBoolean;

final class BoardMedia {
    static final int RATE=24000, LIMIT=RATE*120;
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
    static byte[] wave(byte[] pcm)throws IOException{
        if(pcm.length<2||pcm.length>LIMIT*2)throw new IOException("请选择 2 分钟以内的音频");
        ByteBuffer b=ByteBuffer.allocate(44+pcm.length).order(ByteOrder.LITTLE_ENDIAN);
        b.put(BoardApi.bytes("RIFF")).putInt(pcm.length+36).put(BoardApi.bytes("WAVEfmt ")).putInt(16);
        b.putShort((short)1).putShort((short)1).putInt(RATE).putInt(RATE*2).putShort((short)2).putShort((short)16);
        b.put(BoardApi.bytes("data")).putInt(pcm.length).put(pcm);return b.array();
    }
    static byte[] record(AtomicBoolean running)throws Exception{
        recordPeak=0;
        int size=AudioRecord.getMinBufferSize(RATE,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT);
        if(size<=0)throw new IOException("此设备不支持录音采样率");
        AudioRecord mic=new AudioRecord(MediaRecorder.AudioSource.MIC,RATE,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT,Math.max(size,8192));
        try{
            mic.startRecording();
            if(mic.getRecordingState()!=AudioRecord.RECORDSTATE_RECORDING)throw new IOException("无法打开麦克风");
            ByteArrayOutputStream out=new ByteArrayOutputStream();byte[] chunk=new byte[4096];
            while(running.get()&&out.size()<LIMIT*2){
                int n=mic.read(chunk,0,Math.min(chunk.length,LIMIT*2-out.size()));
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
        }finally{recordPeak=0;if(mic.getRecordingState()==AudioRecord.RECORDSTATE_RECORDING)mic.stop();mic.release();}
    }
    static byte[] decode(Context context,Uri uri)throws Exception{
        MediaExtractor ex=new MediaExtractor();MediaCodec codec=null;
        try{
            ex.setDataSource(context,uri,null);MediaFormat fmt=null;String mime=null;
            for(int i=0;i<ex.getTrackCount();i++){MediaFormat f=ex.getTrackFormat(i);String m=f.getString(MediaFormat.KEY_MIME);
                if(m!=null&&m.startsWith("audio/")){ex.selectTrack(i);fmt=f;mime=m;break;}}
            if(fmt==null)throw new IOException("找不到音轨");
            if(fmt.containsKey(MediaFormat.KEY_DURATION)&&fmt.getLong(MediaFormat.KEY_DURATION)>120000000L)throw new IOException("音频超过两分钟");
            codec=MediaCodec.createDecoderByType(mime);codec.configure(fmt,null,null,0);codec.start();
            int rate=fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE),channels=fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
            boolean inputEnd=false,outputEnd=false;long phase=0,deadline=android.os.SystemClock.elapsedRealtime()+90000;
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
                        phase+=RATE;while(phase>=rate){if(pcm.size()>=LIMIT*2)throw new IOException("音频超过两分钟");pcm.write(val);pcm.write(val>>8);phase-=rate;}}
                    outputEnd=(info.flags&MediaCodec.BUFFER_FLAG_END_OF_STREAM)!=0;codec.releaseOutputBuffer(i,false);
                }
            }
            return wave(pcm.toByteArray());
        }finally{if(codec!=null)codec.release();ex.release();}
    }
}
