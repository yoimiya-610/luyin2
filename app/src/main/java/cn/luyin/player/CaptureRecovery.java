package cn.luyin.player;

import android.content.Context;
import android.net.Uri;
import java.io.File;
import java.io.IOException;
import java.util.*;

/** The same commit order is used by pause, finish, automatic splitting and crash recovery. */
final class CaptureRecovery {
    private CaptureRecovery(){}

    static synchronized void begin(Context context,CaptureJournal session) throws IOException {
        session.beginSession(context);
    }

    static void commitActive(Context context,CaptureJournal session,long finalizedMs) throws IOException {
        Recording row=session.active;
        if(row==null)return;
        Library library=new Library(context);
        File stage=session.stage(context);
        File backup=CaptureFiles.backup(context,session);
        if(!library.isHidden(row.uri)){
            row.duration=0; // A live timer value is not proof of a playable saved file.
            row.duration=CaptureFiles.validate(context,session,finalizedMs);
            session.write(context);
            CaptureFiles.publish(context,row);
            library.addOwned(row);
            if(!session.ledger.saved.contains(row.uri)){
                session.rows.add(row);
                session.total+=row.duration;
            }
            session.ledger.complete(true);
        }else session.ledger.complete(false);
        session.active=null;session.activeSince=0;session.stageId="";
        session.write(context);
        if(stage!=null)stage.delete();
        if(backup.exists())backup.delete();
    }

    static void refreshRows(Context context,CaptureJournal session){
        Library library=new Library(context);
        session.rows.removeIf(row->library.isHidden(library.resolve(row).uri));
        session.ledger.saved.clear();session.total=0;
        for(Recording row:session.rows){session.ledger.saved.add(row.uri);session.total+=row.duration;}
    }

    static void finish(Context context,CaptureJournal session,String message) throws IOException {
        if(session.active!=null)throw new IOException("还有片段等待保存");
        refreshRows(context,session);
        if(!session.rows.isEmpty())
            new Library(context).putCapturePreset(new Preset(session.id,session.title,session.created,session.rows));
        session.ledger.finish();
        session.state="finished";
        session.message=message.isEmpty()?(session.rows.isEmpty()?"录音已结束，没有可保存的有效片段":
            "已保存 "+session.rows.size()+" 段录音，并生成预设队列"):message;
        session.write(context);
    }

    static void defer(Context context,CaptureJournal session,Exception cause){
        session.state="pending";
        if(cause instanceof SecurityException||cause instanceof java.io.FileNotFoundException)
            session.message="暂时无法访问录音，请稍后重试";
        else if(session.active==null||session.active.duration>0)
            session.message="录音库或预设暂未更新，请重试";
        else if(session.format.container==CaptureFormat.M4A&&session.stageId.isEmpty())
            session.message="旧版 M4A 暂时无法读取，可先备份原始文件";
        else session.message="录音暂未保存，请检查存储空间后重试";
        session.activeSince=0;
        try{session.write(context);}catch(IOException ignored){/* Last active checkpoint remains recoverable. */}
        CaptureFiles.preserve(context,session);
    }

    private static void restore(Context context,CaptureJournal session) throws IOException {
        // Until 1.6.9, a row could be checkpointed just before either publication or indexing.
        Library library=new Library(context);
        Set<String> owned=new HashSet<>();
        for(Recording row:library.load("owned"))owned.add(row.uri);
        refreshRows(context,session);
        for(Recording row:session.rows){
            if(!owned.contains(row.uri)){
                CaptureFiles.publish(context,row);
                library.addOwned(row);
            }
        }
        commitActive(context,session,0);
        finish(context,session,"上次录音已恢复 "+session.rows.size()+" 段");
    }

    private static List<CaptureJournal> unfinished(Context context){
        List<CaptureJournal> sessions=new ArrayList<>();
        CaptureJournal current=CaptureJournal.read(context);
        if(current!=null&&!"finished".equals(current.state))sessions.add(current);
        for(String id:CaptureJournal.pending(context)){
            CaptureJournal archived=CaptureJournal.archived(context,id);
            if(archived!=null)sessions.add(archived);
        }
        return sessions;
    }

    @androidx.media3.common.util.UnstableApi
    static synchronized String recover(Context context){
        if(CaptureService.running)return "";
        int remaining=0,restored=0;
        List<CaptureJournal> sessions=unfinished(context);
        if(sessions.isEmpty())return "";
        for(CaptureJournal session:sessions){
            try{restore(context,session);restored+=session.rows.size();}
            catch(Exception unavailable){defer(context,session,unavailable);remaining++;}
        }
        return remaining>0?"还有 "+remaining+" 次录音待恢复，可在录音室重试":"已恢复 "+restored+" 段录音";
    }

    /** Let the user take a copy even if Android cannot parse a legacy interrupted recording. */
    static synchronized List<Recording> originals(Context context) throws IOException {
        List<Recording> result=new ArrayList<>();
        for(CaptureJournal session:unfinished(context)){
            if(!"pending".equals(session.state)||session.active==null)continue;
            Recording row=Recording.from(session.active.json());
            File stage=session.stage(context),copy=CaptureFiles.backup(context,session);
            if(stage!=null&&stage.length()>0){
                row.uri=Uri.fromFile(stage).toString();
                row.name+=".aac";
            }else{
                if(copy.isFile())row.uri=Uri.fromFile(copy).toString();
                row.name+="."+session.format.extension;
            }
            result.add(row);
        }
        return result;
    }
}
