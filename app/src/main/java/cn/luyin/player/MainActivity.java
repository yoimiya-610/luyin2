package cn.luyin.player;

import static cn.luyin.player.UiStyle.*;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.graphics.drawable.RippleDrawable;
import android.content.res.ColorStateList;
import android.net.Uri;
import android.os.*;
import android.provider.Settings;
import android.view.*;
import android.widget.*;
import androidx.media3.common.*;
import androidx.media3.session.*;
import androidx.media3.session.MediaController;
import com.google.common.util.concurrent.ListenableFuture;
import java.util.*;
import java.util.concurrent.*;

@androidx.media3.common.util.UnstableApi
public final class MainActivity extends Activity {
    private static final int LIBRARY=0,STUDIO=1,PLAYER=2,PRESETS=3;
    private static final String PROJECT_URL="https://github.com/yoimiya-610/luyin2";
    private final ExecutorService worker=Executors.newSingleThreadExecutor();
    private final Handler handler=new Handler(Looper.getMainLooper());
    private Library library;
    private FolderStore folders;
    private Button folderSelector,formatButton,importAction,savePresetAction;
    private String folderId=FolderStore.ALL;
    private List<Recording> catalog=new ArrayList<>(),queue=new ArrayList<>(),visibleCatalog=new ArrayList<>();
    private List<Preset> savedPresets=new ArrayList<>();
    private final LinkedHashSet<String> selected=new LinkedHashSet<>();
    private MediaController player;
    private ListenableFuture<MediaController> future;
    private TextView status,now,clock,selection,pageTitle,miniTitle,miniSubtitle;
    private TextView captureSummary,captureDetail,studioTimer,studioPhase,studioName,studioCount,studioTotal;
    private TextView exportBanner;
    private Button play,repeat,captureToggle,captureFinish,miniPlay,trialToggle;
    private LinearLayout recoveryActions;
    private boolean recovering;
    private TrialMonitor trial;
    private boolean foreground,pendingTrialStart;
    private SeekBar seek;
    private EditText search;
    private ViewGroup filters;
    private LinearLayout selectionBar,miniPlayer,studioClips,mainHeader,bottomNavigation;
    private LinearLayout analysisPanel,pitchCard,harmonicCard,stabilityCard;
    private Button waveModeButton,spectrumModeButton;
    private SpectrogramView spectrumView;
    private PitchTraceView pitchTrace;
    private Button pitchAxisButton;
    private HarmonicsView harmonicsView;
    private TextView pitchReadout,harmonicReadout,pitchVariation,levelVariation,voicedRatio;
    private AlertDialog analysisDialog;
    private PianoDialog pianoDialog;
    private final View[] pages=new View[4];
    private final LinearLayout[] navItems=new LinearLayout[4];
    private final IconView[] navIcons=new IconView[4];
    private final TextView[] navLabels=new TextView[4];
    private RecordingAdapter libraryAdapter,queueAdapter;
    private PresetAdapter presetAdapter;
    private WaveformView waveformView;
    private int page=LIBRARY;
    private String captureFingerprint="",studioFingerprint=null;
    private Recording pendingRename;
    private String pendingRenameTitle;
    private String category="全部",treeSource=SourceRules.RECORDER;
    private boolean queueView=false,scanning=false,dragging=false,destroyed=false,exporting=false;
    private boolean deleting=false;
    private Future<?> shareTask;
    private Intent pendingShare;
    private final Runnable refresh=()->scan();
    private final android.database.ContentObserver observer=new android.database.ContentObserver(handler){@Override public void onChange(boolean selfChange){handler.removeCallbacks(refresh);handler.postDelayed(refresh,1200);}};
    private final Runnable ticker=new Runnable(){public void run(){updatePlayer();updateCapture();updateExport();handler.postDelayed(this,page==STUDIO||player!=null&&player.isPlaying()||ExportJob.status().running?200:1000);}};

    private boolean recordingForGraph;
    private LiveAnalysis.Snapshot displayedAnalysis;
    private int displayedAnalysisFlags=-1;
    private final Runnable analysisTicker=new Runnable(){public void run(){if(page!=STUDIO)return;if(page==STUDIO){updateAnalysis();if(waveformView.getVisibility()==View.VISIBLE)waveformView.setSamples(trial.hasSession()?trial.waveform():CaptureService.waveformSamples(),trial.hasSession()?trial.running():recordingForGraph);}handler.postDelayed(this,page==STUDIO&&(trial.running()||recordingForGraph)?50:250);}};

    @Override public void onCreate(Bundle state){
        super.onCreate(state);Object retained=getLastNonConfigurationInstance();trial=retained instanceof TrialMonitor?(TrialMonitor)retained:new TrialMonitor(this);library=new Library(this);folders=new FolderStore(this);catalog=library.load("catalog");queue=library.load("queue");ExportJob.restoreInterrupted(this);
        if(state!=null){folderId=state.getString("folderId",FolderStore.ALL);treeSource=state.getString("treeSource",SourceRules.RECORDER);category=state.getString("category","全部");page=state.getInt("page",state.getBoolean("queueView")?PLAYER:LIBRARY);ArrayList<String> saved=state.getStringArrayList("selected");if(saved!=null)selected.addAll(saved);}
        if(state==null&&"studio".equals(getIntent().getStringExtra("page")))page=STUDIO;
        if(state==null&&"player".equals(getIntent().getStringExtra("page")))page=PLAYER;
        getIntent().removeExtra("page");
        try{String row=getPreferences(0).getString("renameRow",null);if(row!=null){pendingRename=Recording.from(new org.json.JSONObject(row));pendingRenameTitle=getPreferences(0).getString("renameTitle",null);}}catch(Exception ignored){}
        buildUi();render();
        if(library.needsImportCheck())checkOldImports();
        else openLibrary();
        recoverCaptures();
    }
    private void openLibrary(){
        connect();scan();handleIncoming(getIntent());
    }
    private void checkOldImports(){
        AlertDialog dialog=new AlertDialog.Builder(this).setMessage("正在核对旧版导入录音…").setCancelable(false).show();
        worker.execute(()->{
            try{
                library.verifyImports();
                runOnUiThread(()->{
                    if(destroyed)return;
                    dialog.dismiss();
                    catalog=library.load("catalog");queue=library.load("queue");
                    render();openLibrary();
                    if(library.hasUnresolvedImports())toast("部分旧引用无法确认，已保留原文件，请在录音库重新选择");
                });
            }catch(Exception unavailable){
                runOnUiThread(()->{
                    if(destroyed)return;
                    dialog.dismiss();
                    new AlertDialog.Builder(this).setMessage("导入录音核对失败，原文件已保留。")
                        .setPositiveButton("重试",(d,w)->checkOldImports())
                        .setNegativeButton("关闭",(d,w)->finish()).setCancelable(false).show();
                });
            }
        });
    }
    private void recoverCaptures(){
        if(recovering||CaptureService.running)return;
        recovering=true;
        worker.execute(()->{
            String message;
            try{message=CaptureService.recoverInterrupted(this);}
            catch(Exception e){message="上次录音待恢复，可在录音室重试";}
            String result=message;
            runOnUiThread(()->{
                if(destroyed)return;
                recovering=false;
                if(!result.isEmpty()){toast(result);scan();updateCapture();}
            });
        });
    }
    private void exportUnrecovered(){
        worker.execute(()->{
            try{
                List<Recording> rows=CaptureRecovery.originals(this);
                runOnUiThread(()->{
                    if(destroyed)return;
                    if(rows.isEmpty()){toast("暂无待备份的音频文件");return;}
                    beginExport(rows);
                });
            }catch(Exception e){runOnUiThread(()->{if(!destroyed)toast("暂时无法读取待恢复录音");});}
        });
    }
    private void addRecoveryActions(LinearLayout body){
        recoveryActions=line();
        equally(recoveryActions,button("重试恢复录音",this::recoverCaptures));
        equally(recoveryActions,button("备份原始文件",this::exportUnrecovered));
        recoveryActions.setVisibility(View.GONE);
        body.addView(recoveryActions);
    }
    private int dp(int n){return UiStyle.dp(this,n);}
    private TextView text(String value,int size,int color){TextView v=new TextView(this);v.setText(value);v.setTextSize(size);v.setTextColor(color);v.setFontFeatureSettings("tnum");return v;}
    private TextView bold(String value,int size,int color){TextView v=text(value,size,color);v.setTypeface(null,Typeface.BOLD);return v;}
    private static void setTextIfChanged(TextView view,CharSequence value){
        if(!android.text.TextUtils.equals(view.getText(),value))view.setText(value);
    }
    private TextView readoutLine(TextView view){
        view.setSingleLine(true);
        view.setEllipsize(android.text.TextUtils.TruncateAt.END);
        // Switching between Latin digits, note names and Chinese must not change the line height.
        view.setFallbackLineSpacing(false);
        return view;
    }
    private LinearLayout column(){LinearLayout v=new LinearLayout(this);v.setOrientation(LinearLayout.VERTICAL);v.setClipChildren(false);v.setClipToPadding(false);return v;}
    private LinearLayout line(){LinearLayout v=new LinearLayout(this);v.setGravity(Gravity.CENTER_VERTICAL);v.setClipChildren(false);v.setClipToPadding(false);return v;}
    private GradientDrawable background(int color,int radius){return UiStyle.shape(this,color,radius,Color.TRANSPARENT);}
    private void surface(View v,int color,int radius){v.setBackground(UiStyle.shape(this,color,radius,color==Color.WHITE?LINE:Color.TRANSPARENT));}
    private void gap(LinearLayout parent,int height){parent.addView(new View(this),new LinearLayout.LayoutParams(1,dp(height)));}
    private Button button(String label,Runnable action){return UiStyle.button(this,label,action,false);}
    private Button primary(String label,Runnable action){return UiStyle.button(this,label,action,true);}
    private void equally(LinearLayout row,View v){LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(0,dp(48),1);p.setMargins(dp(3),0,dp(3),0);row.addView(v,p);}
    private View iconButton(int kind,String label,Runnable action){
        return iconButton(kind,label,TEAL,action);
    }
    private View iconButton(int kind,String label,int tint,Runnable action){
        FrameLayout frame=new FrameLayout(this);
        frame.addView(new IconView(this,kind,tint),new FrameLayout.LayoutParams(dp(22),dp(22),Gravity.CENTER));
        frame.setContentDescription(label);
        frame.setFocusable(true);
        frame.setBackground(UiStyle.ripple(this,Color.TRANSPARENT,14,Color.TRANSPARENT));
        frame.setOnClickListener(v->action.run());
        frame.setLayoutParams(new LinearLayout.LayoutParams(dp(48),dp(48)));
        return frame;
    }
    private IconView iconTile(int kind){
        IconView icon=new IconView(this,kind,TEAL);
        surface(icon,SELECTED,13);
        icon.setPadding(dp(9),dp(9),dp(9),dp(9));
        return icon;
    }
    private LinearLayout padded(){LinearLayout v=column();v.setPadding(dp(16),0,dp(16),0);return v;}
    private ListView list(){ListView v=new ListView(this);v.setDivider(null);v.setClipToPadding(false);v.setPadding(0,dp(8),0,dp(16));v.setSelector(android.R.color.transparent);return v;}
    private View emptyList(ListView list,String title,int kind){
        FrameLayout frame=new FrameLayout(this);
        frame.addView(list,new FrameLayout.LayoutParams(-1,-1));
        LinearLayout empty=column();
        empty.setGravity(Gravity.CENTER);
        empty.addView(iconTile(kind),new LinearLayout.LayoutParams(dp(52),dp(52)));
        gap(empty,12);
        TextView heading=bold(title,16,MUTED);
        heading.setGravity(Gravity.CENTER);
        empty.addView(heading);
        frame.addView(empty,new FrameLayout.LayoutParams(-1,-1));
        list.setEmptyView(empty);
        return frame;
    }
    private void buildUi(){
        LinearLayout root=column();root.setBackgroundColor(BG);setContentView(root);
        root.setOnApplyWindowInsetsListener((v,insets)->{int top,bottom,left,right;if(Build.VERSION.SDK_INT>=30){android.graphics.Insets b=insets.getInsets(WindowInsets.Type.systemBars()|WindowInsets.Type.displayCutout());top=b.top;bottom=b.bottom;left=b.left;right=b.right;}else{top=insets.getSystemWindowInsetTop();bottom=insets.getSystemWindowInsetBottom();left=insets.getSystemWindowInsetLeft();right=insets.getSystemWindowInsetRight();}v.setPadding(left,top,right,bottom);return insets;});
        LinearLayout header=line();
        mainHeader=header;
        header.setPadding(dp(16),dp(8),dp(8),dp(10));
        pageTitle=bold("录音库",30,INK);
        pageTitle.setGravity(Gravity.CENTER_VERTICAL);
        pageTitle.setSingleLine(true);
        pageTitle.setEllipsize(android.text.TextUtils.TruncateAt.END);
        pageTitle.setAccessibilityHeading(true);
        header.addView(pageTitle,new LinearLayout.LayoutParams(0,-2,1));
        importAction=primary("＋ 导入",this::chooseFiles);
        savePresetAction=primary("＋ 保存当前",this::saveQueuePreset);
        header.addView(importAction);
        header.addView(savePresetAction);
        header.addView(iconButton(IconView.MORE,"当前页面选项",this::pageMenu));
        root.addView(header);
        exportBanner=text("",12,TEAL);exportBanner.setPadding(dp(16),dp(8),dp(16),dp(8));exportBanner.setBackgroundColor(SELECTED);exportBanner.setVisibility(View.GONE);root.addView(exportBanner);
        FrameLayout content=new FrameLayout(this);root.addView(content,new LinearLayout.LayoutParams(-1,0,1));
        pages[LIBRARY]=buildLibraryPage();pages[STUDIO]=buildStudioPage();pages[PLAYER]=buildPlayerPage();pages[PRESETS]=buildPresetPage();for(View v:pages)content.addView(v,new FrameLayout.LayoutParams(-1,-1));
        buildMiniPlayer(root);
        buildNavigation(root);
    }
    private void buildMiniPlayer(LinearLayout root){
        miniPlayer=line();
        miniPlayer.setPadding(dp(10),dp(5),dp(6),dp(5));
        surface(miniPlayer,Color.WHITE,18);
        miniPlayer.addView(iconTile(IconView.WAVE),new LinearLayout.LayoutParams(dp(42),dp(42)));
        LinearLayout info=column();
        info.setPadding(dp(10),0,dp(4),0);
        info.setMinimumHeight(dp(48));
        info.setGravity(Gravity.CENTER_VERTICAL);
        miniTitle=readoutLine(bold("未播放",14,INK));
        miniSubtitle=text("",11,MUTED);
        info.addView(miniTitle);
        info.addView(miniSubtitle);
        info.setOnClickListener(v->showPage(PLAYER));
        miniPlayer.addView(info,new LinearLayout.LayoutParams(0,-2,1));
        miniPlay=primary("播放",this::togglePlay);
        miniPlayer.addView(miniPlay,new LinearLayout.LayoutParams(-2,dp(48)));
        LinearLayout.LayoutParams params=new LinearLayout.LayoutParams(-1,-2);
        params.setMargins(dp(12),0,dp(12),dp(8));
        root.addView(miniPlayer,params);
    }
    private void buildNavigation(LinearLayout root){
        LinearLayout nav=line();
        bottomNavigation=nav;
        nav.setBaselineAligned(false);
        nav.setPadding(dp(8),dp(6),dp(8),dp(4));
        surface(nav,Color.WHITE,0);
        String[] labels={"录音库","录音室","播放","预设"};
        int[] icons={IconView.LIBRARY,IconView.MIC,IconView.PLAY,IconView.PRESETS};
        for(int i=0;i<labels.length;i++){
            final int target=i;
            LinearLayout item=column();
            item.setMinimumHeight(dp(52));
            item.setGravity(Gravity.CENTER);
            item.setBackground(UiStyle.ripple(this,Color.TRANSPARENT,14,Color.TRANSPARENT));
            navIcons[i]=new IconView(this,icons[i],MUTED);
            navIcons[i].setPadding(0,dp(3),0,dp(3));
            item.addView(navIcons[i],new LinearLayout.LayoutParams(dp(56),dp(30)));
            gap(item,4);
            navLabels[i]=text(labels[i],11,MUTED);
            navLabels[i].setGravity(Gravity.CENTER);
            navLabels[i].setSingleLine(true);
            navLabels[i].setIncludeFontPadding(false);
            item.addView(navLabels[i],new LinearLayout.LayoutParams(-1,-2));
            item.setContentDescription(labels[i]+"页面");
            item.setFocusable(true);
            item.setOnClickListener(v->showPage(target));
            navItems[i]=item;
            nav.addView(item,new LinearLayout.LayoutParams(0,-2,1));
        }
        root.addView(nav);
    }
    private View buildLibraryPage(){
        LinearLayout body=padded();
        LinearLayout searchRow=line();
        surface(searchRow,Color.WHITE,15);
        searchRow.setPadding(dp(12),0,dp(8),0);
        searchRow.addView(new IconView(this,IconView.SEARCH,MUTED),new LinearLayout.LayoutParams(dp(22),dp(22)));
        search=new EditText(this);
        search.setSingleLine(true);
        search.setTextSize(15);
        search.setTextColor(INK);
        search.setHintTextColor(MUTED);
        search.setHint("搜索录音名称");
        search.setPadding(dp(8),0,dp(4),0);
        search.setBackgroundColor(Color.TRANSPARENT);
        searchRow.addView(search,new LinearLayout.LayoutParams(0,dp(50),1));
        body.addView(searchRow);
        search.addTextChangedListener(new android.text.TextWatcher(){public void beforeTextChanged(CharSequence s,int a,int c,int f){}public void onTextChanged(CharSequence s,int a,int b,int c){renderRows();}public void afterTextChanged(android.text.Editable s){}});
        gap(body,8);
        LinearLayout folderRow=line();
        folderSelector=button("全部文件夹 ▾",this::showFolderPicker);
        folderSelector.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);
        folderSelector.setBackground(UiStyle.ripple(this,Color.WHITE,13,LINE));
        folderRow.addView(folderSelector,new LinearLayout.LayoutParams(0,dp(48),1));
        View addFolder=iconButton(IconView.FOLDER,"新建文件夹",()->createFolder(null));
        addFolder.setBackground(UiStyle.ripple(this,SOFT,13,Color.TRANSPARENT));
        LinearLayout.LayoutParams addFolderParams=new LinearLayout.LayoutParams(dp(48),dp(48));
        addFolderParams.leftMargin=dp(6);
        folderRow.addView(addFolder,addFolderParams);
        body.addView(folderRow);
        filters=new FlowLayout(this);
        for(String source:new String[]{"全部",SourceRules.APP,SourceRules.RECORDER,SourceRules.CALL,SourceRules.OTHER}){
            Button chip=button(source,()->{category=source;renderRows();});
            chip.setTextSize(12);
            chip.setPadding(dp(9),0,dp(9),0);
            chip.setTag(source);
            ViewGroup.MarginLayoutParams params=new ViewGroup.MarginLayoutParams(-2,-2);
            params.rightMargin=dp(4);
            filters.addView(chip,params);
        }
        body.addView(filters,new LinearLayout.LayoutParams(-1,-2));
        status=text("扫描中",12,MUTED);
        status.setPadding(dp(2),dp(2),0,dp(2));
        body.addView(status);
        selectionBar=line();
        surface(selectionBar,SELECTED,14);
        selectionBar.setPadding(dp(12),0,dp(4),0);
        selection=text("",13,TEAL);
        selectionBar.addView(selection,new LinearLayout.LayoutParams(0,-2,1));
        selectionBar.addView(button("选项",this::showActions));
        body.addView(selectionBar);
        ListView list=list();
        libraryAdapter=new RecordingAdapter(false);
        list.setAdapter(libraryAdapter);
        body.addView(emptyList(list,"暂无录音",IconView.LIBRARY),new LinearLayout.LayoutParams(-1,0,1));
        return body;
    }
    private boolean landscape(){return getResources().getConfiguration().orientation==android.content.res.Configuration.ORIENTATION_LANDSCAPE;}
    private View graph(){FrameLayout frame=new FrameLayout(this);surface(frame,0xff102f2a,14);frame.setClipToOutline(true);waveformView=new WaveformView(this);spectrumView=new SpectrogramView(this);frame.addView(waveformView,new FrameLayout.LayoutParams(-1,-1));frame.addView(spectrumView,new FrameLayout.LayoutParams(-1,-1));return frame;}
    private LinearLayout displayModes(){LinearLayout row=line();waveModeButton=button("波形",()->setAnalysisDisplay("wave"));spectrumModeButton=button("声谱图",()->setAnalysisDisplay("spectrum"));equally(row,waveModeButton);equally(row,spectrumModeButton);return row;}
    private LinearLayout analysisCards(){
        LinearLayout panel=column();pitchCard=column();harmonicCard=column();stabilityCard=column();
        for(LinearLayout card:new LinearLayout[]{pitchCard,harmonicCard,stabilityCard}){surface(card,Color.WHITE,20);card.setPadding(dp(16),dp(14),dp(16),dp(12));LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(-1,-2);p.topMargin=dp(12);panel.addView(card,p);}
        LinearLayout pitchHeading=line();pitchHeading.addView(bold("音高轨迹",14,INK),new LinearLayout.LayoutParams(0,-2,1));pitchAxisButton=button(notePitchAxis()?"坐标：音名":"坐标：Hz",this::choosePitchAxis);pitchAxisButton.setContentDescription("切换音高轨迹坐标");pitchHeading.addView(pitchAxisButton);pitchCard.addView(pitchHeading);pitchTrace=new PitchTraceView(this);pitchTrace.setNoteAxis(notePitchAxis());pitchCard.addView(pitchTrace,new LinearLayout.LayoutParams(-1,dp(notePitchAxis()?280:108)));
        harmonicCard.addView(bold("泛音幅度 · 相对基频 dB",14,INK));harmonicReadout=readoutLine(text("—",12,MUTED));harmonicCard.addView(harmonicReadout,new LinearLayout.LayoutParams(-1,-2));harmonicsView=new HarmonicsView(this);harmonicCard.addView(harmonicsView,new LinearLayout.LayoutParams(-1,dp(132)));
        stabilityCard.addView(bold("声音稳定性 · 最近 5 秒",14,INK));gap(stabilityCard,8);
        pitchVariation=stabilityRow("音高波动");gap(stabilityCard,4);
        levelVariation=stabilityRow("非静音响度波动");gap(stabilityCard,4);
        voicedRatio=stabilityRow("有效音高");
        return panel;
    }
    private TextView stabilityRow(String label){
        LinearLayout row=line();row.setBaselineAligned(false);
        row.addView(text(label,14,INK),new LinearLayout.LayoutParams(0,-2,3));
        TextView value=readoutLine(text("—",14,INK));value.setGravity(Gravity.END|Gravity.CENTER_VERTICAL);
        row.addView(value,new LinearLayout.LayoutParams(0,-2,2));
        stabilityCard.addView(row,new LinearLayout.LayoutParams(-1,-2));
        return value;
    }
    private View buildStudioPage(){
        if(landscape())return buildLandscapeStudio();
        ScrollView scroll=new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout body=padded();
        body.setPadding(dp(16),0,dp(16),dp(24));
        scroll.addView(body);
        LinearLayout hero=column();
        hero.setPadding(dp(12),dp(8),dp(12),dp(10));
        hero.setBackground(UiStyle.darkCard(this));
        LinearLayout phaseRow=line();
        studioPhase=text("准备就绪",13,MINT);
        studioPhase.setPadding(dp(6),0,dp(4),0);
        phaseRow.addView(studioPhase,new LinearLayout.LayoutParams(0,-2,1));
        phaseRow.addView(button("横屏",this::enterLandscape));
        hero.addView(phaseRow);
        studioTimer=readoutLine(bold("00:00",42,Color.WHITE));
        studioTimer.setGravity(Gravity.CENTER);
        hero.addView(studioTimer,new LinearLayout.LayoutParams(-1,-2));
        studioName=readoutLine(text("",12,0xffc6ded3));
        studioName.setGravity(Gravity.CENTER);
        hero.addView(studioName);
        pitchReadout=readoutLine(bold("— Hz",15,MINT));
        pitchReadout.setGravity(Gravity.CENTER);
        hero.addView(pitchReadout,new LinearLayout.LayoutParams(-1,-2));
        gap(hero,8);
        hero.addView(graph(),new LinearLayout.LayoutParams(-1,dp(148)));
        gap(hero,6);
        hero.addView(displayModes());
        body.addView(hero);

        gap(body,12);
        LinearLayout captureActions=line();
        captureToggle=primary("开始长录音",this::toggleCapture);
        captureActions.addView(captureToggle,new LinearLayout.LayoutParams(0,dp(56),3));
        trialToggle=button("开始试音",this::toggleTrial);
        LinearLayout.LayoutParams trialAction=new LinearLayout.LayoutParams(0,dp(56),2);
        trialAction.leftMargin=dp(8);
        captureActions.addView(trialToggle,trialAction);
        body.addView(captureActions);
        gap(body,6);
        captureFinish=button("结束并保存整组队列",this::confirmFinish);
        body.addView(captureFinish,new LinearLayout.LayoutParams(-1,dp(48)));
        gap(body,12);

        LinearLayout formatRow=line();
        surface(formatRow,Color.WHITE,16);
        formatRow.setPadding(dp(12),dp(4),dp(4),dp(4));
        formatRow.addView(bold("录音格式",13,INK),new LinearLayout.LayoutParams(0,-2,1));
        formatButton=button(CaptureFormat.M4A.label,this::chooseCaptureFormat);
        formatRow.addView(formatButton);
        body.addView(formatRow);
        gap(body,8);
        LinearLayout stats=line();
        studioCount=bold("0 段已保存",14,INK);
        studioTotal=text("累计 00:00",13,MUTED);
        stats.addView(studioCount,new LinearLayout.LayoutParams(0,-2,1));
        stats.addView(studioTotal);
        body.addView(stats);
        captureSummary=text("",12,TEAL);
        body.addView(captureSummary);
        captureDetail=text("",12,MUTED);
        body.addView(captureDetail);
        addRecoveryActions(body);
        gap(body,10);
        LinearLayout tools=line();equally(tools,button("分析设置",this::showAnalysisSettings));equally(tools,button("钢琴",this::showPiano));body.addView(tools);analysisPanel=analysisCards();body.addView(analysisPanel);gap(body,18);
        LinearLayout section=line();section.addView(bold("本次录音片段",17,INK),new LinearLayout.LayoutParams(0,-2,1));section.addView(iconButton(IconView.SHARE,"发送本次已保存片段",()->transferSession(true)));section.addView(iconButton(IconView.EXPORT,"保存本次已保存片段到手机",()->transferSession(false)));body.addView(section);studioClips=column();body.addView(studioClips);return scroll;
    }
    private View buildLandscapeStudio(){
        LinearLayout body=column();body.setPadding(dp(8),dp(4),dp(8),dp(4));body.setBackgroundColor(FOREST);
        LinearLayout top=line();studioPhase=text("准备就绪",11,MINT);studioPhase.setGravity(Gravity.CENTER_VERTICAL);top.addView(studioPhase,new LinearLayout.LayoutParams(0,dp(40),1));pitchReadout=readoutLine(bold("— Hz",18,Color.WHITE));pitchReadout.setGravity(Gravity.CENTER);top.addView(pitchReadout,new LinearLayout.LayoutParams(0,dp(40),2));studioTimer=bold("00:00",18,Color.WHITE);studioTimer.setPadding(dp(8),0,dp(8),0);top.addView(studioTimer);top.addView(button("竖屏",()->setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT)));body.addView(top);
        body.addView(graph(),new LinearLayout.LayoutParams(-1,0,1));
        gap(body,5);
        LinearLayout modes=line();
        waveModeButton=button("波形",()->setAnalysisDisplay("wave"));
        spectrumModeButton=button("声谱图",()->setAnalysisDisplay("spectrum"));
        for(Button b:new Button[]{waveModeButton,spectrumModeButton,button("分析",this::showAnalysisSettings),
                button("数据",this::showAnalysisPanel),button("钢琴",this::showPiano),button("文件",()->showPage(LIBRARY))}){
            LinearLayout.LayoutParams params=new LinearLayout.LayoutParams(-2,dp(48));
            params.rightMargin=dp(6);
            modes.addView(b,params);
        }
        body.addView(modes);
        gap(body,6);
        LinearLayout controls=line();captureToggle=primary("录音",this::toggleCapture);captureFinish=button("结束",this::confirmFinish);formatButton=button(CaptureFormat.M4A.label,this::chooseCaptureFormat);LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(dp(120),dp(48));p.rightMargin=dp(6);controls.addView(captureToggle,p);controls.addView(captureFinish,new LinearLayout.LayoutParams(dp(80),dp(48)));LinearLayout.LayoutParams f=new LinearLayout.LayoutParams(dp(110),dp(48));f.leftMargin=dp(6);controls.addView(formatButton,f);trialToggle=button("试音",this::toggleTrial);LinearLayout.LayoutParams trialP=new LinearLayout.LayoutParams(dp(106),dp(48));trialP.leftMargin=dp(6);controls.addView(trialToggle,trialP);studioCount=text("0 段已保存",12,MINT);studioCount.setPadding(dp(12),0,0,0);studioCount.setGravity(Gravity.CENTER_VERTICAL);controls.addView(studioCount,new LinearLayout.LayoutParams(0,dp(48),1));body.addView(controls);
        addRecoveryActions(body);
        studioName=text("",12,MINT);studioTotal=text("",12,MINT);captureSummary=text("",12,MINT);captureDetail=text("",12,MINT);studioClips=column();analysisPanel=analysisCards();return body;
    }
    private void enterLandscape(){showPage(STUDIO);setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);}
    private void showPiano(){if(pianoDialog!=null&&pianoDialog.isShowing())return;pianoDialog=new PianoDialog(this);pianoDialog.show();}
    private void showAnalysisPanel(){if(!landscape())return;if(analysisDialog!=null&&analysisDialog.isShowing())return;ScrollView scroll=new ScrollView(this);if(analysisPanel.getParent()instanceof ViewGroup)((ViewGroup)analysisPanel.getParent()).removeView(analysisPanel);scroll.addView(analysisPanel);analysisDialog=new AlertDialog.Builder(this).setTitle("实时分析").setView(scroll).setNegativeButton("关闭",null).create();analysisDialog.setOnDismissListener(d->{scroll.removeView(analysisPanel);analysisDialog=null;});analysisDialog.show();}
    private boolean notePitchAxis(){return getSharedPreferences("analysis_settings",0).getBoolean("pitch_note_axis",false);}
    private void choosePitchAxis(){new AlertDialog.Builder(this).setTitle("音高轨迹坐标").setSingleChoiceItems(new String[]{"频率（Hz）","科学音高记谱（A4 / C5）"},notePitchAxis()?1:0,(d,w)->{getSharedPreferences("analysis_settings",0).edit().putBoolean("pitch_note_axis",w==1).apply();refreshPitchAxis();d.dismiss();}).setNegativeButton("取消",null).show();}
    private void refreshPitchAxis(){
        boolean notes=notePitchAxis();
        if(pitchTrace.isNoteAxis()==notes)return;
        pitchTrace.setNoteAxis(notes);pitchAxisButton.setText(notes?"坐标：音名":"坐标：Hz");
        ViewGroup.LayoutParams params=pitchTrace.getLayoutParams();params.height=dp(notes?280:108);pitchTrace.setLayoutParams(params);
    }
    private boolean analysisOption(String key){return getSharedPreferences("analysis_settings",0).getBoolean(key,true);}
    private void setAnalysisDisplay(String mode){getSharedPreferences("analysis_settings",0).edit().putString("display",mode).apply();configureAnalysis();updateAnalysis();}
    private void showAnalysisSettings(){String[] keys={"pitch","harmonics","stability"};boolean[] values={analysisOption("pitch"),analysisOption("harmonics"),analysisOption("stability")};new AlertDialog.Builder(this).setTitle("分析设置").setMultiChoiceItems(new String[]{"音高追踪","泛音分析","稳定性分析"},values,(d,w,checked)->{getSharedPreferences("analysis_settings",0).edit().putBoolean(keys[w],checked).apply();configureAnalysis();updateAnalysis();}).setPositiveButton("关闭",null).show();}
    private void configureAnalysis(){boolean pitch=analysisOption("pitch"),harmonics=analysisOption("harmonics"),stability=analysisOption("stability"),spectrum=getSharedPreferences("analysis_settings",0).getString("display","wave").equals("spectrum");boolean visible=foreground&&page==STUDIO;CaptureService.configureAnalysis(visible&&(spectrum||pitch||harmonics||stability),visible&&(pitch||harmonics||stability),visible);if(trial!=null)trial.configure(visible&&(spectrum||pitch||harmonics||stability),visible&&(pitch||harmonics||stability));}
    private void updateAnalysis(){
        if(page!=STUDIO||spectrumView==null)return;boolean pitch=analysisOption("pitch"),harmonics=analysisOption("harmonics"),stability=analysisOption("stability"),spectrum=getSharedPreferences("analysis_settings",0).getString("display","wave").equals("spectrum");
        waveformView.setVisibility(spectrum?View.GONE:View.VISIBLE);spectrumView.setVisibility(spectrum?View.VISIBLE:View.GONE);for(Button b:new Button[]{waveModeButton,spectrumModeButton}){boolean selected=b==spectrumModeButton?spectrum:!spectrum;if(b.getTag()==null||b.isSelected()!=selected){b.setTag(Boolean.TRUE);b.setSelected(selected);b.setTextColor(selected?FOREST:MINT);b.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33ffffff),background(selected?MINT:0xff285343,14),null));}}
        LiveAnalysis.Snapshot data=trial.hasSession()?trial.snapshot():CaptureService.analysisSnapshot();boolean recording=trial.running()||recordingForGraph;int flags=(pitch?1:0)|(harmonics?2:0)|(stability?4:0)|(spectrum?8:0)|(recording?16:0);if(data==displayedAnalysis&&flags==displayedAnalysisFlags)return;displayedAnalysis=data;displayedAnalysisFlags=flags;SoundFrame f=data.latest();if(recording&&f!=null&&f.segment!=data.segment)f=null;
        if(spectrum)spectrumView.setSnapshot(data,pitch);pitchReadout.setVisibility(pitch?View.VISIBLE:View.GONE);setTextIfChanged(pitchReadout,f!=null&&f.pitchHz>0?String.format(Locale.ROOT,"%.1f Hz  %s  %+.0f 音分",f.pitchHz,PitchDetector.note(f.pitchHz),PitchDetector.noteCents(f.pitchHz)):"— Hz");
        pitchCard.setVisibility(pitch?View.VISIBLE:View.GONE);harmonicCard.setVisibility(harmonics?View.VISIBLE:View.GONE);stabilityCard.setVisibility(stability?View.VISIBLE:View.GONE);pitchTrace.setSnapshot(data);harmonicsView.setFrame(f);setTextIfChanged(harmonicReadout,f!=null&&f.pitchHz>0?String.format(Locale.ROOT,"H1 %.1f Hz",f.pitchHz):"—");
        StabilityMetrics m=f==null?null:f.stability;
        setTextIfChanged(pitchVariation,metric(m==null?Double.NaN:m.pitchStdCents,"音分"));
        setTextIfChanged(levelVariation,metric(m==null?Double.NaN:m.levelStdDb,"dB"));
        setTextIfChanged(voicedRatio,m!=null&&m.frames>=8?String.format(Locale.ROOT,"%.0f%%",m.voicedFraction*100):"—");
    }
    private String metric(double value,String unit){return Double.isFinite(value)?String.format(Locale.ROOT,"%.1f %s",value,unit):"—";}
    private View buildPlayerPage(){
        LinearLayout body=padded();ListView list=list();LinearLayout header=column();
        LinearLayout hero=column();hero.setPadding(dp(14),dp(12),dp(14),dp(14));hero.setBackground(UiStyle.darkCard(this));
        LinearLayout caption=line();caption.addView(iconTile(IconView.WAVE),new LinearLayout.LayoutParams(dp(42),dp(42)));
        caption.addView(new View(this),new LinearLayout.LayoutParams(0,1,1));
        repeat=button("顺序播放",this::choosePlaybackMode);caption.addView(repeat);hero.addView(caption);gap(hero,12);
        now=bold("未播放",24,Color.WHITE);now.setMaxLines(2);now.setEllipsize(android.text.TextUtils.TruncateAt.END);hero.addView(now);gap(hero,10);
        seek=new SeekBar(this);seek.setMax(1000);seek.setContentDescription("播放进度");seek.setProgressTintList(ColorStateList.valueOf(MINT));seek.setThumbTintList(ColorStateList.valueOf(MINT));seek.setProgressBackgroundTintList(ColorStateList.valueOf(0xff71968a));hero.addView(seek,new LinearLayout.LayoutParams(-1,dp(48)));
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){public void onStartTrackingTouch(SeekBar b){dragging=true;}public void onStopTrackingTouch(SeekBar b){if(player!=null&&player.getDuration()>0)player.seekTo(player.getDuration()*b.getProgress()/1000);dragging=false;}public void onProgressChanged(SeekBar b,int p,boolean from){}});
        clock=text("00:00 / 00:00",12,0xffd0e5db);hero.addView(clock);gap(hero,10);
        LinearLayout controls=line();
        controls.setGravity(Gravity.CENTER);
        controls.addView(iconButton(IconView.PREVIOUS,"上一首",MINT,()->{if(player!=null)player.seekToPreviousMediaItem();}));
        play=button("播放",this::togglePlay);
        play.setBackground(UiStyle.ripple(this,MINT,18,Color.TRANSPARENT));
        play.setTextColor(FOREST);
        LinearLayout.LayoutParams playP=new LinearLayout.LayoutParams(dp(112),dp(54));
        playP.setMargins(dp(12),0,dp(12),0);
        controls.addView(play,playP);
        controls.addView(iconButton(IconView.NEXT,"下一首",MINT,()->{if(player!=null)player.seekToNextMediaItem();}));
        hero.addView(controls);header.addView(hero);gap(header,12);
        LinearLayout section=line();section.addView(bold("播放队列",17,INK),new LinearLayout.LayoutParams(0,-2,1));section.addView(button("管理队列",this::showActions));header.addView(section);gap(header,8);
        list.addHeaderView(header,null,false);queueAdapter=new RecordingAdapter(true);list.setAdapter(queueAdapter);body.addView(list,new LinearLayout.LayoutParams(-1,-1));return body;
    }
    private View buildPresetPage(){
        LinearLayout body=padded();
        ListView list=list();
        presetAdapter=new PresetAdapter();
        list.setAdapter(presetAdapter);
        body.addView(emptyList(list,"暂无预设",IconView.PRESETS),new LinearLayout.LayoutParams(-1,0,1));
        return body;
    }
    private void showPage(int target){if(target!=STUDIO&&trial!=null)trial.stop();page=Math.max(LIBRARY,Math.min(PRESETS,target));queueView=page==PLAYER;if(page!=LIBRARY){search.clearFocus();android.view.inputmethod.InputMethodManager keyboard=(android.view.inputmethod.InputMethodManager)getSystemService(INPUT_METHOD_SERVICE);if(keyboard!=null)keyboard.hideSoftInputFromWindow(search.getWindowToken(),0);}configureAnalysis();handler.removeCallbacks(analysisTicker);if(foreground&&page==STUDIO)handler.post(analysisTicker);render();if(page==STUDIO)updateCapture();}
    private void pageMenu(){
        if(page==LIBRARY)new AlertDialog.Builder(this).setTitle("录音库").setItems(new String[]{"扫描本地录音","授权录音文件夹","导入音频","选择与排序","管理文件夹","恢复移出软件的录音","使用帮助","关于"},(d,w)->{if(w==0)requestScan();else if(w==1)chooseTree();else if(w==2)chooseFiles();else if(w==3)showActions();else if(w==4)manageFolders();else if(w==5){library.restoreHidden();scan();}else if(w==6)help();else about();}).show();
        else if(page==PLAYER)showActions();
        else{
            boolean presets=page==PRESETS;
            new AlertDialog.Builder(this).setItems(new String[]{presets?"保存当前播放队列":"录音格式","使用帮助","关于"},(d,w)->{
                if(w==0){if(presets)saveQueuePreset();else chooseCaptureFormat();}
                else if(w==1)help();else about();
            }).show();
        }
    }

    private void about(){
        String version=getString(R.string.about_version_unknown);
        try{
            android.content.pm.PackageInfo info=getPackageManager().getPackageInfo(getPackageName(),0);
            if(info.versionName!=null)version=getString(R.string.about_version,info.versionName,info.getLongVersionCode());
        }catch(PackageManager.NameNotFoundException ignored){}
        AlertDialog dialog=new AlertDialog.Builder(this).setTitle(R.string.about_title)
                .setMessage(getString(R.string.about_details,version,PROJECT_URL))
                .setPositiveButton(R.string.about_open_github,null)
                .setNeutralButton(R.string.about_copy_url,(d,w)->{
                    ClipboardManager clipboard=getSystemService(ClipboardManager.class);
                    clipboard.setPrimaryClip(ClipData.newPlainText("GitHub",PROJECT_URL));
                    if(Build.VERSION.SDK_INT<33)toast(getString(R.string.about_url_copied));
                }).setNegativeButton("关闭",null).show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->openProject(dialog));
    }

    private void openProject(AlertDialog dialog){
        try{
            startActivity(new Intent(Intent.ACTION_VIEW,Uri.parse(PROJECT_URL)));
            dialog.dismiss();
        }catch(ActivityNotFoundException e){toast(getString(R.string.about_no_browser));}
    }

    private void connect(){
        future=new MediaController.Builder(this,new SessionToken(this,new ComponentName(this,PlaybackService.class))).buildAsync();
        future.addListener(()->{try{player=future.get();if(destroyed)return;player.addListener(new Player.Listener(){
            @Override public void onEvents(Player p,Player.Events events){updatePlayer();if(events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION))renderRows();}
            @Override public void onPlayerError(PlaybackException e){toast("这段音频无法播放：文件可能已移动、授权失效或格式不支持");}
        });updatePlayer();}catch(Exception e){toast("播放器连接失败，请重开应用");}},getMainExecutor());
    }
    private void updatePlayer(){if(player==null||destroyed)return;
        MediaItem item=player.getCurrentMediaItem();CharSequence title=item==null?"未播放":item.mediaMetadata.title;
        boolean playing=player.isPlaying();String action=playing?"暂停":"播放";
        setTextIfChanged(now,title);setTextIfChanged(miniTitle,title);setTextIfChanged(play,action);setTextIfChanged(miniPlay,action);
        setTextIfChanged(miniSubtitle,item==null?"":playing?"播放中":"已暂停");
        updateMiniPlayerVisibility();
        setTextIfChanged(repeat,player.getRepeatMode()==Player.REPEAT_MODE_ONE?"单曲循环":player.getShuffleModeEnabled()?"乱序播放":"顺序播放");
        long duration=Math.max(0,player.getDuration()),position=Math.max(0,player.getCurrentPosition());setTextIfChanged(clock,time(position)+" / "+time(duration));
        seek.setEnabled(duration>0);if(!dragging)seek.setProgress(duration>0?(int)(position*1000/duration):0);
    }
    private static String time(long ms){long s=Math.max(0,ms/1000);return s>=3600?String.format(Locale.ROOT,"%d:%02d:%02d",s/3600,s/60%60,s%60):String.format(Locale.ROOT,"%02d:%02d",s/60,s%60);}
    private boolean canPlay(){CaptureJournal s=CaptureJournal.read(this);if(CaptureService.running&&s!=null&&s.active!=null){toast("请先暂停录音再播放，避免把扬声器声音录入");return false;}return true;}
    private void togglePlay(){if(player==null){toast("播放器正在连接");return;}if(player.isPlaying()){player.pause();return;}if(!canPlay())return;if(player.getMediaItemCount()==0){if(queue.isEmpty()){toast("先勾选录音并加入队列");return;}applyQueue(0,true);return;}if(player.getPlaybackState()==Player.STATE_ENDED)player.seekTo(0,0);player.prepare();player.play();}

    private void render(){
        if(pageTitle==null)return;queueView=page==PLAYER;boolean expanded=landscape()&&page==STUDIO;mainHeader.setVisibility(expanded?View.GONE:View.VISIBLE);bottomNavigation.setVisibility(expanded?View.GONE:View.VISIBLE);
        String[] names={"录音库","录音室","播放","预设队列"};pageTitle.setText(names[page]);
        importAction.setVisibility(page==LIBRARY?View.VISIBLE:View.GONE);
        savePresetAction.setVisibility(page==PRESETS?View.VISIBLE:View.GONE);
        for(int i=0;i<pages.length;i++){
            boolean active=i==page;
            pages[i].setVisibility(active?View.VISIBLE:View.GONE);
            navIcons[i].setColor(active?TEAL:MUTED);
            if(navItems[i].isSelected()!=active){
                navLabels[i].setTextColor(active?TEAL:MUTED);
                navLabels[i].setTypeface(null,active?Typeface.BOLD:Typeface.NORMAL);
                surface(navIcons[i],active?SELECTED:Color.TRANSPARENT,15);
                navItems[i].setSelected(active);
            }
        }
        updateMiniPlayerVisibility();savedPresets=library.presets();presetAdapter.notifyDataSetChanged();renderRows();
    }
    private void updateMiniPlayerVisibility(){
        boolean visible=(page==LIBRARY||page==PRESETS)&&player!=null&&player.getCurrentMediaItem()!=null;
        miniPlayer.setVisibility(visible?View.VISIBLE:View.GONE);
    }
    private void updateSelection(){selection.setText("已选 "+selected.size()+" 段 · 按勾选顺序");selectionBar.setVisibility(selected.isEmpty()?View.GONE:View.VISIBLE);}
    private void renderRows(){
        if(libraryAdapter==null)return;String q=search.getText().toString().trim().toLowerCase(Locale.ROOT);visibleCatalog=new ArrayList<>();
        for(Recording r:catalog)if((category.equals("全部")||r.source.equals(category))&&folders.matches(r.uri,folderId)&&r.name.toLowerCase(Locale.ROOT).contains(q))visibleCatalog.add(r);
        for(int i=0;i<filters.getChildCount();i++){
            Button chip=(Button)filters.getChildAt(i);
            boolean active=category.equals(chip.getTag());
            if(chip.isSelected()==active&&chip.getBackground() instanceof InsetDrawable)continue;
            chip.setSelected(active);
            chip.setTextColor(active?Color.WHITE:INK);
            chip.setBackground(new InsetDrawable(UiStyle.ripple(this,active?TEAL:Color.WHITE,18,active?Color.TRANSPARENT:LINE),0,dp(6),0,dp(6)));
            chip.setPadding(dp(9),0,dp(9),0);
        }
        folderSelector.setText(folderName(folderId)+" ▾");if(!scanning)status.setText(visibleCatalog.size()+" 段");updateSelection();libraryAdapter.notifyDataSetChanged();queueAdapter.notifyDataSetChanged();
    }
    private final class RecordingAdapter extends BaseAdapter {
        private final boolean isQueue;
        RecordingAdapter(boolean queue){isQueue=queue;}
        public int getCount(){return isQueue?Math.max(1,queue.size()):visibleCatalog.size();}
        public Recording getItem(int position){return (isQueue?queue:visibleCatalog).get(position);}
        public long getItemId(int position){return position;}
        public View getView(int position,View recycled,ViewGroup parent){
            if(isQueue&&queue.isEmpty()){TextView empty=text("队列为空",14,MUTED);empty.setPadding(dp(14),dp(28),dp(14),dp(28));empty.setOnClickListener(v->showPage(LIBRARY));return empty;}
            return recordingRow(getItem(position),position,isQueue,false);
        }
    }
    private View recordingRow(Recording r,int index,boolean inQueue,boolean studio){
        LinearLayout wrapper=column();
        wrapper.setPadding(0,0,0,dp(8));
        LinearLayout card=line();
        card.setPadding(dp(6),dp(7),dp(1),dp(7));
        boolean current=inQueue&&player!=null&&player.getCurrentMediaItemIndex()==index;
        boolean checked=!inQueue&&!studio&&selected.contains(r.uri);
        surface(card,current||checked?SELECTED:Color.WHITE,16);
        wrapper.addView(card,new LinearLayout.LayoutParams(-1,-2));
        if(!inQueue&&!studio){
            CheckBox check=new CheckBox(this);
            check.setButtonTintList(ColorStateList.valueOf(TEAL));
            check.setChecked(checked);
            check.setContentDescription("选择 "+r.name);
            check.setOnCheckedChangeListener((button,isChecked)->{
                if(isChecked)selected.add(r.uri);
                else selected.remove(r.uri);
                surface(card,isChecked?SELECTED:Color.WHITE,16);
                updateSelection();
            });
            card.addView(check,new LinearLayout.LayoutParams(dp(44),dp(48)));
        }else{
            TextView order=bold(String.format(Locale.ROOT,"%02d",index+1),14,TEAL);
            order.setGravity(Gravity.CENTER);
            card.addView(order,new LinearLayout.LayoutParams(dp(42),dp(48)));
        }
        LinearLayout info=column();
        info.setPadding(dp(4),dp(3),dp(4),dp(3));
        TextView title=bold(r.name,15,INK);
        title.setMaxLines(2);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        info.addView(title);
        gap(info,3);
        LinearLayout details=line();
        TextView source=readoutLine(text((current?"当前曲目 · ":"")+r.source,12,current?TEAL:MUTED));
        details.addView(source,new LinearLayout.LayoutParams(0,-2,1));
        if(r.duration>0){
            TextView duration=text(time(r.duration),12,MUTED);
            duration.setPadding(dp(5),0,0,0);
            details.addView(duration);
        }
        info.addView(details);
        card.addView(info,new LinearLayout.LayoutParams(0,-2,1));
        info.setOnClickListener(v->{if(inQueue){if(player!=null&&canPlay()){player.seekTo(index,0);player.prepare();player.play();}}else recordingActions(r);});
        info.setOnLongClickListener(v->{renameDialog(r);return true;});card.addView(iconButton(IconView.MORE,r.name+"的更多操作",()->{if(inQueue)queueItemActions(r,index);else recordingActions(r);}));return wrapper;
    }
    private void recordingActions(Recording r){
        new AlertDialog.Builder(this).setTitle(r.name).setItems(new String[]{"加入播放队尾","移动到文件夹","发送录音","重命名","删除录音","修正来源","文件信息","保存到手机","离线分析"},(d,w)->{
            if(w==0){queue.add(r);persistAndAppend(r);render();}else if(w==1)moveToFolder(Collections.singletonList(r));else if(w==2)beginShare(Collections.singletonList(r));else if(w==3)renameDialog(r);else if(w==4)confirmDelete(Collections.singletonList(r));else if(w==5)sourceDialog("修正录音来源",source->{library.override(r,source);library.save("catalog",catalog);renderRows();});else if(w==7)beginExport(Collections.singletonList(r));else if(w==8)startActivity(OfflineAnalysisActivity.intent(this,r));else new AlertDialog.Builder(this).setTitle(r.name).setMessage("来源："+r.source+"\n文件夹："+folderName(folders.folderOf(r.uri))+"\n位置："+r.path+"\n时长："+time(r.duration)).setPositiveButton("关闭",null).show();
        }).show();
    }
    private void queueItemActions(Recording r,int index){new AlertDialog.Builder(this).setTitle(r.name).setItems(new String[]{"播放这段","上移","下移","移动到文件夹","发送录音","重命名","移出队列","删除录音","保存到手机","离线分析"},(d,w)->{if(w==0){if(player!=null&&canPlay()){player.seekTo(index,0);player.prepare();player.play();}}else if(w==1)move(index,-1);else if(w==2)move(index,1);else if(w==3)moveToFolder(Collections.singletonList(r));else if(w==4)beginShare(Collections.singletonList(r));else if(w==5)renameDialog(r);else if(w==6)remove(index);else if(w==8)beginExport(Collections.singletonList(r));else if(w==9)startActivity(OfflineAnalysisActivity.intent(this,r));else confirmDelete(Collections.singletonList(r));}).show();}

    private final class PresetAdapter extends BaseAdapter {
        public int getCount(){return savedPresets.size();}public Preset getItem(int i){return savedPresets.get(i);}public long getItemId(int i){return i;}
        public View getView(int i,View old,ViewGroup parent){Preset p=getItem(i);LinearLayout wrapper=column();wrapper.setPadding(0,0,0,dp(8));LinearLayout card=line();card.setPadding(dp(12),dp(10),dp(2),dp(10));surface(card,Color.WHITE,16);
            card.addView(iconTile(IconView.PRESETS),new LinearLayout.LayoutParams(dp(42),dp(42)));LinearLayout info=column();info.setPadding(dp(10),0,dp(4),0);TextView title=bold(p.title,15,INK);title.setMaxLines(2);title.setEllipsize(android.text.TextUtils.TruncateAt.END);info.addView(title);gap(info,4);info.addView(text(p.rows.size()+" 段  ·  "+new java.text.SimpleDateFormat("MM月dd日 HH:mm",Locale.CHINA).format(new Date(p.created)),12,MUTED));card.addView(info,new LinearLayout.LayoutParams(0,-2,1));info.setOnClickListener(v->presetActions(p));card.addView(iconButton(IconView.MORE,p.title+"的操作",()->presetActions(p)));wrapper.addView(card);return wrapper;}
    }


    private List<Recording> selectedRows(){List<Recording> chosen=new ArrayList<>();for(String uri:selected)for(Recording r:catalog)if(uri.equals(r.uri)){chosen.add(r);break;}return chosen;}
    private void showActions(){
        if(page==PLAYER){new AlertDialog.Builder(this).setTitle("播放队列 · "+queue.size()+" 段").setItems(new String[]{"从第一首开始播放","播放模式","保存为预设","发送整个队列","清空队列","使用帮助","保存队列到手机","关于"},(d,w)->{if(w==0)applyQueue(0,true);else if(w==1)choosePlaybackMode();else if(w==2)saveQueuePreset();else if(w==3)beginShare(queue);else if(w==4)new AlertDialog.Builder(this).setMessage("清空播放队列？音频文件会保留。").setPositiveButton("清空",(a,b)->{queue.clear();library.save("queue",queue);if(player!=null)player.clearMediaItems();render();}).setNegativeButton("取消",null).show();else if(w==5)help();else if(w==6)beginExport(queue);else about();}).show();return;}
        new AlertDialog.Builder(this).setTitle("录音操作").setItems(new String[]{"将所选加入队尾","用所选替换队列并播放","移动所选到文件夹","发送所选录音","删除所选录音","选择当前筛选全部","取消全部选择","按名称排序","按时间排序","保存所选到手机"},(d,w)->{
            if(w<=1){if(player==null){toast("播放器正在连接");return;}List<Recording> chosen=selectedRows();if(chosen.isEmpty()){toast("请先勾选录音");return;}if(w==1&&!canPlay())return;
                if(w==1){queue.clear();queue.addAll(chosen);applyQueue(0,true);}else{queue.addAll(chosen);library.save("queue",queue);List<MediaItem> items=new ArrayList<>();for(Recording r:chosen)items.add(r.item());player.addMediaItems(items);}selected.clear();showPage(PLAYER);
            }else if(w==2)moveToFolder(selectedRows());else if(w==3)beginShare(selectedRows());else if(w==4)confirmDelete(selectedRows());else if(w==5){for(Recording r:visibleCatalog)selected.add(r.uri);renderRows();}else if(w==6){selected.clear();renderRows();}else if(w==9)beginExport(selectedRows());else{if(w==7)catalog.sort((a,b)->a.name.compareToIgnoreCase(b.name));else catalog.sort((a,b)->Long.compare(b.date,a.date));renderRows();}
        }).show();
    }

    private void persistAndAppend(Recording r){if(player==null){queue.remove(queue.size()-1);toast("播放器正在连接，请稍后重试");return;}library.save("queue",queue);player.addMediaItem(r.item());}
    private void applyQueue(int index,boolean start){if(queue.isEmpty()){toast("队列为空");return;}if(player==null){toast("播放器正在连接");return;}if(start&&!canPlay())return;List<MediaItem> items=new ArrayList<>();for(Recording r:queue)items.add(r.item());library.save("queue",queue);player.setMediaItems(items,index,0);player.prepare();if(start)player.play();render();}
    private void move(int i,int delta){int target=i+delta;if(target<0||target>=queue.size())return;if(player==null){toast("播放器正在连接");return;}Collections.swap(queue,i,target);player.moveMediaItem(i,target);library.save("queue",queue);render();}
    private void remove(int i){if(player==null)return;queue.remove(i);player.removeMediaItem(i);library.save("queue",queue);render();}
    private String permission(){return Build.VERSION.SDK_INT>=33?Manifest.permission.READ_MEDIA_AUDIO:Manifest.permission.READ_EXTERNAL_STORAGE;}
    private void requestScan(){if(checkSelfPermission(permission())!=PackageManager.PERMISSION_GRANTED)requestPermissions(new String[]{permission()},10);else scan();}
    @Override public void onRequestPermissionsResult(int request,String[] p,int[] results){super.onRequestPermissionsResult(request,p,results);if(request==12){if(checkSelfPermission(Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED){if(page==STUDIO){if(foreground)startTrial();else pendingTrialStart=true;}}else permissionHelp("试音需要麦克风权限，不会保存录音文件。");return;}if(request==11){if(checkSelfPermission(Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED)sendCapture(CaptureService.START);else permissionHelp("录音需要麦克风权限，请在系统设置中允许后重试。");return;}scan();if(results.length>0&&results[0]!=PackageManager.PERMISSION_GRANTED)permissionHelp("未获得音频读取权限。仍可授权文件夹或导入文件；如需自动扫描，请在系统设置中允许“音乐和音频”权限。");}
    private void permissionHelp(String message){new AlertDialog.Builder(this).setMessage(message).setPositiveButton("打开设置",(d,w)->startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:"+getPackageName())))).setNegativeButton("稍后",null).show();}
    private void scan(){if(scanning)return;scanning=true;status.setText("扫描中");worker.execute(()->{List<String> warnings=new ArrayList<>();List<Recording> result=library.scan(warnings);runOnUiThread(()->{if(destroyed)return;scanning=false;catalog=result;queue=library.load("queue");status.setText(catalog.size()+" 段");render();if(!warnings.isEmpty())toast(String.join("\n",warnings));});});}
    private interface SourceAction{void run(String source);}
    private void sourceDialog(String title,SourceAction action){String[] choices={SourceRules.APP,SourceRules.RECORDER,SourceRules.CALL,SourceRules.OTHER};new AlertDialog.Builder(this).setTitle(title).setItems(choices,(d,w)->action.run(choices[w])).setNegativeButton("取消",null).show();}
    private void chooseTree(){sourceDialog("这个文件夹存放哪类音频？",source->{treeSource=source;Intent i=new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION|Intent.FLAG_GRANT_WRITE_URI_PERMISSION|Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);startActivityForResult(i,20);});}
    private void chooseFiles(){Intent i=new Intent(Intent.ACTION_OPEN_DOCUMENT);i.setType("audio/*");i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE,true);i.addCategory(Intent.CATEGORY_OPENABLE);startActivityForResult(i,21);}
    @Override protected void onActivityResult(int request,int result,Intent data){super.onActivityResult(request,result,data);if(request==31){finishDeleteConsent(result==RESULT_OK);return;}if(request==40){if(result==RESULT_OK&&data!=null&&data.getData()!=null)performExport(data.getData());return;}if(request==30){if(result==RESULT_OK&&pendingRename!=null&&pendingRenameTitle!=null)renameFile(pendingRename,pendingRenameTitle,false);else toast("未授权修改文件，可选择仅修改软件内名称");return;}if(result!=RESULT_OK||data==null)return;
        if(request==20&&data.getData()!=null){try{getContentResolver().takePersistableUriPermission(data.getData(),Intent.FLAG_GRANT_READ_URI_PERMISSION);if((data.getFlags()&Intent.FLAG_GRANT_WRITE_URI_PERMISSION)!=0)getContentResolver().takePersistableUriPermission(data.getData(),Intent.FLAG_GRANT_WRITE_URI_PERMISSION);library.addTree(data.getData(),treeSource);scan();}catch(Exception e){toast("文件夹授权失败，请重新选择");}}
        else if(request==21){List<Uri> uris=new ArrayList<>();if(data.getClipData()!=null)for(int i=0;i<data.getClipData().getItemCount();i++)uris.add(data.getClipData().getItemAt(i).getUri());else if(data.getData()!=null)uris.add(data.getData());importUris(uris);}
    }
    @Override protected void onNewIntent(Intent intent){super.onNewIntent(intent);setIntent(intent);if("studio".equals(intent.getStringExtra("page")))showPage(STUDIO);else if("player".equals(intent.getStringExtra("page")))showPage(PLAYER);intent.removeExtra("page");handleIncoming(intent);}
    private void handleIncoming(Intent intent){List<Uri> uris=new ArrayList<>();if(Intent.ACTION_SEND.equals(intent.getAction())){Uri uri=intent.getParcelableExtra(Intent.EXTRA_STREAM);if(uri!=null)uris.add(uri);}else if(Intent.ACTION_SEND_MULTIPLE.equals(intent.getAction())){ArrayList<Uri> all=intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);if(all!=null)uris.addAll(all);}if(!uris.isEmpty()){intent.setAction(Intent.ACTION_MAIN);importUris(uris);}}
    private void importUris(List<Uri> uris){if(uris.isEmpty())return;sourceDialog("导入音频的来源",source->{status.setText("正在复制导入音频，请稍候…");worker.execute(()->{int success=0,failed=0;for(Uri uri:uris)try{library.importFile(uri,source);success++;}catch(Exception e){failed++;}final String message="已导入 "+success+" 段"+(failed>0?"，失败 "+failed+" 段（授权、空间或格式问题）":"");runOnUiThread(()->{if(!destroyed){toast(message);scan();}});});});}
    private interface NameAction{void accept(String name) throws Exception;}
    private void askName(String title,String initial,NameAction action){
        EditText input=new EditText(this);input.setSingleLine(true);input.setText(initial);input.setSelectAllOnFocus(true);input.setPadding(dp(20),dp(12),dp(20),dp(12));
        AlertDialog dialog=new AlertDialog.Builder(this).setTitle(title).setView(input).setPositiveButton("保存",null).setNegativeButton("取消",null).create();
        dialog.setOnShowListener(d->dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{try{String value=NameRules.clean(input.getText().toString());action.accept(value);dialog.dismiss();}catch(Exception e){input.setError(e.getMessage());}}));dialog.show();
    }
    private void saveQueuePreset(){
        if(queue.isEmpty()){toast("队列为空，请先选曲");return;}
        askName("保存当前队列为预设","我的队列 "+new java.text.SimpleDateFormat("MMdd-HHmm",Locale.ROOT).format(new Date()),name->{
            library.putPreset(new Preset(UUID.randomUUID().toString(),name,System.currentTimeMillis(),new ArrayList<>(queue)));render();toast("预设队列已保存，可从“预设队列”重新载入");
        });
    }
    private void showPresets(){showPage(PRESETS);}

    private void presetActions(Preset preset){
        new AlertDialog.Builder(this).setTitle(preset.title).setItems(new String[]{"载入队列","载入并播放","追加到当前队尾","发送整组录音","重命名预设","删除预设（保留录音）","保存整组到手机"},(d,w)->{
            if(w<=2){if(player==null){toast("播放器正在连接");return;}if(w==1&&!canPlay())return;
                if(w<2){queue.clear();queue.addAll(preset.rows);applyQueue(0,w==1);}else{queue.addAll(preset.rows);library.save("queue",queue);List<MediaItem> items=new ArrayList<>();for(Recording r:preset.rows)items.add(r.item());player.addMediaItems(items);}showPage(PLAYER);toast("已载入 "+preset.rows.size()+" 段录音");
            }else if(w==3)beginShare(preset.rows);else if(w==4)askName("重命名预设",preset.title,name->{preset.title=name;library.putPreset(preset);render();toast("预设已重命名");});
            else if(w==6)beginExport(preset.rows);else new AlertDialog.Builder(this).setMessage("删除“"+preset.title+"”？录音文件会保留。").setPositiveButton("删除",(a,b)->{try{library.deletePreset(preset.id);render();toast("预设已删除");}catch(Exception e){toast(e.getMessage());}}).setNegativeButton("取消",null).show();
        }).setNegativeButton("关闭",null).show();
    }

    private void renameDialog(Recording r){
        askName("重命名录音",r.name,name->new AlertDialog.Builder(this).setTitle("重命名方式")
            .setMessage("修改原文件名会同步更新本软件的队列引用。其他应用的文件可能需要系统授权；也可仅修改本软件显示的名称。")
            .setPositiveButton("修改文件名",(d,w)->renameFile(r,name,true))
            .setNeutralButton("仅软件内名称",(d,w)->{try{library.displayName(r,name);afterRename();}catch(Exception e){toast(e.getMessage());}})
            .setNegativeButton("取消",null).show());
    }
    private void renameFile(Recording r,String title,boolean requestPermission){
        worker.execute(()->{try{library.renameFile(r,title);runOnUiThread(()->{if(!destroyed){afterRename();toast("录音已重命名，队列引用已更新");}});}
            catch(Exception e){runOnUiThread(()->{if(destroyed)return;
                if(requestPermission&&e instanceof SecurityException){try{
                    PendingIntent consent=null;Uri uri=Uri.parse(r.uri);
                    if(Build.VERSION.SDK_INT>=30&&"media".equals(uri.getAuthority()))consent=android.provider.MediaStore.createWriteRequest(getContentResolver(),Collections.singletonList(uri));
                    else if(e instanceof RecoverableSecurityException)consent=((RecoverableSecurityException)e).getUserAction().getActionIntent();
                    if(consent!=null){pendingRename=r;pendingRenameTitle=title;getPreferences(0).edit().putString("renameRow",r.json().toString()).putString("renameTitle",title).apply();startIntentSenderForResult(consent.getIntentSender(),30,null,0,0,0);return;}
                }catch(Exception ignored){}}
                new AlertDialog.Builder(this).setTitle("原文件无法重命名").setMessage("文件可能只读、授权失效或同名文件已存在。可重新授权文件夹，或仅修改软件内名称。\n"+String.valueOf(e.getMessage()))
                    .setPositiveButton("仅修改软件内名称",(d,w)->{try{library.displayName(r,title);afterRename();}catch(Exception failed){toast(failed.getMessage());}}).setNegativeButton("取消",null).show();
            });}
        });
    }
    private void afterRename(){
        LinkedHashSet<String> resolvedSelection=new LinkedHashSet<>();for(String uri:selected)resolvedSelection.add(library.resolve(new Recording(uri,"","","",0,0)).uri);selected.clear();selected.addAll(resolvedSelection);
        queue=library.load("queue");library.save("queue",queue);
        if(player!=null)for(int i=0;i<player.getMediaItemCount();i++){
            MediaItem item=player.getMediaItemAt(i);Recording r=library.resolve(new Recording(item.mediaId,String.valueOf(item.mediaMetadata.title),"",String.valueOf(item.mediaMetadata.artist),0,0));
            if(!r.uri.equals(item.mediaId)||!r.name.contentEquals(item.mediaMetadata.title==null?"":item.mediaMetadata.title))player.replaceMediaItem(i,r.item());
        }
        studioFingerprint=null;scan();render();
    }

    private void recordingDialog(){showPage(STUDIO);}
    private String folderName(String id){if(FolderStore.ALL.equals(id))return "全部文件夹";if(id.isEmpty())return "未分类";for(AudioFolder f:folders.list())if(f.id.equals(id))return f.name;return "未分类";}
    private void showFolderPicker(){
        List<AudioFolder> list=folders.list();String[] labels=new String[list.size()+3];labels[0]="全部文件夹";labels[1]="未分类";for(int i=0;i<list.size();i++)labels[i+2]=list.get(i).name;labels[labels.length-1]="＋ 新建文件夹";
        new AlertDialog.Builder(this).setTitle("文件夹").setItems(labels,(d,w)->{if(w==labels.length-1)createFolder(null);else{folderId=w==0?FolderStore.ALL:w==1?FolderStore.UNFILED:list.get(w-2).id;renderRows();}}).show();
    }
    private void createFolder(List<Recording> move){askName("新建文件夹","",name->{AudioFolder folder=folders.create(name);if(move!=null)folders.move(move,folder.id);folderId=folder.id;selected.clear();renderRows();});}
    private void moveToFolder(List<Recording> rows){
        if(rows.isEmpty()){toast("请先选择录音");return;}List<Recording> snapshot=new ArrayList<>();for(Recording r:rows)snapshot.add(library.resolve(Recording.from(r.json())));
        List<AudioFolder> list=folders.list();String[] labels=new String[list.size()+2];labels[0]="未分类";for(int i=0;i<list.size();i++)labels[i+1]=list.get(i).name;labels[labels.length-1]="＋ 新建文件夹";
        new AlertDialog.Builder(this).setTitle("移动 "+snapshot.size()+" 段录音").setItems(labels,(d,w)->{if(w==labels.length-1){createFolder(snapshot);return;}try{folders.move(snapshot,w==0?FolderStore.UNFILED:list.get(w-1).id);selected.clear();renderRows();toast("已移动 "+snapshot.size()+" 段");}catch(Exception e){toast(e.getMessage());}}).show();
    }
    private void manageFolders(){List<AudioFolder> list=folders.list();String[] labels=new String[list.size()+1];for(int i=0;i<list.size();i++)labels[i]=list.get(i).name;labels[labels.length-1]="＋ 新建文件夹";
        new AlertDialog.Builder(this).setTitle("管理文件夹").setItems(labels,(d,w)->{if(w==list.size()){createFolder(null);return;}AudioFolder folder=list.get(w);new AlertDialog.Builder(this).setTitle(folder.name).setItems(new String[]{"打开","重命名","删除文件夹"},(a,b)->{if(b==0){folderId=folder.id;renderRows();}else if(b==1)askName("重命名文件夹",folder.name,name->{folders.rename(folder.id,name);renderRows();});else new AlertDialog.Builder(this).setTitle("删除文件夹？").setMessage("其中录音将回到未分类，不删除音频文件。").setPositiveButton("删除",(x,y)->{try{folders.delete(folder.id);if(folderId.equals(folder.id))folderId=FolderStore.ALL;renderRows();}catch(Exception e){toast(e.getMessage());}}).setNegativeButton("取消",null).show();}).show();}).show();
    }
    private void chooseCaptureFormat(){CaptureJournal s=CaptureJournal.read(this);if(CaptureService.running&&s!=null&&!s.state.equals("finished")){toast("请结束本次录音后切换格式");return;}CaptureFormat current=CaptureFormat.from(getSharedPreferences("capture_settings",0).getString("format","M4A"));CaptureFormat[] values=CaptureFormat.values();String[] labels=new String[values.length];for(int i=0;i<values.length;i++)labels[i]=values[i].label+(values[i].channels==2?" · 48 kHz":"");
        new AlertDialog.Builder(this).setTitle("录音格式").setSingleChoiceItems(labels,current.ordinal(),(d,w)->{getSharedPreferences("capture_settings",0).edit().putString("format",values[w].name()).apply();formatButton.setText(values[w].label);d.dismiss();}).setNegativeButton("取消",null).show();
    }
    private void choosePlaybackMode(){if(player==null){toast("播放器正在连接");return;}int mode=player.getRepeatMode()==Player.REPEAT_MODE_ONE?2:player.getShuffleModeEnabled()?1:0;new AlertDialog.Builder(this).setTitle("播放模式").setSingleChoiceItems(new String[]{"顺序播放","乱序播放","单曲循环"},mode,(d,w)->{player.setRepeatMode(w==2?Player.REPEAT_MODE_ONE:Player.REPEAT_MODE_OFF);player.setShuffleModeEnabled(w==1);updatePlayer();d.dismiss();}).setNegativeButton("取消",null).show();}
    private void confirmDelete(List<Recording> input){
        if(input.isEmpty()){toast("请先选择录音");return;}List<Recording> rows=new ArrayList<>();Set<String> seen=new HashSet<>();for(Recording r:input)if(seen.add(r.uri))rows.add(Recording.from(r.json()));
        new AlertDialog.Builder(this).setTitle("删除 "+rows.size()+" 段录音？").setMessage("删除文件会从手机移除音频，并清理队列和预设中的引用。导入录音只删除本软件保存的副本。系统录音可能需要安卓授权。")
            .setPositiveButton("删除文件",(d,w)->processDeletion(rows,false)).setNeutralButton("仅移出软件",(d,w)->processDeletion(rows,true)).setNegativeButton("取消",null).show();
    }
    private void processDeletion(List<Recording> rows,boolean hideOnly){
        if(deleting){toast("正在处理删除");return;}if(ExportJob.status().running){toast("请等待导出完成后删除录音");return;}deleting=true;
        worker.execute(()->{try{RecordingDeletion.Result result=new RecordingDeletion(this).delete(rows,hideOnly);runOnUiThread(()->{deleting=false;if(destroyed)return;selected.removeIf(library::isHidden);studioFingerprint=null;queue=library.load("queue");scan();render();
            String message=(hideOnly?"已移出 ":"已删除 ")+result.removed.size()+" 段"+(result.failed.isEmpty()?"":"，失败 "+result.failed.size()+" 段");toast(message);
            if(!result.consent.isEmpty())requestDeleteConsent(result);
        });}catch(Exception e){runOnUiThread(()->{deleting=false;if(!destroyed){scan();toast("删除未完成："+e.getMessage());}});}});
    }
    private void requestDeleteConsent(RecordingDeletion.Result result){
        try{library.save("pendingDelete",result.consent);boolean modern=Build.VERSION.SDK_INT>=30;getPreferences(0).edit().putBoolean("deleteModern",modern).apply();PendingIntent consent;
            if(modern){List<Uri> uris=new ArrayList<>();for(Recording r:result.consent)uris.add(Uri.parse(r.uri));consent=android.provider.MediaStore.createDeleteRequest(getContentResolver(),uris);}else consent=result.legacyConsent;
            if(consent==null)throw new IllegalStateException("没有可用的删除授权");startIntentSenderForResult(consent.getIntentSender(),31,null,0,0,0);
        }catch(Exception e){toast("部分文件需要写入权限，请重新授权文件夹或仅移出软件");}
    }
    private void finishDeleteConsent(boolean granted){
        List<Recording> rows=library.load("pendingDelete");library.save("pendingDelete",Collections.emptyList());if(!granted){toast("已取消剩余录音的删除");return;}
        if(!getPreferences(0).getBoolean("deleteModern",false)){processDeletion(rows,false);return;}
        worker.execute(()->{try{library.removeRecordings(rows);runOnUiThread(()->{PlaybackService.removeHidden();if(!destroyed){selected.removeIf(library::isHidden);studioFingerprint=null;queue=library.load("queue");scan();render();toast("已删除 "+rows.size()+" 段");}});}catch(Exception e){runOnUiThread(()->{if(!destroyed)toast("文件已删除，请重新扫描更新列表");});}});
    }
    private void confirmFinish(){new AlertDialog.Builder(this).setTitle("结束本次长录音？").setMessage("当前片段将保存，本次全部有效片段会按顺序生成预设队列。").setPositiveButton("结束并保存",(d,w)->sendCapture(CaptureService.FINISH)).setNegativeButton("暂不结束",null).show();}

    private void transferSession(boolean send){
        CaptureJournal session=CaptureJournal.read(this);
        if(session==null||session.rows.isEmpty()){toast("还没有已保存的片段");return;}
        if(send)beginShare(session.rows);
        else beginExport(session.rows);
    }

    private void beginShare(List<Recording> input){
        if(input.isEmpty()){toast("请先选择要发送的录音");return;}
        if(shareTask!=null||pendingShare!=null){toast("正在准备发送");return;}
        List<Recording> snapshot=new ArrayList<>(input.size());
        for(Recording row:input)snapshot.add(library.resolve(Recording.from(row.json())));
        shareTask=worker.submit(()->{
            Intent chooser;
            try{chooser=RecordingShare.prepare(getApplicationContext(),snapshot);}
            catch(Exception e){chooser=null;}
            Intent result=chooser;
            runOnUiThread(()->{
                if(destroyed)return;
                shareTask=null;
                updateExport();
                if(result==null){toast("准备发送失败，请检查录音和可用空间");return;}
                pendingShare=result;
                launchPendingShare();
            });
        });
        updateExport();
    }

    private void launchPendingShare(){
        if(!foreground||pendingShare==null)return;
        Intent chooser=pendingShare;
        pendingShare=null;
        try{startActivity(chooser);}
        catch(ActivityNotFoundException e){toast("没有可接收录音的应用");}
    }

    private void beginExport(List<Recording> input){
        if(input.isEmpty()){toast("请先选择要导出的录音");return;}
        if(exporting||ExportJob.status().running){toast("正在导出，请等待完成");return;}
        final List<Recording> snapshot=new ArrayList<>();for(Recording r:input)snapshot.add(library.resolve(Recording.from(r.json())));
        Runnable choose=()->{
            exporting=true;worker.execute(()->{try{
                RecordingExporter exporter=new RecordingExporter(this);String mime=snapshot.size()==1?exporter.mime(snapshot.get(0)):"application/zip";
                String name=snapshot.size()==1?exporter.name(snapshot.get(0),mime):"录音随听-"+new java.text.SimpleDateFormat("yyyyMMdd-HHmmss",Locale.ROOT).format(new Date())+".zip";
                runOnUiThread(()->{exporting=false;if(destroyed)return;try{library.save("pendingExport",snapshot);Intent intent=new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType(mime).putExtra(Intent.EXTRA_TITLE,name);startActivityForResult(intent,40);}catch(Exception e){toast("无法打开系统保存窗口，请检查文件管理器");}});
            }catch(Exception e){runOnUiThread(()->{exporting=false;if(!destroyed)toast("导出准备失败，文件可能已移动或授权失效");});}});
        };
        if(snapshot.size()>1)new AlertDialog.Builder(this).setTitle("导出 "+snapshot.size()+" 段录音").setMessage("将打包为 ZIP，按当前顺序编号并保留各段名称和音频格式。接下来选择保存位置，原文件会保留。").setPositiveButton("选择保存位置",(d,w)->choose.run()).setNegativeButton("取消",null).show();else choose.run();
    }
    private void performExport(Uri destination){
        List<Recording> pending=library.load("pendingExport");if(pending.isEmpty()){toast("导出任务已失效，请重新选择录音");return;}
        for(Recording r:pending)if(destination.equals(Uri.parse(r.uri))){toast("导出位置不能与原文件相同");return;}
        try{if(!ExportJob.start(this,pending,destination)){toast("另一项导出正在进行");return;}library.save("pendingExport",Collections.emptyList());updateExport();}catch(Exception e){toast(e.getMessage());}
    }
    private void updateExport(){
        ExportJob.Status job=ExportJob.status();
        exportBanner.setVisibility(job.running||shareTask!=null?View.VISIBLE:View.GONE);
        if(job.running)setTextIfChanged(exportBanner,job.message);
        else if(shareTask!=null)setTextIfChanged(exportBanner,"正在准备发送…");
        if(!job.running&&job.id!=0&&job.id!=getPreferences(0).getLong("exportSeen",0)){
            getPreferences(0).edit().putLong("exportSeen",job.id).apply();toast(job.message);
        }
    }

    private void toggleTrial(){
        if(trial.running()){trial.stop();updateCapture();updateAnalysis();return;}
        if(CaptureService.running){toast("请先结束长录音，再开始试音");return;}
        if(checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED){requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO},12);return;}
        startTrial();
    }
    private void startTrial(){
        pendingTrialStart=false;if(page!=STUDIO||CaptureService.running)return;PlaybackService.pauseForCapture();
        try{trial.start();}catch(Exception e){toast("无法开始试音："+(e.getMessage()==null?"请检查麦克风权限或占用情况":e.getMessage()));}updateCapture();updateAnalysis();
    }
    private void toggleCapture(){
        CaptureJournal s=CaptureJournal.read(this);
        if(CaptureService.running&&s!=null&&!s.state.equals("finished")){sendCapture(s.active!=null?CaptureService.PAUSE:CaptureService.RESUME);return;}
        List<String> permissions=new ArrayList<>();if(checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED)permissions.add(Manifest.permission.RECORD_AUDIO);
        if(Build.VERSION.SDK_INT>=33&&checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED)permissions.add(Manifest.permission.POST_NOTIFICATIONS);
        if(!permissions.isEmpty()){requestPermissions(permissions.toArray(new String[0]),11);return;}sendCapture(CaptureService.START);
    }
    private void sendCapture(String action){
        if((CaptureService.START.equals(action)||CaptureService.RESUME.equals(action))&&player!=null)player.pause();
        if(CaptureService.START.equals(action)||CaptureService.RESUME.equals(action)){pendingTrialStart=false;trial.clear();}
        Intent intent=new Intent(this,CaptureService.class).setAction(action);
        try{if(CaptureService.START.equals(action))startForegroundService(intent);else if(CaptureService.running)startService(intent);else{toast("没有进行中的录音");return;}}catch(Exception e){toast("无法启动录音，请确认麦克风权限并在应用前台重试");}
    }

    private void updateCapture(){
        CaptureJournal s=CaptureJournal.read(this);
        boolean pending=s!=null&&"pending".equals(s.state);
        boolean active=CaptureService.running&&s!=null&&!"finished".equals(s.state)&&!pending;
        boolean saving=active&&(CaptureService.saving()||"saving".equals(s.state)),starting=CaptureService.preparing();
        boolean recording=active&&s.active!=null&&!saving&&!starting;
        long current=recording?Math.max(0,SystemClock.elapsedRealtime()-s.activeSince):
                saving&&s.active!=null?s.active.duration:0;
        boolean canRecover=!CaptureService.running&&(pending||!CaptureJournal.pending(this).isEmpty());
        recoveryActions.setVisibility(canRecover?View.VISIBLE:View.GONE);
        for(int i=0;i<recoveryActions.getChildCount();i++)recoveryActions.getChildAt(i).setEnabled(!recovering);
        recordingForGraph=recording;
        boolean showTrial=trial.hasSession()&&!active,trialRunning=trial.running();
        boolean savedClips=s!=null&&!s.rows.isEmpty();
        String phase=starting?"准备录音":saving?"正在保存":recording?"● 正在录音":active?"Ⅱ 已暂停":pending?"录音待恢复":savedClips?"本次已结束":"准备就绪";
        String name=recording?s.active.name:active?"累计有效录音时长":savedClips?"本次录音累计时长":"";
        String summary=showTrial?trial.message():s==null||active?"":s.message;
        setTextIfChanged(studioPhase,showTrial?(trialRunning?"● 试音中 · 不保存":"试音已停止"):phase);
        studioPhase.setTextColor(recording?0xffd3f3bb:MINT);
        setTextIfChanged(studioTimer,time(showTrial?trial.duration():recording||saving?current:s==null?0:s.total));
        setTextIfChanged(studioName,showTrial?"":name);
        setTextIfChanged(navLabels[STUDIO],recording?"录音中":"录音室");navIcons[STUDIO].setColor(recording?0xffbc5947:page==STUDIO?TEAL:MUTED);
        setTextIfChanged(studioCount,(s==null?0:s.rows.size())+" 段已保存");setTextIfChanged(studioTotal,"累计 "+time((s==null?0:s.total)+current));
        setTextIfChanged(captureSummary,summary);captureSummary.setVisibility(summary.isEmpty()?View.GONE:View.VISIBLE);
        String detail=saving&&CaptureService.slowSave()?"保存耗时较长，仍在处理":active?s.message:"";
        setTextIfChanged(captureDetail,detail);captureDetail.setVisibility(detail.isEmpty()?View.GONE:View.VISIBLE);
        formatButton.setEnabled(!CaptureService.running&&(!showTrial||!trialRunning));
        setTextIfChanged(formatButton,(active?s.format:CaptureFormat.from(getSharedPreferences("capture_settings",0).getString("format","M4A"))).label);
        setTextIfChanged(captureToggle,starting?"准备中":saving?"保存中":landscape()?(recording?"暂停":active?"继续":"录音"):(recording?"Ⅱ  暂停并保存片段":active?"●  继续录制下一段":"●  开始长录音"));
        captureFinish.setEnabled(active&&!starting&&!saving);
        setTextIfChanged(trialToggle,trialRunning?"停止试音":landscape()?"试音":"开始试音");trialToggle.setEnabled(!CaptureService.running);
        captureToggle.setEnabled(!trialRunning&&!saving&&!starting&&(active||!CaptureService.running));
        if(page==STUDIO)waveformView.setSamples(trial.hasSession()?trial.waveform():CaptureService.waveformSamples(),trial.hasSession()?trial.running():recording);
        String fingerprint=s==null?"":s.id+":"+s.rows.size()+":"+s.state;
        if(!fingerprint.equals(studioFingerprint)){studioFingerprint=fingerprint;studioClips.removeAllViews();if(s==null||s.rows.isEmpty()){TextView empty=text("暂无片段",12,MUTED);empty.setPadding(0,dp(8),0,dp(16));studioClips.addView(empty);}else{for(int i=Math.max(0,s.rows.size()-6);i<s.rows.size();i++)studioClips.addView(recordingRow(library.resolve(Recording.from(s.rows.get(i).json())),i,false,true));if(s.rows.size()>6)studioClips.addView(button("查看全部本机录音",()->{category=SourceRules.APP;showPage(LIBRARY);}));}}
        if(!fingerprint.equals(captureFingerprint)){boolean had=!captureFingerprint.isEmpty();captureFingerprint=fingerprint;if(had)scan();}
    }


    private void help(){
        AlertDialog dialog=new AlertDialog.Builder(this).setTitle(R.string.help_title)
                .setMessage(R.string.help_details)
                .setPositiveButton(R.string.help_full_guide,null)
                .setNegativeButton("关闭",null).show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->openProject(dialog));
    }
    private void toast(String message){Toast.makeText(this,message,Toast.LENGTH_LONG).show();}
    @Override protected void onResume(){super.onResume();foreground=true;launchPendingShare();refreshPitchAxis();configureAnalysis();if(pendingTrialStart)startTrial();if(library!=null&&!scanning)scan();handler.removeCallbacks(ticker);handler.post(ticker);handler.removeCallbacks(analysisTicker);handler.post(analysisTicker);try{getContentResolver().registerContentObserver(android.provider.MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,true,observer);}catch(SecurityException ignored){}}
    @Override protected void onPause(){foreground=false;if(!isChangingConfigurations())configureAnalysis();if(trial!=null&&!isChangingConfigurations())trial.stop();if(pianoDialog!=null)pianoDialog.dismiss();if(analysisDialog!=null)analysisDialog.dismiss();getContentResolver().unregisterContentObserver(observer);handler.removeCallbacks(refresh);handler.removeCallbacks(ticker);handler.removeCallbacks(analysisTicker);super.onPause();}
    @Override protected void onSaveInstanceState(Bundle state){state.putString("folderId",folderId);state.putInt("page",page);state.putString("treeSource",treeSource);state.putString("category",category);state.putBoolean("queueView",queueView);state.putStringArrayList("selected",new ArrayList<>(selected));super.onSaveInstanceState(state);}
    @Override public Object onRetainNonConfigurationInstance(){return trial;}
    @Override protected void onDestroy(){if(trial!=null&&!isChangingConfigurations())trial.close();destroyed=true;if(shareTask!=null)shareTask.cancel(true);handler.removeCallbacksAndMessages(null);worker.shutdown();if(future!=null)MediaController.releaseFuture(future);super.onDestroy();}
}
