package cn.luyin.player;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import java.io.*;
import java.nio.ByteBuffer;
import java.util.Arrays;

/** Store AAC-LC access units first. MP4 needs a final index, so it is only a publish target. */
final class M4aStaging {
    private static final int SAMPLES_PER_FRAME=1024;
    private M4aStaging(){}

    interface FrameWriter { void write(byte[] frame,int size,long timeUs) throws IOException; }

    /** Only an incomplete final frame may be discarded after process death. */
    static long readFrames(InputStream input,CaptureFormat format,FrameWriter output) throws IOException {
        byte[] header=new byte[7],frame=new byte[8191];
        DataInputStream data=new DataInputStream(input);
        long frames=0;
        while(true){
            int size;
            try{
                data.readFully(header);
                size=(((header[3]&3)<<11)|((header[4]&255)<<3)|((header[5]&255)>>5))-header.length;
                if(size<1||!Arrays.equals(header,AdtsHeader.forFrame(size,format.sampleRate,format.channels)))
                    throw new IOException("AAC 暂存帧不匹配");
                data.readFully(frame,0,size);
            }catch(EOFException tail){break;}
            output.write(frame,size,frames*SAMPLES_PER_FRAME*1_000_000L/format.sampleRate);
            frames++;
        }
        if(frames==0)throw new IOException("没有完整的 AAC 音频帧");
        return frames*SAMPLES_PER_FRAME*1000L/format.sampleRate;
    }

    static long pack(File source,FileDescriptor destination,CaptureFormat format) throws IOException {
        // The source is kept until both the media provider and library have committed.
        try(InputStream input=new BufferedInputStream(new FileInputStream(source),65536)){
            MediaFormat track=MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC,format.sampleRate,format.channels);
            track.setInteger(MediaFormat.KEY_BIT_RATE,format.bitRate);
            track.setByteBuffer("csd-0",ByteBuffer.wrap(AdtsHeader.audioSpecificConfig(format.sampleRate,format.channels)));
            MediaMuxer muxer=new MediaMuxer(destination,MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            try{
                int index=muxer.addTrack(track);
                muxer.start();
                MediaCodec.BufferInfo info=new MediaCodec.BufferInfo();
                ByteBuffer buffer=ByteBuffer.allocateDirect(8191);
                long duration=readFrames(input,format,(frame,size,timeUs)->{
                    buffer.clear();buffer.put(frame,0,size);buffer.flip();
                    info.set(0,size,timeUs,MediaCodec.BUFFER_FLAG_KEY_FRAME);
                    muxer.writeSampleData(index,buffer,info);
                });
                muxer.stop();
                return duration;
            }finally{muxer.release();}
        }
    }
}
