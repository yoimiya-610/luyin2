package cn.luyin.player;
import android.content.*;
import android.database.*;
import android.net.Uri;
import android.os.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.*;
import org.robolectric.shadows.*;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk={29,35},shadows=WindowsFileUri.class)
@androidx.media3.common.util.UnstableApi
public class ImportIdentityTest {
    Context app=RuntimeEnvironment.getApplication();
    Library lib=new Library(app);
    private final Uri test=Uri.parse("content://local.review/");
    // Robolectric changes cacheDir between tests, while FileProvider caches its root by authority.
    @After public void forgetShareRoot(){
        Map<?,?> cache=org.robolectric.util.ReflectionHelpers.getStaticField(androidx.core.content.FileProvider.class,"sCache");
        cache.remove(app.getPackageName()+".share");
    }

    @Before public void register() throws Exception {
        forgetShareRoot();
        for (String s:List.of("A","B")) {
            File f = new File(app.getCacheDir(),s);
            try (OutputStream out = new BufferedOutputStream(new FileOutputStream(f))) {
                out.write(WavHeader.pcm16(16000,8000,1));
                for(int i=0;i<8000;i++){
                    int n=(int)(Math.sin(2*Math.PI*(s.equals("A")?440:523.25)*i/8000)*12000);
                    out.write(n&0xff);out.write((n>>8)&0xff);
                }
            }
        }
        ContentProvider provider=new ContentProvider(){
            public boolean onCreate(){return true;}
            public Cursor query(Uri u,String[] p,String s,String[] a,String sort){
                MatrixCursor c=new MatrixCursor(new String[]{"_display_name"});
                c.addRow(new Object[]{u.getLastPathSegment()+".wav"});return c;
            }
            public String getType(Uri u){return "audio/wav";}
            public Uri insert(Uri u,ContentValues v){return u;}
            public int update(Uri u,ContentValues v,String s,String[] a){return 1;}
            public int delete(Uri u,String s,String[] a){return 1;}
            public ParcelFileDescriptor openFile(Uri u,String mode)throws FileNotFoundException{
                return ParcelFileDescriptor.open(new File(app.getCacheDir(),u.getLastPathSegment()),ParcelFileDescriptor.MODE_READ_ONLY);
            }
        };
        android.content.pm.ProviderInfo info=new android.content.pm.ProviderInfo();
        info.authority="local.review";info.applicationInfo=app.getApplicationInfo();
        provider.attachInfo(app,info);ShadowContentResolver.registerProviderInternal("local.review",provider);
    }
    private Recording imported(String id)throws Exception{return lib.importFile(Uri.withAppendedPath(test,id),SourceRules.OTHER);}

    private File file(Recording r){return new File(Uri.parse(r.uri).getPath());}
    private byte[] bytes(String id)throws Exception{return Files.readAllBytes(new File(app.getCacheDir(),id).toPath());}
    private String hash(String id)throws Exception{return ImportStore.hex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes(id)));}
    private void verify(Recording row,String id)throws Exception{
        assertTrue(file(row).isFile());
        assertArrayEquals(bytes(id),Files.readAllBytes(file(row).toPath()));
        assertEquals(row.uri,row.item().mediaId);
        Intent chooser=RecordingShare.prepare(app,List.of(row));
        Intent send=chooser.getParcelableExtra(Intent.EXTRA_INTENT);
        Uri stream=send.getParcelableExtra(Intent.EXTRA_STREAM);
        try(InputStream input=app.getContentResolver().openInputStream(stream)){
            assertArrayEquals(bytes(id),input.readAllBytes());
        }
    }
    @Test public void reusingNamesKeepsPlaybackSharingFoldersAndDeletionSeparate()throws Exception{
        Recording a=imported("A"),b=imported("B");
        FolderStore folders=new FolderStore(app);
        String fa=folders.create("甲").id,fb=folders.create("乙").id;
        folders.move(List.of(a),fa);folders.move(List.of(b),fb);
        lib.save("queue",List.of(a,b,a));
        lib.putPreset(new Preset("practice","练习",1,List.of(b,a)));
        Recording lesson=lib.renameFile(a,"lesson");
        Recording graduated=lib.renameFile(lesson,"graduated");
        Recording second=lib.renameFile(b,"lesson");
        assertNotEquals(file(lesson).getParent(),file(second).getParent());
        assertEquals(file(a).getParent(),file(graduated).getParent());
        Library restarted=new Library(app);
        List<Recording> visible=restarted.load("imports");
        assertEquals(2,visible.size());
        assertEquals("graduated",visible.get(0).name);assertEquals("lesson",visible.get(1).name);
        verify(visible.get(0),"A");verify(visible.get(1),"B");
        assertEquals(fa,folders.folderOf(graduated.uri));assertEquals(fb,folders.folderOf(second.uri));
        assertEquals(3,restarted.load("queue").size());
        verify(restarted.load("queue").get(1),"B");verify(restarted.presets().get(0).rows.get(1),"A");
        assertEquals(graduated.uri,imported("A").uri);
        assertEquals(second.uri,imported("B").uri);
        assertEquals(2,lib.load("imports").size());
        assertEquals(1,new RecordingDeletion(app).delete(List.of(b),false).removed.size());
        assertFalse(file(second).exists());
        verify(lib.load("imports").get(0),"A");
        assertEquals(2,lib.load("queue").size());
        assertEquals(1,lib.presets().get(0).rows.size());
        assertEquals(fa,folders.folderOf(graduated.uri));
    }
    @Test public void returningToOldNameAndSharingANameCannotFormARedirectCycle()throws Exception{
        Recording a=imported("A"),b=imported("B");
        Recording first=lib.renameFile(a,"lesson");
        Recording next=lib.renameFile(first,"graduated");
        Recording again=lib.renameFile(next,"lesson");
        Recording other=lib.renameFile(b,"lesson");
        assertEquals(first.uri,again.uri);
        assertNotEquals(again.uri,other.uri);
        assertEquals(again.uri,lib.resolve(next).uri);
        assertEquals(again.uri,lib.resolve(a).uri);
        verify(again,"A");verify(other,"B");
    }
    @Test public void deletingAnImportDoesNotHideItsReplacementOrPoisonReimport()throws Exception{
        Recording first=lib.renameFile(imported("A"),"lesson");
        new RecordingDeletion(app).delete(List.of(first),false);
        Recording second=lib.renameFile(imported("B"),"lesson");
        assertEquals(1,lib.load("imports").size());
        assertFalse(lib.isHidden(second.uri));
        Recording again=imported("A");
        assertNotEquals(first.uri,again.uri);assertNotEquals(second.uri,again.uri);
        verify(again,"A");verify(second,"B");
        assertEquals(2,lib.load("imports").size());
        new RecordingDeletion(app).delete(List.of(first),false);
        verify(again,"A");verify(second,"B");
    }
    @Test public void staleDedupEntryMustMatchActualBytes()throws Exception{
        Recording a=imported("A"),b=imported("B");
        String key="hash:"+hash("A");
        app.getSharedPreferences("library",0).edit().putString(key,b.uri).commit();
        Recording again=imported("A");
        assertEquals(a.uri,again.uri);assertEquals(2,lib.load("imports").size());
        assertNotEquals(b.uri,again.uri);
        verify(again,"A");verify(b,"B");verify(a,"A");
    }
    @Test public void hidingAndReimportingAFileRestoresTheSameIdentity()throws Exception{
        Recording a=lib.renameFile(imported("A"),"lesson");
        new RecordingDeletion(app).delete(List.of(a),true);
        assertTrue(lib.load("imports").isEmpty());
        assertEquals(a.uri,imported("A").uri);
        assertEquals(1,lib.load("imports").size());
    }

    private File legacy(String name){return new File(new File(app.getFilesDir(),"recordings"),name+".audio");}
    private String address(File f){return Uri.fromFile(f).toString();}
    private Recording legacyRow(String name,String id,long date){
        return new Recording(address(legacy(name)),id,"应用内导入副本",SourceRules.OTHER,1000,date);
    }
    private void seed169(boolean deleted)throws Exception{
        assertTrue(legacy("A").getParentFile().mkdirs());
        String ha=hash("A"),hb=hash("B");
        Recording a=legacyRow(ha,"A",101),b=legacyRow(hb,"B",102);
        String lesson=address(legacy("lesson")),graduated=address(legacy("graduated"));
        SharedPreferences.Editor edit=app.getSharedPreferences("library",0).edit()
            .putString("hash:"+ha,a.uri).putString("hash:"+hb,b.uri)
            .putString("uri:"+a.uri,deleted?lesson:graduated).putString("uri:"+b.uri,lesson)
            .putString("name:"+lesson,"lesson");
        Files.write(legacy("lesson").toPath(),bytes("B"));
        if(!deleted){
            Files.write(legacy("graduated").toPath(),bytes("A"));
            edit.putString("uri:"+lesson,graduated).putString("name:"+graduated,"graduated");
            lib.save("imports",List.of(a,b));
            lib.save("queue",List.of(legacyRow("lesson","A",101),legacyRow("lesson","B",102)));
            lib.putPreset(new Preset("p","练习",1,List.of(a,b)));
        }else{
            edit.putStringSet("hidden",Set.of(lesson));
            lib.save("imports",List.of(b));
        }
        assertTrue(edit.commit());
        assertTrue(lib.needsImportCheck());
    }
    @Test public void upgrading169ReconcilesRedirectsByHashBeforeSharingOrDeleting()throws Exception{
        seed169(false);
        assertTrue(lib.load("queue").isEmpty());
        lib.verifyImports();
        assertFalse(lib.needsImportCheck());
        assertEquals(2,lib.load("imports").size());
        verify(lib.load("imports").get(0),"A");verify(lib.load("imports").get(1),"B");
        verify(lib.load("queue").get(0),"A");verify(lib.load("queue").get(1),"B");
        verify(lib.presets().get(0).rows.get(1),"B");
        Recording a=lib.renameFile(lib.load("imports").get(0),"again");
        Recording b=lib.renameFile(lib.load("imports").get(1),"again");
        verify(a,"A");verify(b,"B");
        assertEquals(a.uri,imported("A").uri);
        assertEquals(b.uri,imported("B").uri);
        new RecordingDeletion(app).delete(List.of(b),false);
        verify(new Library(app).load("queue").get(0),"A");
        assertFalse(file(b).exists());
    }
    @Test public void upgrading169DropsAnInheritedTombstoneWithoutRestoringDeletedAudio()throws Exception{
        seed169(true);
        lib.verifyImports();
        assertEquals(1,lib.load("imports").size());
        verify(lib.load("imports").get(0),"B");
        verify(imported("A"),"A");verify(imported("B"),"B");
        assertEquals(2,lib.load("imports").size());
    }
    @Test public void mismatchedLegacyContentsAreNotSentOrDeleted()throws Exception{
        seed169(false);
        Files.write(legacy("lesson").toPath(),new byte[]{4,2});
        Recording b=legacyRow(hash("B"),"B",102);
        lib.verifyImports();
        assertEquals(1,lib.load("imports").size());
        verify(lib.load("imports").get(0),"A");
        assertThrows(IOException.class,()->RecordingShare.prepare(app,List.of(b)));
        assertEquals(1,new RecordingDeletion(app).delete(List.of(b),false).failed.size());
        assertArrayEquals(new byte[]{4,2},Files.readAllBytes(legacy("lesson").toPath()));
    }
    @Test public void aPreviouslyCollapsedIndexIsRebuiltWithoutGuessingOldReferences()throws Exception{
        seed169(false);
        Recording oldA=legacyRow("graduated","A",101),oldB=legacyRow("graduated","B",102);
        lib.save("imports",List.of(oldA,oldB));
        lib.save("queue",List.of(oldB,oldA));
        lib.verifyImports();
        assertEquals(2,lib.load("imports").size());
        assertTrue(lib.load("queue").isEmpty());
        for(Recording row:lib.load("imports"))verify(row,row.name.equals("graduated")?"A":"B");
        assertThrows(IOException.class,()->RecordingShare.prepare(app,List.of(oldB)));
        assertEquals(1,new RecordingDeletion(app).delete(List.of(oldB),false).failed.size());
        assertArrayEquals(bytes("B"),Files.readAllBytes(legacy("lesson").toPath()));
        assertArrayEquals(bytes("A"),Files.readAllBytes(legacy("graduated").toPath()));
        assertEquals(2,new Library(app).load("imports").size());
    }
}
