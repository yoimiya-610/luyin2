package cn.luyin.player;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.*;
import java.io.File;
import java.io.IOException;
import java.util.*;

/** Synchronous checkpoints. A new session must never overwrite an unfinished one. */
public final class CaptureJournal {
    private static final String CURRENT="journal", PENDING="pending";
    public String id=UUID.randomUUID().toString(),title="",state="paused",message="";
    public CaptureFormat format=CaptureFormat.M4A;
    public long created=System.currentTimeMillis(),activeSince=0,total=0;
    public Recording active;
    public final List<Recording> rows=new ArrayList<>();
    public final SegmentLedger ledger=new SegmentLedger();
    // New M4A segments are staged as independently readable AAC frames until publication.
    String stageId="";
    private boolean archived;

    File stage(Context context) throws IOException {
        if(stageId.isEmpty())return null;
        if(!stageId.matches("[a-f0-9-]{36}")||format.container!=CaptureFormat.M4A)
            throw new IOException("录音暂存信息无效");
        return new File(context.getNoBackupFilesDir(),stageId+".aac");
    }

    public JSONObject json() throws JSONException {
        JSONArray items=new JSONArray();for(Recording r:rows)items.put(r.json());
        return new JSONObject().put("id",id).put("title",title).put("state",state).put("message",message)
            .put("format",format.name()).put("created",created).put("activeSince",activeSince).put("total",total).put("rows",items)
            .put("stageId",stageId).put("active",active==null?JSONObject.NULL:active.json());
    }

    private static SharedPreferences prefs(Context context){return context.getSharedPreferences("capture",0);}
    static Set<String> pending(Context context){
        return new HashSet<>(prefs(context).getStringSet(PENDING,Collections.emptySet()));
    }
    private String encode() throws IOException {
        try{return json().toString();}catch(JSONException e){throw new IOException(e);}
    }
    private static void commit(SharedPreferences.Editor edit) throws IOException {
        if(!edit.commit())throw new IOException("无法保存录音会话，请检查剩余空间");
    }

    // Called while holding the recovery lock. Move the previous checkpoint and install the
    // new one with a single disk commit, even if the earlier recording could not be opened.
    void beginSession(Context context) throws IOException {
        SharedPreferences store=prefs(context);
        SharedPreferences.Editor edit=store.edit();
        String previous=store.getString(CURRENT,null);
        if(previous!=null){
            CaptureJournal old=decode(context,previous);
            if(old==null)throw new IOException("上次录音记录无法读取，已保留原记录");
            if(!"finished".equals(old.state)){
                Set<String> ids=pending(context);
                ids.add(old.id);
                edit.putStringSet(PENDING,ids).putString("retry:"+old.id,previous);
            }
        }
        commit(edit.putString(CURRENT,encode()));
    }

    public void write(Context context) throws IOException {
        SharedPreferences.Editor edit=prefs(context).edit();
        if(!archived)edit.putString(CURRENT,encode());
        else if("finished".equals(state)){
            Set<String> ids=pending(context);
            ids.remove(id);
            edit.putStringSet(PENDING,ids).remove("retry:"+id);
        }else edit.putString("retry:"+id,encode());
        commit(edit);
    }

    static CaptureJournal archived(Context context,String id){
        CaptureJournal s=decode(context,prefs(context).getString("retry:"+id,null));
        if(s!=null)s.archived=true;
        return s;
    }
    public static CaptureJournal read(Context context) {
        return decode(context,prefs(context).getString(CURRENT,null));
    }
    private static CaptureJournal decode(Context context,String value){
        if(value==null)return null;
        try{
            JSONObject j=new JSONObject(value);
            CaptureJournal s=new CaptureJournal();
            s.id=j.getString("id");s.title=j.getString("title");s.state=j.getString("state");
            s.message=j.optString("message");s.created=j.getLong("created");s.activeSince=j.optLong("activeSince");
            s.format=CaptureFormat.from(j.optString("format","M4A"));s.stageId=j.optString("stageId","");
            Library library=new Library(context);
            JSONArray a=j.getJSONArray("rows");
            Set<String> seen=new HashSet<>();
            for(int i=0;i<a.length();i++){
                Recording r=library.resolve(Recording.from(a.getJSONObject(i)));
                if(!library.isHidden(r.uri)&&seen.add(r.uri)){
                    s.rows.add(r);s.ledger.saved.add(r.uri);s.total+=r.duration;
                }
            }
            if(!j.isNull("active")){s.active=Recording.from(j.getJSONObject("active"));s.ledger.begin(s.active.uri);}
            s.ledger.finished=s.state.equals("finished");return s;
        }catch(JSONException e){return null;}
    }
}
