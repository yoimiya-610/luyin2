package cn.luyin.player;

import java.nio.*;
import java.nio.charset.StandardCharsets;

public final class WavHeader {
    public static byte[] pcm16(long dataBytes,int sampleRate,int channels){
        if(dataBytes<0||dataBytes>0xffffffffL-36||sampleRate<1||channels<1||channels>2||dataBytes%(channels*2)!=0)throw new IllegalArgumentException("无效 WAV 参数");
        ByteBuffer b=ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
        b.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt((int)(36+dataBytes)).put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16).putShort((short)1).putShort((short)channels).putInt(sampleRate).putInt(sampleRate*channels*2).putShort((short)(channels*2)).putShort((short)16).put("data".getBytes(StandardCharsets.US_ASCII)).putInt((int)dataBytes);return b.array();
    }
    private WavHeader(){}
    /** Accept only our canonical PCM header, including a partially committed length pair. */
    static long checkedPayload(byte[] header,long size,int sampleRate,int channels){
        if(header.length!=44||size<44)throw new IllegalArgumentException("WAV 文件头不完整");
        long bytes=size-44;
        bytes-=bytes%(channels*2);
        byte[] expected=pcm16(bytes,sampleRate,channels);
        ByteBuffer view=ByteBuffer.wrap(header.clone()).order(ByteOrder.LITTLE_ENDIAN);
        if(view.getInt(4)==36)view.putInt(4,(int)(bytes+36));
        if(view.getInt(40)==0)view.putInt(40,(int)bytes);
        if(!java.util.Arrays.equals(view.array(),expected))throw new IllegalArgumentException("WAV 文件头不匹配");
        return bytes;
    }
}
