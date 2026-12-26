package cn.luyin.player;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import java.io.*;
import java.security.MessageDigest;
import java.util.*;
import org.json.*;

/** A private import belongs to an immutable directory ID. Only its leaf name changes. */
final class ImportStore {
    static final Object LOCK=new Object();
    static final String VERIFIED="privateImportsVerified170";
    private static final String BLOCKED="unverifiedImports";
    private static final java.util.regex.Pattern DIRECTORY_ID=java.util.regex.Pattern.compile("[a-f0-9-]{36}");
    private final SharedPreferences prefs;
    private final File root;

    ImportStore(Context context,SharedPreferences prefs){
        this.prefs=prefs;
        root=new File(context.getFilesDir(),"recordings");
    }
    File root() throws IOException {
        if(!root.isDirectory()&&!root.mkdirs()&&!root.isDirectory())throw new IOException("无法创建导入目录");
        return root;
    }
    File allocate(String leaf) throws IOException {
        File directory=new File(root(),UUID.randomUUID().toString());
        if(!directory.mkdir())throw new IOException("无法创建导入录音目录");
        return new File(directory,leaf);
    }
    private String owner(File file){
        File dir=file.getParentFile();
        if(dir==null||!root.equals(dir.getParentFile())||!DIRECTORY_ID.matcher(dir.getName()).matches())return null;
        return dir.getName();
    }
    boolean legacy(File file){return root.equals(file.getParentFile());}
    private boolean legacy(String uri){return uri.startsWith("file:")&&legacy(file(uri));}
    private static File file(String uri){return new File(Uri.parse(uri).getPath());}
    private static String uri(File file){return Uri.fromFile(file).toString();}
    private static String dated(long date){return "legacyImportDate:"+date;}

    String resolve(String value,long date){
        if(!managed(value))return value;
        File original=file(value);
        if(legacy(original)&&date>0)value=prefs.getString(dated(date),value);
        // In 1.6.9 a rename could leave multiple links to the same *reused* leaf.
        // The migration flattens those links. Never follow names outside an owner's directory.
        if(legacy(value))value=prefs.getString("uri:"+value,value);
        if(!managed(value))return uri(original);
        File current=file(value);
        String id=owner(current);
        if(id==null)return value;
        String leaf=prefs.getString("leaf:"+id,null);
        if(leaf==null||!new File(leaf).getName().equals(leaf))return value;
        return uri(new File(current.getParentFile(),leaf));
    }

    boolean managed(String value){
        if(!value.startsWith("file:"))return false;
        File candidate=file(value);
        return legacy(candidate)||owner(candidate)!=null;
    }
    boolean blocked(String value,long date){
        if(!managed(value))return false;
        Set<String> blocked=prefs.getStringSet(BLOCKED,Collections.emptySet());
        return blocked.contains(value)||(date>0&&legacy(value)&&blocked.contains(dated(date)));
    }
    void bind(SharedPreferences.Editor edit,File destination){
        String id=owner(destination);
        if(id!=null)edit.putString("leaf:"+id,destination.getName());
    }
    void register(SharedPreferences.Editor edit,File destination,String hash){
        bind(edit,destination);
        edit.putString("digest:"+owner(destination),hash);
    }

    void forgetDeleted(SharedPreferences.Editor edit,Set<String> removed){
        for(Map.Entry<String,?> entry:prefs.getAll().entrySet()){
            if(entry.getKey().startsWith("hash:")&&removed.contains(entry.getValue()))edit.remove(entry.getKey());
        }
        for(String uri:removed)if(managed(uri)){
            File file=file(uri);
            String id=owner(file);
            if(id!=null&&!file.exists()){
                edit.remove("digest:"+id);
                file.getParentFile().delete(); // only if empty
            }
        }
    }

    static String hex(byte[] digest){
        StringBuilder text=new StringBuilder(64);
        for(byte b:digest)text.append(Character.forDigit((b>>4)&15,16)).append(Character.forDigit(b&15,16));
        return text.toString();
    }
    private static String digest(File file) throws IOException {
        MessageDigest d;
        try{d=MessageDigest.getInstance("SHA-256");}
        catch(java.security.NoSuchAlgorithmException impossible){throw new AssertionError(impossible);}
        byte[] buffer=new byte[65536];
        try(InputStream input=new FileInputStream(file)){
            int n;while((n=input.read(buffer))!=-1)d.update(buffer,0,n);
        }
        return hex(d.digest());
    }

    /** Check the actual bytes as well as the index. Never deduplicate by path alone. */
    String duplicate(String hash,long size) throws IOException {
        String target=prefs.getString("hash:"+hash,null);
        if(target==null)return null;
        if(managed(target)){
            target=resolve(target,0);
            File file=file(target);
            if(!blocked(target,0)&&file.isFile()&&file.length()==size&&hash.equals(digest(file)))return target;
        }
        // A stale reverse lookup must not return another recording or duplicate a valid copy.
        for(Map.Entry<String,?> entry:prefs.getAll().entrySet()){
            if(!entry.getKey().startsWith("digest:")||!hash.equals(entry.getValue()))continue;
            String id=entry.getKey().substring(7);
            File file=new File(new File(root,id),prefs.getString("leaf:"+id,""));
            if(id.equals(owner(file))&&file.isFile()&&file.length()==size&&hash.equals(digest(file))){
                prefs.edit().putString("hash:"+hash,uri(file)).apply();
                return uri(file);
            }
        }
        return null;
    }

    boolean needsVerification(){
        return !prefs.getBoolean(VERIFIED,false)&&prefs.getString("imports","[]").contains("recordings");
    }
    boolean hasUnresolvedReferences(){
        return !prefs.getStringSet(BLOCKED,Collections.emptySet()).isEmpty();
    }

    /** One-time 1.6.9 repair. Read audio on a worker before exposing old redirects to the UI.
     * Do not rename, move or delete any legacy file during the repair. */
    void verifyLegacy() throws IOException {
        synchronized(LOCK){
            if(!needsVerification())return;
            File[] files=root().listFiles(f->f.isFile()&&f.getName().endsWith(".audio"));
            if(files==null)throw new IOException("无法检查导入录音");
            Map<String,String> actual=new HashMap<>(),expected=new HashMap<>();
            for(File f:files)actual.put(digest(f),uri(f));
            Map<String,?> old=prefs.getAll();
            SharedPreferences.Editor edit=prefs.edit();
            Set<String> hidden=new HashSet<>(prefs.getStringSet("hidden",Collections.emptySet()));
            Set<String> blocked=new HashSet<>();
            for(Map.Entry<String,?> entry:old.entrySet()){
                if(!entry.getKey().startsWith("hash:")||!(entry.getValue() instanceof String))continue;
                String source=(String)entry.getValue();
                if(!legacy(source))continue;
                String hash=entry.getKey().substring(5);
                expected.put(source,hash);
                String found=actual.get(hash);
                if(found==null){
                    // Stale hash for a deletion, or a file whose contents no longer match.
                    edit.remove(entry.getKey()).remove("uri:"+source);
                }else{
                    edit.putString(entry.getKey(),found);
                    if(!source.equals(found))edit.putString("uri:"+source,found);
                }
            }
            // A real leaf takes precedence over a stale redirect with that leaf's old name.
            Set<String> physical=new HashSet<>(actual.values()),verifiedFiles=new HashSet<>();
            for(String target:physical)edit.remove("uri:"+target);
            for(String hash:expected.values())if(actual.containsKey(hash))verifiedFiles.add(actual.get(hash));
            Map<Long,String> byDate=new HashMap<>();
            Set<Long> ambiguous=new HashSet<>();
            Set<String> indexed=new HashSet<>();
            try{
                JSONArray rows=new JSONArray(prefs.getString("imports","[]"));
                Map<String,Integer> uses=new HashMap<>();
                for(int i=0;i<rows.length();i++)uses.merge(rows.getJSONObject(i).getString("uri"),1,Integer::sum);
                for(int i=0;i<rows.length();i++){
                    Recording row=Recording.from(rows.getJSONObject(i));
                    if(!legacy(row.uri))continue;
                    String hash=expected.get(row.uri);
                    String target=hash==null?null:actual.get(hash);
                    if(hash==null){
                        // Some old saves already stored the final filename instead of the hash.
                        String candidate=physical.contains(row.uri)?row.uri:prefs.getString("uri:"+row.uri,row.uri);
                        if(uses.get(row.uri)>1){
                            // Both rows became the same URI in 1.6.9. Neither old reference is
                            // safe to send/delete. Rebuild distinct entries from their verified
                            // files below, without guessing which old timestamp belonged to each.
                            if(row.date>0)blocked.add(dated(row.date));
                            else blocked.add(row.uri);
                            continue;
                        }
                        if(physical.contains(candidate)&&(expected.isEmpty()||verifiedFiles.contains(candidate)))
                            target=candidate;
                    }
                    if(target==null){
                        blocked.add(row.uri);
                        if(row.date>0)blocked.add(dated(row.date));
                        continue;
                    }
                    indexed.add(target);
                    if(row.date>0){
                        String previous=byDate.put(row.date,target);
                        if(previous!=null&&!previous.equals(target))ambiguous.add(row.date);
                    }
                    if(hidden.contains(target)&&!row.uri.equals(target)){
                        for(Map.Entry<String,String> older:expected.entrySet()){
                            // Only undo a tombstone inherited from a different, deleted import.
                            if(!older.getKey().equals(row.uri)&&!actual.containsKey(older.getValue())
                                    &&target.equals(old.get("uri:"+older.getKey())))hidden.remove(target);
                        }
                    }
                }
                for(Map.Entry<String,String> known:expected.entrySet()){
                    String verified=actual.get(known.getValue());
                    if(verified==null||!indexed.add(verified))continue;
                    // Never infer content from a reused name. Only a byte-matched import
                    // gets a replacement catalog entry. Old unresolved references stay blocked.
                    String title=prefs.getString("name:"+verified,file(verified).getName());
                    String source=prefs.getString("source:"+verified,SourceRules.OTHER);
                    rows.put(new Recording(known.getKey(),title,"应用内导入副本",source,0,0).json());
                }
                edit.putString("imports",rows.toString());
            }catch(JSONException e){throw new IOException("旧版导入记录暂时无法读取",e);}
            for(Map.Entry<Long,String> e:byDate.entrySet())
                if(!ambiguous.contains(e.getKey()))edit.putString(dated(e.getKey()),e.getValue());
            if(!edit.putStringSet("hidden",hidden).putStringSet(BLOCKED,blocked).putBoolean(VERIFIED,true).commit())
                throw new IOException("导入录音核对结果无法保存");
        }
    }
}
