package cn.luyin.player;
import android.Manifest;
import android.content.*;
import android.database.*;
import android.media.AudioRecord;
import android.net.Uri;
import android.os.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.*;
import org.robolectric.shadows.*;
import org.robolectric.util.ReflectionHelpers;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk={29,35},shadows=WindowsFileUri.class)
@androidx.media3.common.util.UnstableApi
public class RecordingSafeguardsTest {
    Context app=RuntimeEnvironment.getApplication();
    Library lib=new Library(app);
    volatile int publishes,deletes;
    volatile boolean failPublish,failOpen,zeroPublish,expired;
    private final Uri test=Uri.parse("content://local.review/");

    @Before public void register() throws Exception {
        for (String s:List.of("A","B")) {
            File f = new File(app.getCacheDir(),s);
            try (OutputStream out = new BufferedOutputStream(new FileOutputStream(f))) {
                out.write(WavHeader.pcm16(88200,44100,1));
                for(int i=0;i<44100;i++){
                    int n=(int)(Math.sin(2*Math.PI*(s.equals("A")?440:523.25)*i/44100)*12000);
                    out.write(n&0xff);out.write((n>>8)&0xff);
                }
            }
        }
        ContentProvider provider=new ContentProvider(){
            public boolean onCreate(){return true;}
            public Cursor query(Uri u,String[] p,String s,String[] a,String sort){
                MatrixCursor c=new MatrixCursor(new String[]{"_display_name"});
                if(expired&&"A".equals(u.getLastPathSegment()))return c;
                c.addRow(new Object[]{u.getLastPathSegment()+".wav"});return c;
            }
            public String getType(Uri u){return "audio/wav";}
            public Uri insert(Uri u,ContentValues v){return Uri.withAppendedPath(test,"replacement");}
            public int update(Uri u,ContentValues v,String s,String[] a){publishes++;if(failPublish)throw new IllegalStateException("temporary outage");return zeroPublish?0:1;}
            public int delete(Uri u,String s,String[] a){deletes++;return 1;}
            public ParcelFileDescriptor openFile(Uri u,String mode)throws FileNotFoundException{
                if(failOpen||(expired&&"A".equals(u.getLastPathSegment())))throw new FileNotFoundException("temporarily unavailable");
                return ParcelFileDescriptor.open(new File(app.getCacheDir(),u.getLastPathSegment()),ParcelFileDescriptor.parseMode(mode));
            }
        };
        android.content.pm.ProviderInfo info=new android.content.pm.ProviderInfo();
        info.authority="local.review;media";info.applicationInfo=app.getApplicationInfo();
        provider.attachInfo(app,info);
        ShadowContentResolver.registerProviderInternal("local.review",provider);
        ShadowContentResolver.registerProviderInternal("media",provider);
    }
    private Recording original(){return new Recording(test+"A","initial","",SourceRules.APP,1000,1);}
    private CaptureJournal paused(Recording r)throws Exception{
        CaptureJournal s=new CaptureJournal();s.ledger.saved.add(r.uri);s.rows.add(r);s.total=r.duration;s.write(app);return s;
    }

    private File audio(){return new File(app.getCacheDir(),"A");}
    private CaptureJournal active(CaptureFormat format)throws Exception{
        CaptureJournal s=new CaptureJournal();
        s.active=original();s.active.duration=0;s.ledger.begin(s.active.uri);
        s.format=format;s.state="recording";s.write(app);
        return s;
    }
    private void drain()throws Exception{
        ExecutorService io=ReflectionHelpers.getStaticField(CaptureService.class,"io");
        io.submit(()->{}).get(8,TimeUnit.SECONDS);
    }

    @Test public void interruptedReadFailureKeepsBytesAndRetriesOnlyOnce()throws Exception{
        byte[] bytes=Files.readAllBytes(audio().toPath());
        failOpen=true;
        active(CaptureFormat.WAV);
        assertTrue(CaptureService.recoverInterrupted(app).contains("待恢复"));
        assertEquals("pending",CaptureJournal.read(app).state);
        assertTrue(lib.presets().isEmpty());
        assertEquals(0,deletes);
        assertArrayEquals(bytes,Files.readAllBytes(audio().toPath()));
        failOpen=false;
        CaptureService.recoverInterrupted(app);
        assertEquals("finished",CaptureJournal.read(app).state);
        assertEquals(1,lib.presets().size());
        assertEquals(1,lib.load("owned").size());
        assertEquals("",CaptureService.recoverInterrupted(app));
        assertEquals(1,publishes);
    }
    @Test public void publishesAreRetriedOnExceptionOrZeroWithoutDuplicatingAPreset()throws Exception{
        paused(original());
        failPublish=true;
        CaptureService.recoverInterrupted(app);
        assertEquals("pending",CaptureJournal.read(app).state);
        assertTrue(lib.presets().isEmpty());
        failPublish=false;zeroPublish=true;
        CaptureService.recoverInterrupted(app);
        assertEquals("pending",CaptureJournal.read(app).state);
        zeroPublish=false;
        CaptureService.recoverInterrupted(app);
        assertEquals("finished",CaptureJournal.read(app).state);
        assertEquals(3,publishes);
        assertEquals(1,lib.presets().size());
        assertEquals(1,lib.load("owned").size());
        assertEquals(0,deletes);
    }
    @Test public void pendingSessionSurvivesAnotherRecordingAndRetainsItsIdentity()throws Exception{
        CaptureJournal interrupted=active(CaptureFormat.WAV);
        failPublish=true;
        CaptureService.recoverInterrupted(app);
        assertTrue(CaptureJournal.read(app).rows.isEmpty());
        assertNotNull(CaptureJournal.read(app).active);
        assertTrue(CaptureFiles.backup(app,interrupted).isFile());
        CaptureJournal next=new CaptureJournal();
        CaptureRecovery.begin(app,next);
        CaptureRecovery.finish(app,next,"");
        assertEquals(next.id,CaptureJournal.read(app).id);
        assertTrue(CaptureJournal.pending(app).contains(interrupted.id));
        assertEquals(1,CaptureRecovery.originals(app).size());
        failPublish=false;
        CaptureService.recoverInterrupted(app);
        assertEquals(next.id,CaptureJournal.read(app).id);
        assertEquals(interrupted.id,lib.presets().get(0).id);
        assertTrue(CaptureJournal.pending(app).isEmpty());
        assertFalse(CaptureFiles.backup(app,interrupted).exists());
        assertEquals(0,deletes);
    }
    @Test public void wavRecoveryChangesLengthsOnlyAndIgnoresPartialStereoSample()throws Exception{
        byte[] payload=new byte[192003];
        new Random(12).nextBytes(payload);
        try(OutputStream out=new FileOutputStream(audio())){
            out.write(WavHeader.pcm16(0,48000,2));
            out.write(payload);
        }
        active(CaptureFormat.WAV_STEREO);
        CaptureService.recoverInterrupted(app);
        byte[] after=Files.readAllBytes(audio().toPath());
        assertArrayEquals(WavHeader.pcm16(192000,48000,2),Arrays.copyOf(after,44));
        assertArrayEquals(payload,Arrays.copyOfRange(after,44,after.length));
        assertEquals(1000,CaptureJournal.read(app).total);
        assertEquals(0,deletes);
    }
    @Test public void confirmedMissingMediaEntryCanBeRecreatedFromVerifiedBackup()throws Exception{
        CaptureJournal s=active(CaptureFormat.WAV);
        failPublish=true;
        CaptureService.recoverInterrupted(app);
        assertEquals("pending",CaptureJournal.read(app).state);
        assertTrue(CaptureFiles.backup(app,s).isFile());
        failPublish=false;expired=true;
        CaptureService.recoverInterrupted(app);
        CaptureJournal saved=CaptureJournal.read(app);
        assertEquals(saved.message,"finished",saved.state);
        assertEquals(test+"replacement",saved.rows.get(0).uri);
        assertArrayEquals(Files.readAllBytes(audio().toPath()),Files.readAllBytes(new File(app.getCacheDir(),"replacement").toPath()));
        assertEquals(1,lib.presets().size());
        assertEquals(0,deletes);
        assertFalse(CaptureFiles.backup(app,s).exists());
    }
    @Test public void unsupportedHeadersAreNeverRewrittenOrDeleted()throws Exception{
        byte[] before=Files.readAllBytes(audio().toPath());
        before[20]=3;
        Files.write(audio().toPath(),before);
        CaptureJournal s=active(CaptureFormat.WAV);
        CaptureService.recoverInterrupted(app);
        assertArrayEquals(before,Files.readAllBytes(audio().toPath()));
        assertArrayEquals(before,Files.readAllBytes(CaptureFiles.backup(app,s).toPath()));
        assertEquals("pending",CaptureJournal.read(app).state);
        assertEquals(0,publishes);
        assertEquals(0,deletes);
    }
    @Test public void unfinishedLegacyMp4IsPreservedForManualBackup()throws Exception{
        byte[] payload=new byte[]{1,2,3,4,5,6};
        Files.write(audio().toPath(),payload);
        CaptureJournal s=active(CaptureFormat.M4A);
        CaptureService.recoverInterrupted(app);
        assertEquals("pending",CaptureJournal.read(app).state);
        assertEquals(0,publishes);assertEquals(0,deletes);
        Recording exported=CaptureRecovery.originals(app).get(0);
        assertTrue(exported.name.endsWith(".m4a"));
        assertArrayEquals(payload,Files.readAllBytes(CaptureFiles.backup(app,s).toPath()));
        assertArrayEquals(payload,Files.readAllBytes(new File(Uri.parse(exported.uri).getPath()).toPath()));
    }
    @Test public void partialAacTailIsSkippedAndFrameTimingPreservesChannelCount()throws Exception{
        for(CaptureFormat f:List.of(CaptureFormat.M4A,CaptureFormat.M4A_STEREO)){
            ByteArrayOutputStream bytes=new ByteArrayOutputStream();
            for(int i=0;i<3;i++){
                bytes.write(AdtsHeader.forFrame(4,f.sampleRate,f.channels));
                bytes.write(new byte[]{1,2,3,(byte)i});
            }
            byte[] partial=Arrays.copyOf(bytes.toByteArray(),bytes.size()-1);
            List<Long> times=new ArrayList<>();
            long ms=M4aStaging.readFrames(new ByteArrayInputStream(partial),f,(frame,length,time)->{
                assertEquals(4,length);assertEquals(times.size(),frame[3]);times.add(time);
            });
            assertEquals(Arrays.asList(0L,1024000000L/f.sampleRate),times);
            assertEquals(2048000/f.sampleRate,ms);
            partial[2]=0;
            assertThrows(IOException.class,()->M4aStaging.readFrames(new ByteArrayInputStream(partial),f,(a,b,c)->{}));
        }
    }
    @Test public void finishingAfterPausePreservesRenameAndDoesNotRepublish()throws Exception{
        Recording first=original();
        CaptureJournal s=paused(first);
        lib.addOwned(first);
        lib.displayName(Recording.from(first.json()),"updated");
        ServiceController<CaptureService> ctl=Robolectric.buildService(CaptureService.class).create();
        try{
            ReflectionHelpers.setField(ctl.get(),"journal",s);
            ctl.get().onStartCommand(new Intent().setAction(CaptureService.FINISH),0,1);
            drain();
            assertEquals("updated",lib.load("owned").get(0).name);
            assertEquals("updated",lib.presets().get(0).rows.get(0).name);
            assertEquals(0,publishes);
        }finally{ctl.destroy();drain();}
    }

    @Test @Config(shadows=StudioAnalysisTest.SameFileDup.class)
    public void slowWriterDoesNotBlockMainOrLoseAudioOnDuplicateCommands()throws Exception{
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.RECORD_AUDIO);
        CountDownLatch blocked=new CountDownLatch(1),resume=new CountDownLatch(1);
        ShadowAudioRecord.setSource(new ShadowAudioRecord.AudioRecordSource(){
            int reads;
            public int readInShortArray(short[] a,int offset,int count,boolean blocking){
                if(reads++>=40){
                    blocked.countDown();
                    try{resume.await(9,TimeUnit.SECONDS);}
                    catch(InterruptedException e){Thread.currentThread().interrupt();}
                    return 0;
                }
                Arrays.fill(a,offset,offset+count,(short)321);
                return count;
            }
        });
        ServiceController<CaptureService> ctl=Robolectric.buildService(CaptureService.class).create();
        LiveAnalysis analysis=new LiveAnalysis();analysis.configure(false,false);
        try(ParcelFileDescriptor fd=ParcelFileDescriptor.open(audio(),ParcelFileDescriptor.MODE_READ_WRITE|ParcelFileDescriptor.MODE_TRUNCATE)){
            StudioAnalysisTest.SameFileDup.file=audio();StudioAnalysisTest.SameFileDup.expected=fd.getFileDescriptor();
            PcmRecorder pcm=new PcmRecorder(app,fd,CaptureFormat.WAV,analysis,()->{},()->{},()->{});
            ReflectionHelpers.setField(ctl.get(),"journal",active(CaptureFormat.WAV));
            ReflectionHelpers.setField(ctl.get(),"pcm",pcm);
            pcm.start();
            assertTrue(blocked.await(5,TimeUnit.SECONDS));
            long start=System.nanoTime();
            for(String command:List.of(CaptureService.PAUSE,CaptureService.PAUSE,CaptureService.FINISH,CaptureService.FINISH))
                ctl.get().onStartCommand(new Intent().setAction(command),0,1);
            assertTrue("pause must return on the main thread",System.nanoTime()-start<1_000_000_000L);
            Thread.sleep(3600);
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(3100,TimeUnit.MILLISECONDS);
            CaptureJournal inProgress=CaptureJournal.read(app);
            assertEquals("saving",inProgress.state);
            assertTrue(CaptureService.slowSave());
            assertTrue(inProgress.rows.isEmpty());
            assertFalse(inProgress.message.contains("已保存"));
            assertNotNull(inProgress.active);
            assertEquals(0,deletes);
            assertEquals(0,publishes);
            resume.countDown();drain();
            byte[] result=Files.readAllBytes(audio().toPath());
            assertEquals(176444,result.length);
            assertArrayEquals(WavHeader.pcm16(176400,44100,1),Arrays.copyOf(result,44));
            CaptureJournal finished=CaptureJournal.read(app);
            assertEquals("finished",finished.state);
            assertEquals(1,finished.rows.size());
            assertEquals(2000,finished.total);
            assertEquals(1,publishes);
            assertEquals(0,deletes);
            assertEquals(1,lib.presets().size());
            assertEquals(1,lib.load("owned").size());
            assertNull(ReflectionHelpers.getStaticField(PcmRecorder.class,"owner"));
        }finally{
            resume.countDown();ShadowAudioRecord.clearSource();ctl.destroy();drain();analysis.close();
        }
    }

    @Test @Config(shadows=StudioAnalysisTest.SameFileDup.class)
    public void zeroFramesCannotBecomeSuccessfulPause()throws Exception{
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.RECORD_AUDIO);
        CountDownLatch firstRead=new CountDownLatch(1);
        ShadowAudioRecord.setSource(new ShadowAudioRecord.AudioRecordSource(){
            public int readInShortArray(short[] a,int offset,int count,boolean blocking){
                firstRead.countDown();return 0;
            }
        });
        ServiceController<CaptureService> ctl=Robolectric.buildService(CaptureService.class).create();
        LiveAnalysis analysis=new LiveAnalysis();
        try(ParcelFileDescriptor fd=ParcelFileDescriptor.open(audio(),ParcelFileDescriptor.MODE_READ_WRITE|ParcelFileDescriptor.MODE_TRUNCATE)){
            StudioAnalysisTest.SameFileDup.file=audio();StudioAnalysisTest.SameFileDup.expected=fd.getFileDescriptor();
            PcmRecorder pcm=new PcmRecorder(app,fd,CaptureFormat.WAV,analysis,()->{},()->{},()->{});
            ReflectionHelpers.setField(ctl.get(),"journal",active(CaptureFormat.WAV));
            ReflectionHelpers.setField(ctl.get(),"pcm",pcm);
            pcm.start();assertTrue(firstRead.await(5,TimeUnit.SECONDS));
            ctl.get().onStartCommand(new Intent().setAction(CaptureService.PAUSE),0,1);
            drain();
            CaptureJournal state=CaptureJournal.read(app);
            assertEquals("paused",state.state);
            assertTrue(state.message.contains("片段过短"));
            assertTrue(state.rows.isEmpty());assertNull(state.active);
            assertEquals(0,publishes);
            assertEquals(1,deletes);
            assertTrue(lib.presets().isEmpty());
        }finally{ShadowAudioRecord.clearSource();ctl.destroy();drain();analysis.close();}
    }

    @Test public void aFailedPauseIsRecoverableAndDoesNotClaimSuccess()throws Exception{
        ServiceController<CaptureService> ctl=Robolectric.buildService(CaptureService.class).create();
        try{
            ReflectionHelpers.setField(ctl.get(),"journal",active(CaptureFormat.WAV));
            failPublish=true;
            ctl.get().onStartCommand(new Intent().setAction(CaptureService.PAUSE),0,1);
            drain();
            CaptureJournal state=CaptureJournal.read(app);
            assertEquals("pending",state.state);
            assertTrue(state.rows.isEmpty());
            assertFalse(state.message.contains("已保存"));
            assertTrue(lib.load("owned").isEmpty());
            assertEquals(0,deletes);
        }finally{ctl.destroy();drain();}
        failPublish=false;
        CaptureService.recoverInterrupted(app);
        assertEquals(1,lib.load("owned").size());
        assertEquals(1,lib.presets().size());
    }
}
