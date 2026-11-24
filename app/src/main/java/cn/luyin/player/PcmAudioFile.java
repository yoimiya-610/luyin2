package cn.luyin.player;

import android.media.*;
import android.os.*;
import java.io.*;
import java.nio.*;
import java.nio.channels.FileChannel;

/** One PCM input, with either PCM RIFF output or the platform's AAC/AMR codec. */
public final class PcmAudioFile {
    private final CaptureFormat format;
    private final CaptureFormat container;
    private final int bytesPerFrame;
    private final ParcelFileDescriptor descriptor;
    private ParcelFileDescriptor.AutoCloseOutputStream output;
    private MediaCodec codec;
    private MediaMuxer muxer;
    private final MediaCodec.BufferInfo info=new MediaCodec.BufferInfo();
    private boolean codecStarted,muxerStarted,finished,eos;
    private int track=-1;
    private long frames,bytes;
    private byte[] pcmBytes=new byte[0];
    public PcmAudioFile(ParcelFileDescriptor descriptor,CaptureFormat format)throws IOException{
        this.descriptor=descriptor;this.format=format;
        container=format.container;
        bytesPerFrame=format.channels*Short.BYTES;
        try{
            if(container==CaptureFormat.WAV){output=new ParcelFileDescriptor.AutoCloseOutputStream(ParcelFileDescriptor.dup(descriptor.getFileDescriptor()));output.write(WavHeader.pcm16(0,format.sampleRate,format.channels));return;}
            String mime=container==CaptureFormat.AMR?MediaFormat.MIMETYPE_AUDIO_AMR_NB:MediaFormat.MIMETYPE_AUDIO_AAC;
            MediaFormat config=MediaFormat.createAudioFormat(mime,format.sampleRate,format.channels);
            config.setInteger(MediaFormat.KEY_BIT_RATE,format.bitRate);
            config.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE,format.sampleRate/10*bytesPerFrame);
            config.setInteger(MediaFormat.KEY_PCM_ENCODING,AudioFormat.ENCODING_PCM_16BIT);
            if(container!=CaptureFormat.AMR)config.setInteger(MediaFormat.KEY_AAC_PROFILE,MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            codec=MediaCodec.createEncoderByType(mime);codec.configure(config,null,null,MediaCodec.CONFIGURE_FLAG_ENCODE);codec.start();codecStarted=true;
            if(container==CaptureFormat.M4A)muxer=new MediaMuxer(descriptor.getFileDescriptor(),MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            else{output=new ParcelFileDescriptor.AutoCloseOutputStream(ParcelFileDescriptor.dup(descriptor.getFileDescriptor()));if(container==CaptureFormat.AMR)output.write("#!AMR\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII));}
        }catch(Exception e){abort();throw new IOException("无法初始化 "+format.label+" 编码器",e);}
    }
    public void write(short[] pcm,int length)throws IOException{
        if(finished)throw new IOException("录音文件已关闭");
        if(length<0||length>pcm.length||length%format.channels!=0)throw new IOException("音频数据没有对齐到完整帧");
        if(container==CaptureFormat.WAV){if(pcmBytes.length<length*2)pcmBytes=new byte[length*2];for(int i=0;i<length;i++){pcmBytes[2*i]=(byte)pcm[i];pcmBytes[2*i+1]=(byte)(pcm[i]>>8);}output.write(pcmBytes,0,length*2);bytes+=length*2;frames+=length/format.channels;return;}
        int offset=0;long deadline=SystemClock.elapsedRealtime()+800;
        while(offset<length){int index=codec.dequeueInputBuffer(10000);if(index<0){drain(false);if(SystemClock.elapsedRealtime()>deadline)throw new IOException("音频编码器输入超时");continue;}
            ByteBuffer input=codec.getInputBuffer(index);
            if(input==null)throw new IOException("编码器输入不可用");
            input.clear();
            input.order(ByteOrder.LITTLE_ENDIAN);
            int frameCount=Math.min((length-offset)/format.channels,input.remaining()/bytesPerFrame);
            if(frameCount<1)throw new IOException("音频编码器输入缓冲过小");
            int sampleCount=frameCount*format.channels;
            for(int i=0;i<sampleCount;i++)input.putShort(pcm[offset+i]);
            codec.queueInputBuffer(index,0,frameCount*bytesPerFrame,presentationTimeUs(),0);
            frames+=frameCount;
            offset+=sampleCount;
            drain(false);
        }
    }
    private void drain(boolean wait)throws IOException{
        long deadline=SystemClock.elapsedRealtime()+(wait?1800:800);
        while(!eos){if(SystemClock.elapsedRealtime()>deadline)throw new IOException("音频编码器输出超时");int index=codec.dequeueOutputBuffer(info,wait?10000:0);
            if(index==MediaCodec.INFO_TRY_AGAIN_LATER){if(!wait)return;if(SystemClock.elapsedRealtime()>deadline)throw new IOException("音频编码器结束超时");continue;}
            if(index==MediaCodec.INFO_OUTPUT_FORMAT_CHANGED){
                MediaFormat encoded=codec.getOutputFormat();
                if(format.channels==2&&(encoded.getInteger(MediaFormat.KEY_CHANNEL_COUNT,0)!=2
                        ||encoded.getInteger(MediaFormat.KEY_SAMPLE_RATE,0)!=format.sampleRate)){
                    throw new IOException("编码器未提供 48 kHz 双声道录音");
                }
                if(muxer!=null){if(muxerStarted)throw new IOException("编码格式意外变化");track=muxer.addTrack(encoded);muxer.start();muxerStarted=true;}
                continue;
            }
            if(index<0)continue;
            try{ByteBuffer data=codec.getOutputBuffer(index);boolean config=(info.flags&MediaCodec.BUFFER_FLAG_CODEC_CONFIG)!=0;
                if(info.size>0&&!config){if(data==null)throw new IOException("编码器输出不可用");data.position(info.offset);data.limit(info.offset+info.size);
                    if(muxer!=null){if(!muxerStarted)throw new IOException("M4A 容器未初始化");muxer.writeSampleData(track,data,info);}
                    else{if(container==CaptureFormat.AAC)output.write(AdtsHeader.forFrame(info.size,format.sampleRate,format.channels));byte[] payload=new byte[info.size];data.get(payload);output.write(payload);}bytes+=info.size;
                }
                eos=(info.flags&MediaCodec.BUFFER_FLAG_END_OF_STREAM)!=0;
            }finally{codec.releaseOutputBuffer(index,false);}
            if(SystemClock.elapsedRealtime()>deadline&&!eos)throw new IOException("音频编码器输出超时");
        }
    }
    public void finish()throws IOException{
        if(finished)return;
        try{
            if(container==CaptureFormat.WAV){FileChannel channel=output.getChannel();channel.position(0);ByteBuffer header=ByteBuffer.wrap(WavHeader.pcm16(bytes,format.sampleRate,format.channels));while(header.hasRemaining())channel.write(header);output.flush();}
            else{long deadline=SystemClock.elapsedRealtime()+800;int index;while((index=codec.dequeueInputBuffer(10000))<0){drain(false);if(SystemClock.elapsedRealtime()>deadline)throw new IOException("无法结束音频编码");}codec.queueInputBuffer(index,0,0,presentationTimeUs(),MediaCodec.BUFFER_FLAG_END_OF_STREAM);drain(true);if(bytes==0)throw new IOException("片段过短，编码器未生成音频");if(muxer!=null&&muxerStarted){muxer.stop();muxerStarted=false;}if(output!=null)output.flush();}
        }finally{finished=true;abort();}
    }
    public long writtenBytes(){long size=descriptor.getStatSize();return Math.max(bytes,size);}
    private long presentationTimeUs(){return frames*1_000_000/format.sampleRate;}
    public long durationMs(){return presentationTimeUs()/1000;}
    public void abort(){if(codec!=null){try{if(codecStarted)codec.stop();}catch(Exception ignored){}try{codec.release();}catch(Exception ignored){}codec=null;}if(muxer!=null){try{muxer.release();}catch(Exception ignored){}muxer=null;}if(output!=null){try{output.close();}catch(IOException ignored){}output=null;}}
}
