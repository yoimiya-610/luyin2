package cn.luyin.player;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.os.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@androidx.media3.common.util.UnstableApi
public final class CaptureService extends Service {
    public static final String START="capture.start",PAUSE="capture.pause",RESUME="capture.resume",FINISH="capture.finish";
    private static final String SPLIT="split",SILENCED="silenced",ERROR="error";
    private static final String CHANNEL="long_recording";
    private static final int NOTIFICATION=2001;
    public static volatile boolean running;
    private static volatile CaptureService activeService;
    private static final WaveformBuffer waveform=new WaveformBuffer(120);
    private static final LiveAnalysis analysis=new LiveAnalysis();
    private static boolean visualizationEnabled;
    // A single owner across service instances. No microphone waits, codec drains, provider
    // calls or synchronous journal commits run on Android's main thread.
    private static final ExecutorService io=Executors.newSingleThreadExecutor(r->new Thread(r,"CaptureCommit"));
    private final Handler handler=new Handler(Looper.getMainLooper());
    private volatile PcmRecorder pcm;
    private volatile boolean destroyed,ended,slowSave;
    private volatile String phase="starting";
    private volatile int count;
    private boolean started;
    private long engineGeneration;
    private ParcelFileDescriptor descriptor;
    private PowerManager.WakeLock wakeLock;
    private CaptureJournal journal;

    public static float[] waveformSamples(){return waveform.snapshot();}
    public static LiveAnalysis.Snapshot analysisSnapshot(){return analysis.snapshot();}
    static boolean isCapturing(){CaptureService s=activeService;return s!=null&&s.pcm!=null;}
    static boolean slowSave(){CaptureService s=activeService;return s!=null&&s.slowSave;}
    static boolean saving(){CaptureService s=activeService;return s!=null&&"saving".equals(s.phase);}
    static boolean preparing(){CaptureService s=activeService;return s!=null&&"starting".equals(s.phase);}
    public static void configureAnalysis(boolean enabled,boolean pitch){configureAnalysis(enabled,pitch,enabled);}
    public static void configureAnalysis(boolean enabled,boolean pitch,boolean visible){
        analysis.configure(enabled,pitch);visualizationEnabled=visible;
        CaptureService service=activeService;
        if(service!=null){
            service.handler.removeCallbacks(service.sampleAmplitude);
            if(visible&&service.pcm!=null)service.handler.post(service.sampleAmplitude);
        }
    }
    private final Runnable sampleAmplitude=new Runnable(){
        public void run(){
            PcmRecorder engine=pcm;
            if(!destroyed&&visualizationEnabled&&engine!=null&&"recording".equals(phase)){
                waveform.add(engine.getMaxAmplitude());handler.postDelayed(this,100);
            }
        }
    };
    private final Runnable renewWakeLock=new Runnable(){
        public void run(){
            if(!destroyed&&"recording".equals(phase)){
                wakeLock.acquire(10*60*1000L);handler.postDelayed(this,60*1000L);
            }
        }
    };
    private final Runnable slowNotice=()->{
        if("saving".equals(phase)){slowSave=true;updateNotification();}
    };

    @Override public void onCreate(){
        super.onCreate();
        synchronized(CaptureService.class){activeService=this;running=true;}
        NotificationManager manager=getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL,"长录音",NotificationManager.IMPORTANCE_LOW));
        wakeLock=((PowerManager)getSystemService(POWER_SERVICE)).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"RecordingFlow:Capture");
        wakeLock.setReferenceCounted(false);
    }

    @Override public int onStartCommand(Intent intent,int flags,int startId){
        String action=intent==null?null:intent.getAction();
        if(action==null||ended){stopSelf();return START_NOT_STICKY;}
        if(START.equals(action)){
            if(started)return START_NOT_STICKY;
            try{
                if(checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED)
                    throw new SecurityException("未获得麦克风权限");
                if(Build.VERSION.SDK_INT>=30)startForeground(NOTIFICATION,notification(),ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
                else startForeground(NOTIFICATION,notification());
                started=true;
                PlaybackService.pauseForCapture();
            }catch(RuntimeException e){tell("无法启动录音，请检查麦克风权限");stopSelf();return START_NOT_STICKY;}
        }else if(RESUME.equals(action)&&"paused".equals(phase))PlaybackService.pauseForCapture();
        io.execute(()->dispatch(action));
        return START_NOT_STICKY;
    }

    private void dispatch(String action){
        if(ended)return;
        try{
            if(START.equals(action)){
                if(journal!=null||destroyed)return;
                CaptureJournal next=new CaptureJournal();
                next.title=new java.text.SimpleDateFormat("yyyyMMdd-HHmmss",Locale.ROOT).format(new Date())+" 长录音";
                next.format=CaptureFormat.from(getSharedPreferences("capture_settings",0).getString("format","M4A"));
                CaptureRecovery.begin(this,next);
                journal=next;
                waveform.clear();analysis.newSession();
                startSegment();
            }else if(journal==null){endService();}
            else if(RESUME.equals(action)){
                if(!destroyed&&journal.active==null&&"paused".equals(journal.state))startSegment();
            }else if(FINISH.equals(action)||ERROR.equals(action)){
                String outcome=closeSegment();
                if(ERROR.equals(action)&&outcome.isEmpty())outcome="录音设备中断，已保留有效片段";
                CaptureRecovery.finish(this,journal,outcome);
                endService();
            }else if((PAUSE.equals(action)||SPLIT.equals(action)||SILENCED.equals(action))&&journal.active!=null){
                String outcome=closeSegment();
                if(SPLIT.equals(action)&&outcome.isEmpty()&&!destroyed){startSegment();return;}
                if(SILENCED.equals(action))outcome=outcome.isEmpty()?"麦克风被占用，已暂停":outcome;
                journal.state="paused";journal.message=outcome;
                journal.write(this);
                phase="paused";count=journal.rows.size();updateNotification();
                if(!outcome.isEmpty())tell(outcome);
            }
        }catch(Exception failure){
            String message="录音已停止，"+(failure.getMessage()==null?"请检查麦克风和存储空间":failure.getMessage());
            if(journal!=null){
                // A failure immediately after microphone start must also drain its writer.
                if(pcm!=null)try{closeSegment();}catch(Exception ignored){/* Retain the active checkpoint. */}
                if(journal.active!=null||"saving".equals(journal.state)||"finished".equals(journal.state)){
                    CaptureRecovery.defer(this,journal,failure);message=journal.message;
                }else try{CaptureRecovery.finish(this,journal,message);}
                catch(Exception indexFailure){CaptureRecovery.defer(this,journal,indexFailure);message=journal.message;}
            }
            tell(message);endService();
        }
    }

    private void callback(long token,String action){
        io.execute(()->{if(!destroyed&&token==engineGeneration)dispatch(action);});
    }
    private void startSegment() throws Exception {
        if(journal.active!=null)return;
        if(checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED)
            throw new SecurityException("麦克风权限已撤销");
        phase="starting";
        CaptureRecovery.refreshRows(this,journal);
        String name=new Library(this).reserveRecordingName();
        Uri uri=CaptureFiles.create(this,name,journal.format);
        journal.active=new Recording(uri.toString(),name,Library.recordingPath(),SourceRules.APP,0,System.currentTimeMillis());
        journal.stageId=journal.format.container==CaptureFormat.M4A?UUID.randomUUID().toString():"";
        journal.ledger.begin(uri.toString());journal.state="recording";journal.message="";
        journal.activeSince=SystemClock.elapsedRealtime();
        try{
            journal.write(this);
            descriptor=CaptureFiles.open(this,uri,"rw");
            final long token=++engineGeneration;
            pcm=new PcmRecorder(this,descriptor,journal.format,analysis,
                ()->callback(token,ERROR),()->callback(token,SPLIT),()->callback(token,SILENCED),journal.stage(this));
            pcm.start();
        }catch(Exception notStarted){
            // The writer was never launched. Only this new, unused reservation may be dropped.
            releaseRecorder();
            discardUnused();
            throw notStarted;
        }
        journal.activeSince=SystemClock.elapsedRealtime();journal.write(this);
        phase="recording";count=journal.rows.size();
        wakeLock.acquire(10*60*1000L);
        handler.postDelayed(renewWakeLock,60*1000L);handler.post(sampleAmplitude);
        updateNotification();
    }

    private void discardUnused() throws IOException {
        File stage=journal.stage(this);
        if(stage!=null&&stage.length()==0)stage.delete();
        try{getContentResolver().delete(Uri.parse(journal.active.uri),null,null);}catch(Exception ignored){}
        journal.ledger.complete(false);journal.active=null;journal.activeSince=0;journal.stageId="";
        journal.state="paused";journal.write(this);
    }

    private String closeSegment() throws IOException {
        if(journal.active==null)return "";
        engineGeneration++;
        handler.removeCallbacks(sampleAmplitude);handler.removeCallbacks(renewWakeLock);
        phase="saving";slowSave=false;handler.postDelayed(slowNotice,3000);
        journal.state="saving";journal.message="";
        journal.active.duration=pcm==null?0:pcm.durationMs();
        try{
            try{journal.write(this);}catch(IOException ignored){/* Keep the last recording checkpoint. */}
            updateNotification();
            PcmRecorder engine=pcm;
            boolean stopped=false;
            try{if(engine!=null)stopped=engine.stopAndAwait();}
            catch(IOException incomplete){/* A partial file can still contain complete frames. */}
            finally{releaseRecorder();}
            long captured=engine==null?0:engine.durationMs();
            boolean failed=engine==null||engine.failed();
            if(!stopped&&!failed&&captured==0){
                discardUnused();
                return "片段过短，未生成录音";
            }
            CaptureRecovery.refreshRows(this,journal);
            CaptureRecovery.commitActive(this,journal,stopped?captured:0);
            count=journal.rows.size();
            return failed?"录音中断，已保存有效部分":"";
        }finally{
            handler.removeCallbacks(slowNotice);slowSave=false;
            if(wakeLock.isHeld())wakeLock.release();
        }
    }
    private void releaseRecorder(){
        if(pcm!=null){pcm.release();pcm=null;}
        if(descriptor!=null){try{descriptor.close();}catch(IOException ignored){}descriptor=null;}
    }
    private void endService(){
        ended=true;phase="finished";
        if(wakeLock.isHeld())wakeLock.release();
        handler.post(()->{if(!destroyed){stopForeground(STOP_FOREGROUND_REMOVE);stopSelf();}});
    }
    public static String recoverInterrupted(Context context){
        return CaptureRecovery.recover(context.getApplicationContext());
    }

    private void tell(String message){
        handler.post(()->android.widget.Toast.makeText(getApplicationContext(),message,android.widget.Toast.LENGTH_LONG).show());
    }
    private PendingIntent command(String action){
        return PendingIntent.getService(this,action.hashCode(),new Intent(this,CaptureService.class).setAction(action),
                PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT);
    }
    private Notification notification(){
        String state=phase;
        boolean recording="recording".equals(state),paused="paused".equals(state);
        String title=recording?"长录音正在录制":paused?"长录音已暂停":"saving".equals(state)?"正在保存录音":"正在准备录音";
        PendingIntent open=PendingIntent.getActivity(this,1,new Intent(this,MainActivity.class).putExtra("page","studio"),PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder builder=new Notification.Builder(this,CHANNEL).setSmallIcon(R.drawable.ic_app).setContentTitle(title)
            .setContentText(slowSave?"保存耗时较长，仍在处理":"已保存 "+count+" 段")
            .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true);
        if(recording||paused)builder
            .addAction(new Notification.Action.Builder(null,recording?"暂停并保存":"继续录音",command(recording?PAUSE:RESUME)).build())
            .addAction(new Notification.Action.Builder(null,"结束并保存队列",command(FINISH)).build());
        return builder.build();
    }
    private void updateNotification(){
        if(destroyed||ended)return;
        try{
            if(Build.VERSION.SDK_INT<33||checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)==PackageManager.PERMISSION_GRANTED)
                getSystemService(NotificationManager.class).notify(NOTIFICATION,notification());
        }catch(RuntimeException ignored){/* Notification failure must never interrupt a file commit. */}
    }
    @Override public IBinder onBind(Intent intent){return null;}
    @Override public void onDestroy(){
        destroyed=true;handler.removeCallbacksAndMessages(null);
        io.execute(()->{
            try{if(!ended&&journal!=null)dispatch(FINISH);}
            finally{
                if(wakeLock.isHeld())wakeLock.release();
                synchronized(CaptureService.class){if(activeService==this){activeService=null;running=false;}}
            }
        });
        super.onDestroy();
    }
}
