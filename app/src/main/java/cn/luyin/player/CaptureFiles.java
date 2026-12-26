package cn.luyin.player;

import android.content.*;
import android.database.Cursor;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.os.storage.StorageManager;
import android.provider.MediaStore;
import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;

/** All work here runs off the UI thread. No metadata failure is a request to delete audio. */
final class CaptureFiles {
    private CaptureFiles(){}

    static Uri create(Context context,String name,CaptureFormat format) throws IOException {
        ContentValues values=new ContentValues();
        values.put(MediaStore.Audio.Media.DISPLAY_NAME,name+"."+format.extension);
        values.put(MediaStore.Audio.Media.MIME_TYPE,format.mime);
        values.put(MediaStore.Audio.Media.RELATIVE_PATH,Library.recordingPath());
        values.put(MediaStore.Audio.Media.IS_PENDING,1);
        Uri uri=context.getContentResolver().insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,values);
        if(uri==null)throw new IOException("无法创建录音文件");
        return uri;
    }

    static void publish(Context context,Recording row) throws IOException {
        ContentValues values=new ContentValues();
        values.put(MediaStore.Audio.Media.IS_PENDING,0);
        values.put(MediaStore.Audio.Media.DURATION,row.duration);
        if(context.getContentResolver().update(Uri.parse(row.uri),values,null,null)<1)
            throw new IOException("系统媒体库暂时无法保存录音");
    }

    static ParcelFileDescriptor open(Context context,Uri uri,String mode) throws IOException {
        ParcelFileDescriptor fd=context.getContentResolver().openFileDescriptor(uri,mode);
        if(fd==null)throw new IOException("录音文件暂时无法打开");
        return fd;
    }

    static long validate(Context context,CaptureJournal s,long finalizedMs) throws IOException {
        if("pending".equals(s.state))restoreExpiredBackup(context,s);
        Uri uri=Uri.parse(s.active.uri);
        if(s.format.container==CaptureFormat.WAV)return wav(context,uri,s.format);

        File stage=s.stage(context);
        if(stage!=null&&stage.isFile()&&stage.length()>0){
            // Only 1.7+ creates a staging ID. Never replace an unrecognized or published file.
            boolean pending;
            try(Cursor c=context.getContentResolver().query(uri,new String[]{MediaStore.Audio.Media.IS_PENDING},null,null,null)){
                if(c==null)throw new IOException("暂时无法查询录音");
                if(!c.moveToFirst()){
                    // Android may expire pending MediaStore items. The private AAC stream survives.
                    if(!missing(context,uri))throw new IOException("录音索引暂不可用");
                    uri=create(context,s.active.name,s.format);
                    s.active.uri=uri.toString();s.ledger.active=s.active.uri;s.write(context);
                    pending=true;
                }else pending=c.getInt(c.getColumnIndexOrThrow(MediaStore.Audio.Media.IS_PENDING))==1;
            }
            if(pending){
                long expected;
                try(ParcelFileDescriptor fd=open(context,uri,"rw")){
                    expected=M4aStaging.pack(stage,fd.getFileDescriptor(),s.format);
                }
                long actual=duration(context,uri);
                if(Math.abs(actual-expected)>100)throw new IOException("M4A 封装不完整");
                return actual;
            }
        }
        try{return duration(context,uri);}
        catch(IOException unavailable){
            // Some providers expose no duration for elementary AAC/AMR streams. Only use
            // a live encoder's count when end-of-stream was acknowledged and bytes exist.
            if(finalizedMs>0&&s.format.container!=CaptureFormat.M4A){
                try(ParcelFileDescriptor fd=open(context,uri,"r")){
                    if(fd.getStatSize()>7)return finalizedMs;
                }
            }
            throw unavailable;
        }
    }

    private static boolean missing(Context context,Uri uri) throws IOException {
        try(ParcelFileDescriptor ignored=open(context,uri,"r")){return false;}
        catch(FileNotFoundException e){return true;}
    }

    private static void restoreExpiredBackup(Context context,CaptureJournal s) throws IOException {
        File copy=backup(context,s);
        if(!copy.isFile())return;
        Uri original=Uri.parse(s.active.uri);
        try(Cursor c=context.getContentResolver().query(original,new String[]{"_id"},null,null,null)){
            if(c==null||c.moveToFirst())return;
        }
        if(!missing(context,original))return;
        // Validate before allocating another media item. In particular, do not generate
        // a new broken MP4 on every launch for a 1.6.9 recording without its final index.
        if(s.format.container==CaptureFormat.WAV)wav(context,Uri.fromFile(copy),s.format);
        else duration(context,Uri.fromFile(copy));
        Uri replacement=create(context,s.active.name,s.format);
        try(InputStream in=new FileInputStream(copy);
            OutputStream out=context.getContentResolver().openOutputStream(replacement,"w")){
            if(ExportFiles.copy(in,out)!=copy.length())throw new IOException("备份未写入完整");
        }
        s.active.uri=replacement.toString();s.ledger.active=s.active.uri;
        s.write(context);
    }

    private static long duration(Context context,Uri uri) throws IOException {
        MediaMetadataRetriever reader=new MediaMetadataRetriever();
        try{
            reader.setDataSource(context,uri);
            long value=Long.parseLong(reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION));
            if(value>0)return value;
        }catch(RuntimeException e){throw new IOException("暂时无法读取录音时长",e);}
        finally{try{reader.release();}catch(Exception ignored){}}
        throw new IOException("录音尚未完成封装");
    }

    private static long wav(Context context,Uri uri,CaptureFormat format) throws IOException {
        for(int attempt=0;attempt<2;attempt++){
            byte[] header=new byte[44];
            long size,bytes;
            try(ParcelFileDescriptor.AutoCloseInputStream stream=new ParcelFileDescriptor.AutoCloseInputStream(open(context,uri,"r"))){
                new DataInputStream(stream).readFully(header);
                FileChannel channel=stream.getChannel();
                size=channel.size();
                try{bytes=WavHeader.checkedPayload(header,size,format.sampleRate,format.channels);}
                catch(IllegalArgumentException e){throw new IOException(e.getMessage(),e);}
                if(bytes==0)throw new IOException("没有完整的 PCM 音频帧");
                channel.position(44+bytes-1);
                if(stream.read()<0)throw new IOException("WAV 数据不完整");
            }
            byte[] expected=WavHeader.pcm16(bytes,format.sampleRate,format.channels);
            if(Arrays.equals(header,expected))return Math.max(1,bytes*1000/(format.channels*2L*format.sampleRate));
            if(attempt>0)break;
            // Our PCM layout has fixed offsets. Never truncate, copy or rewrite sample data.
            try(ParcelFileDescriptor.AutoCloseOutputStream stream=new ParcelFileDescriptor.AutoCloseOutputStream(open(context,uri,"rw"))){
                FileChannel channel=stream.getChannel();
                if(channel.size()!=size)throw new IOException("WAV 文件仍在变化");
                for(int offset:new int[]{4,40}){
                    channel.position(offset);
                    stream.write(expected,offset,4);
                }
                channel.force(true);
            }
        }
        throw new IOException("WAV 文件头未能写入");
    }

    // An unfinished legacy MP4 can be unreadable even when its audio payload exists.
    // Keep an app-private copy beyond the system's pending-item expiration window.
    static File backup(Context context,CaptureJournal s){
        String key=s.id+"/"+s.active.date;
        return new File(context.getNoBackupFilesDir(),UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8))+"."+s.format.extension);
    }
    static void preserve(Context context,CaptureJournal s){
        if(s.active==null)return;
        File temp=null;
        try{
            File stage=s.stage(context);
            if(stage!=null&&stage.length()>0)return;
            File backup=backup(context,s);
            if(backup.isFile())return;
            Uri uri=Uri.parse(s.active.uri);
            try(ParcelFileDescriptor.AutoCloseInputStream input=new ParcelFileDescriptor.AutoCloseInputStream(open(context,uri,"r"))){
                long bytes=input.getChannel().size();
                if(bytes<=0)return;
                StorageManager storage=context.getSystemService(StorageManager.class);
                if(storage!=null){
                    try{
                        long available=storage.getAllocatableBytes(storage.getUuidForPath(context.getNoBackupFilesDir()));
                        if(available>0&&available<bytes+65536)return;
                    }catch(IOException|RuntimeException unavailable){/* Try the actual copy instead. */}
                }
                temp=File.createTempFile("capture-",".part",context.getNoBackupFilesDir());
                try(FileOutputStream output=new FileOutputStream(temp)){ExportFiles.copy(input,output);output.getFD().sync();}
                if(temp.length()==bytes&&temp.renameTo(backup))temp=null;
            }
        }catch(Exception ignored){/* The journal still holds the original URI for retry. */}
        finally{if(temp!=null)temp.delete();}
    }
}
