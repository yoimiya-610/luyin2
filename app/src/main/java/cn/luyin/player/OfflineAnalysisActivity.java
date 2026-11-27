package cn.luyin.player;

import static cn.luyin.player.UiStyle.*;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.ExoPlayer;

import java.io.FileNotFoundException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;

@UnstableApi
public final class OfflineAnalysisActivity extends Activity {
    private static final int SEEK_STEPS = 1000;
    private static final int TIMELINE_STEPS = 1_000_000;
    private static final int CACHED_CHUNKS = 5;
    private static final long PLAYBACK_REFRESH_MS = 100;
    private static Player audiblePreview;
    private final Handler playbackHandler = new Handler(Looper.getMainLooper());
    private final Runnable playbackTick = this::refreshPlayback;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final LinkedHashMap<Long, AnalysisWindow.Result> chunks = new LinkedHashMap<>(8, .75f, true);
    private Future<?> pending;
    private int generation;
    private long durationUs, decodedThroughUs, viewStartUs, cursorUs, loadingStartUs = -1, failedStartUs = -1;
    private String failureMessage;
    private SoundFrame shownFrame;
    private boolean spectrum = true, dragging, scrubbing, active, selectInitialCursor = true;
    private boolean verifiedDuration;
    private AnalysisWindow.Result result;
    private TextView range, state, selection, pitchValue, stability;
    private SeekBar position, cursor;
    private Button play, retry, waveMode, spectrumMode, axis;
    private WaveformView waveform;
    private SpectrogramView spectrogram;
    private PitchTraceView pitch;
    private HarmonicsView harmonics;
    private SharedPreferences settings;
    private ExoPlayer preview;

    static void pausePreview() {
        if (audiblePreview != null) audiblePreview.pause();
    }

    static Intent intent(Context context, Recording row) {
        return new Intent(context, OfflineAnalysisActivity.class)
                .putExtra("recording_uri", row.uri)
                .putExtra(Intent.EXTRA_TITLE, row.name)
                .putExtra("duration_ms", row.duration);
    }

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        settings = getSharedPreferences("analysis_settings", MODE_PRIVATE);
        long durationMs = getIntent().getLongExtra("duration_ms", 0);
        durationUs = durationMs > 0 && durationMs <= Long.MAX_VALUE / 1000 ? durationMs * 1000 : 0;
        if (saved != null) {
            viewStartUs = saved.getLong("viewStart");
            cursorUs = saved.getLong("cursorUs");
            selectInitialCursor = saved.getBoolean("selectInitialCursor", true);
            spectrum = saved.getBoolean("spectrum");
            durationUs = saved.getLong("duration");
            verifiedDuration = saved.getBoolean("verifiedDuration");
            decodedThroughUs = saved.getLong("decodedThrough");
        }
        buildPage();
    }

    @Override protected void onStart() {
        super.onStart();
        active = true;
        updateTimeline();
    }

    @Override protected void onStop() {
        active = false;
        playbackHandler.removeCallbacks(playbackTick);
        if (preview != null) {
            if (audiblePreview == preview) audiblePreview = null;
            preview.release();
            preview = null;
        }
        cancel();
        super.onStop();
    }

    @Override protected void onPause() {
        if (preview != null && preview.getPlayWhenReady()) {
            if (!scrubbing && !dragging) followPlayback();
            preview.pause();
        }
        super.onPause();
    }

    @Override protected void onDestroy() {
        worker.shutdownNow();
        super.onDestroy();
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putLong("viewStart", viewStartUs);
        out.putLong("cursorUs", cursorUs);
        out.putBoolean("selectInitialCursor", selectInitialCursor);
        out.putBoolean("spectrum", spectrum);
        out.putLong("duration", durationUs);
        out.putBoolean("verifiedDuration", verifiedDuration);
        out.putLong("decodedThrough", decodedThroughUs);
    }

    private void buildPage() {
        LinearLayout root = column();
        root.setBackgroundColor(BG);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            } else {
                view.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                        insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            }
            return insets;
        });
        LinearLayout header = row();
        header.setPadding(dp(8), dp(8), dp(16), dp(6));
        FrameLayout back = new FrameLayout(this);
        back.setContentDescription("返回录音列表");
        back.setFocusable(true);
        back.setBackground(UiStyle.ripple(this, Color.TRANSPARENT, 14, Color.TRANSPARENT));
        back.addView(new IconView(this, IconView.BACK, TEAL),
                new FrameLayout.LayoutParams(dp(23), dp(23), Gravity.CENTER));
        back.setOnClickListener(view -> finish());
        header.addView(back, new LinearLayout.LayoutParams(dp(48), dp(48)));
        TextView heading = heading("离线分析", 27);
        heading.setAccessibilityHeading(true);
        header.addView(heading, weighted());
        root.addView(header);

        ScrollView scroll = new ScrollView(this);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        LinearLayout content = column();
        content.setPadding(dp(16), 0, dp(16), dp(24));
        scroll.addView(content);

        LinearLayout navigation = card(content);
        TextView title = heading(getIntent().getStringExtra(Intent.EXTRA_TITLE), 18);
        title.setMaxLines(2);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        navigation.addView(title);
        LinearLayout timelineHeading = row();
        timelineHeading.setPadding(0, dp(8), 0, 0);
        timelineHeading.addView(label("整段录音", 13, MUTED), weighted());
        range = label(13, TEAL);
        timelineHeading.addView(range);
        navigation.addView(timelineHeading);
        position = slider("整段录音进度", navigation, TIMELINE_STEPS);
        position.setKeyProgressIncrement(TIMELINE_STEPS / 1000);
        position.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onStartTrackingTouch(SeekBar seekBar) { dragging = true; }
            @Override public void onStopTrackingTouch(SeekBar seekBar) {
                dragging = false;
                finishSeek();
            }
            @Override public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (!fromUser) return;
                selectInitialCursor = false;
                cursorUs = Math.round((double) progress / TIMELINE_STEPS * timelineSpanUs());
                centerViewport();
                updateTimeline();
                if (!dragging) finishSeek();
            }
        });
        LinearLayout controls = row();
        play = UiStyle.button(this, "播放", this::togglePlayback, true);
        controls.addView(play);
        state = label(13, MUTED);
        state.setPadding(dp(10), 0, dp(6), 0);
        state.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        controls.addView(state, weighted());
        retry = button("重试", () -> {
            failedStartUs = -1;
            updateTimeline();
        });
        controls.addView(retry);
        navigation.addView(controls);

        LinearLayout charts = column();
        content.addView(charts);
        LinearLayout graphCard = card(charts);
        LinearLayout modes = row();
        waveMode = button("波形", () -> {
            spectrum = false;
            updateGraph();
        });
        spectrumMode = button("声谱图", () -> {
            spectrum = true;
            updateGraph();
        });
        LinearLayout.LayoutParams waveSpace = weighted();
        waveSpace.rightMargin = dp(4);
        modes.addView(waveMode, waveSpace);
        modes.addView(spectrumMode, weighted());
        LinearLayout.LayoutParams modeSpace = new LinearLayout.LayoutParams(-1, -2);
        modeSpace.bottomMargin = dp(8);
        graphCard.addView(modes, modeSpace);
        int chartHeight = getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE ? 240 : 210;
        waveform = new WaveformView(this);
        spectrogram = new SpectrogramView(this);
        darkGraph(waveform);
        darkGraph(spectrogram);
        graphCard.addView(waveform, new LinearLayout.LayoutParams(-1, dp(chartHeight)));
        graphCard.addView(spectrogram, new LinearLayout.LayoutParams(-1, dp(chartHeight)));
        updateGraph();
        selection = label(13, TEAL);
        selection.setPadding(0, dp(10), 0, 0);
        graphCard.addView(selection);
        cursor = slider("当前图表分析游标", graphCard, SEEK_STEPS);
        cursor.setKeyProgressIncrement(SEEK_STEPS / 100);
        cursor.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onStartTrackingTouch(SeekBar seekBar) { scrubbing = true; }
            @Override public void onStopTrackingTouch(SeekBar seekBar) {
                scrubbing = false;
                finishSeek();
            }
            @Override public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (fromUser && result != null) {
                    selectInitialCursor = false;
                    cursorUs = viewStartUs + (viewEndUs() - viewStartUs) * progress / SEEK_STEPS;
                    updateTimeline();
                    if (!scrubbing) finishSeek();
                }
            }
        });

        LinearLayout pitchCard = card(charts);
        LinearLayout pitchHeading = row();
        pitchHeading.addView(heading("音高轨迹", 16), weighted());
        axis = button("", () -> {
            settings.edit().putBoolean("pitch_note_axis", !pitch.isNoteAxis()).apply();
            updatePitchAxis();
        });
        pitchHeading.addView(axis);
        pitchCard.addView(pitchHeading);
        pitchValue = label(16, INK);
        pitchCard.addView(pitchValue);
        pitch = new PitchTraceView(this);
        pitchCard.addView(pitch, new LinearLayout.LayoutParams(-1, dp(148)));
        updatePitchAxis();

        LinearLayout harmonicCard = card(charts);
        harmonicCard.addView(heading("泛音 · 相对基频 dB", 16));
        harmonics = new HarmonicsView(this);
        harmonicCard.addView(harmonics, new LinearLayout.LayoutParams(-1, dp(110)));

        LinearLayout stabilityCard = card(charts);
        stabilityCard.addView(heading("声音稳定性 · 游标前最多 5 秒", 16));
        stability = label(14, INK);
        stability.setLineSpacing(dp(5), 1);
        stabilityCard.addView(stability);
        setContentView(root);
    }

    private void togglePlayback() {
        if (wantsPlayback()) {
            followPlayback();
            preview.pause();
            return;
        }
        if (chunks.isEmpty()) return;
        if (CaptureService.isCapturing()) {
            Toast.makeText(this, "请先暂停录音再播放", Toast.LENGTH_SHORT).show();
            return;
        }
        PlaybackService.pauseForCapture();
        if (preview == null) preparePlayback();
        audiblePreview = preview;
        if (durationUs > 0 && cursorUs >= durationUs) {
            cursorUs = 0;
            viewStartUs = 0;
            updateTimeline();
        }
        preview.seekTo(cursorUs / 1000);
        if (preview.getPlaybackState() == Player.STATE_IDLE) preview.prepare();
        preview.play();
    }

    private void preparePlayback() {
        preview = new ExoPlayer.Builder(this).build();
        preview.setAudioAttributes(new AudioAttributes.Builder().setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true);
        preview.setHandleAudioBecomingNoisy(true);
        preview.setMediaItem(MediaItem.fromUri(Uri.parse(getIntent().getStringExtra("recording_uri"))));
        preview.addListener(new Player.Listener() {
            @Override public void onEvents(Player player, Player.Events events) {
                if (!active || player != preview) return;
                if (durationUs == 0 && player.getDuration() > 0) {
                    durationUs = player.getDuration() * 1000;
                    cursorUs = Math.min(cursorUs, durationUs);
                    viewStartUs = Math.min(viewStartUs, maxViewStartUs());
                    updateTimeline();
                }
                if (events.contains(Player.EVENT_PLAYBACK_STATE_CHANGED)
                        && player.getPlaybackState() == Player.STATE_ENDED && !dragging && !scrubbing) {
                    followPlayback();
                }
                if (events.contains(Player.EVENT_IS_PLAYING_CHANGED)
                        || events.contains(Player.EVENT_PLAYBACK_STATE_CHANGED)
                        || events.contains(Player.EVENT_PLAY_WHEN_READY_CHANGED)) refreshPlayback();
            }
            @Override public void onPlayerError(PlaybackException error) {
                if (preview != null) preview.pause();
                if (active) Toast.makeText(OfflineAnalysisActivity.this, "无法播放这段录音", Toast.LENGTH_SHORT).show();
            }
        });
    }

    private boolean wantsPlayback() {
        return preview != null && preview.getPlayWhenReady() && preview.getPlaybackState() != Player.STATE_ENDED;
    }

    private void finishSeek() {
        if (preview != null) preview.seekTo(cursorUs / 1000);
        updateTimeline();
    }

    private void refreshPlayback() {
        playbackHandler.removeCallbacks(playbackTick);
        updatePlaybackButton();
        if (!active || preview == null || !preview.isPlaying()) return;
        if (!scrubbing && !dragging) followPlayback();
        playbackHandler.postDelayed(playbackTick, PLAYBACK_REFRESH_MS);
    }

    private void followPlayback() {
        cursorUs = preview.getCurrentPosition() * 1000;
        if (durationUs > 0) cursorUs = Math.min(cursorUs, durationUs);
        if (cursorUs < viewStartUs || cursorUs > viewStartUs + AnalysisWindow.LENGTH_US / 2) {
            centerViewport();
        }
        updateTimeline();
    }

    private void updatePlaybackButton() {
        boolean playing = wantsPlayback();
        String label = playing ? "暂停" : "播放";
        if (!label.contentEquals(play.getText())) play.setText(label);
        play.setEnabled(playing || !chunks.isEmpty());
    }

    private void load(long startUs) {
        cancel();
        loadingStartUs = startUs;
        int request = generation;
        String uri = getIntent().getStringExtra("recording_uri");
        long fallbackMs = getIntent().getLongExtra("duration_ms", 0);
        pending = worker.submit(() -> {
            try {
                AnalysisWindow.Result value = OfflineAudio.analyze(getApplicationContext(),
                        uri == null ? null : Uri.parse(uri), startUs, fallbackMs);
                runOnUiThread(() -> complete(request, value));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (SecurityException | FileNotFoundException e) {
                runOnUiThread(() -> fail(request, "无法读取录音，请检查文件是否仍在原处或重新授权。"));
            } catch (Exception e) {
                android.util.Log.w("OfflineAnalysis", "Could not analyze audio: " + e.getClass().getSimpleName());
                runOnUiThread(() -> fail(request, "此处解码失败"));
            }
        });
    }

    private void cancel() {
        generation++;
        if (pending != null) pending.cancel(true);
        pending = null;
        loadingStartUs = -1;
    }

    private void complete(int request, AnalysisWindow.Result value) {
        if (!active || request != generation) return;
        pending = null;
        loadingStartUs = -1;
        chunks.put(value.startUs, value);
        if (chunks.size() > CACHED_CHUNKS) chunks.remove(chunks.keySet().iterator().next());
        decodedThroughUs = Math.max(decodedThroughUs, value.endUs);
        if (selectInitialCursor) {
            cursorUs = Math.round(value.initialCursorSeconds() * 1_000_000);
            selectInitialCursor = false;
        }
        if (value.durationUs > 0 && (value.reachedEnd || !verifiedDuration)) {
            durationUs = value.durationUs;
            verifiedDuration = value.reachedEnd;
            cursorUs = Math.min(cursorUs, durationUs);
            viewStartUs = Math.min(viewStartUs, maxViewStartUs());
        }
        result = null;
        updateTimeline();
    }

    private void fail(int request, String message) {
        if (!active || request != generation) return;
        pending = null;
        failedStartUs = loadingStartUs;
        loadingStartUs = -1;
        failureMessage = message;
        updateTimeline();
    }

    private void updateTimeline() {
        long endUs = viewEndUs();
        long first = chunkStart(viewStartUs);
        long last = chunkStart(Math.max(viewStartUs, endUs - 1));
        AnalysisWindow.Result left = chunks.get(first);
        AnalysisWindow.Result right = first == last ? null : chunks.get(last);
        if (result == null || result.startUs != viewStartUs || result.endUs != endUs) {
            ArrayList<AnalysisWindow.Result> visible = new ArrayList<>(2);
            if (left != null) visible.add(left);
            if (right != null) visible.add(right);
            result = AnalysisWindow.viewport(viewStartUs, endUs, durationUs, visible);
            waveform.setWindow(result);
            spectrogram.setWindow(result);
            pitch.setWindow(result);
        }
        long timelineUs = timelineSpanUs();
        position.setEnabled(timelineUs > 0);
        if (!dragging && timelineUs > 0) {
            position.setProgress((int) Math.round((double) Math.min(cursorUs, timelineUs) / timelineUs * TIMELINE_STEPS));
        }
        if (!scrubbing) cursor.setProgress((int) ((cursorUs - viewStartUs) * SEEK_STEPS / Math.max(1, endUs - viewStartUs)));
        range.setText(durationUs > 0 ? getString(R.string.analysis_playback_position, time(cursorUs), time(durationUs)) : time(cursorUs));
        showCursor();
        updatePlaybackButton();

        boolean missing = left == null || (first != last && right == null);
        boolean failed = failedStartUs >= first && failedStartUs <= last;
        retry.setVisibility(failed ? View.VISIBLE : View.GONE);
        String status = failed ? failureMessage : missing ? "正在分析…" : "";
        if (!status.contentEquals(state.getText())) state.setText(status);
        if (!active || dragging || scrubbing || failed) return;
        if (missing) {
            long selected = chunkStart(Math.min(cursorUs, endUs - 1));
            long needed = !chunks.containsKey(selected) ? selected : left == null ? first : last;
            if (loadingStartUs < first || loadingStartUs > last) load(needed);
        } else if (wantsPlayback() && pending == null && durationUs > 0) {
            long following = last + AnalysisWindow.LENGTH_US;
            if (following < durationUs && following != failedStartUs && !chunks.containsKey(following)) load(following);
        }
    }

    private static long chunkStart(long atUs) {
        return atUs / AnalysisWindow.LENGTH_US * AnalysisWindow.LENGTH_US;
    }

    private void centerViewport() {
        viewStartUs = Math.max(0, Math.min(maxViewStartUs(), cursorUs - AnalysisWindow.LENGTH_US / 2));
    }

    private long maxViewStartUs() {
        return durationUs > 0 ? Math.max(0, durationUs - AnalysisWindow.LENGTH_US) : Long.MAX_VALUE;
    }

    private long timelineSpanUs() {
        return durationUs > 0 ? durationUs : decodedThroughUs;
    }

    private long viewEndUs() {
        long endUs = viewStartUs + AnalysisWindow.LENGTH_US;
        return durationUs > 0 ? Math.min(durationUs, endUs) : endUs;
    }

    private static String time(long us) {
        return AnalysisWindow.time(us / 1_000_000.0);
    }

    private void updateGraph() {
        waveform.setVisibility(spectrum ? View.GONE : View.VISIBLE);
        spectrogram.setVisibility(spectrum ? View.VISIBLE : View.GONE);
        for (Button choice : new Button[]{waveMode, spectrumMode}) {
            boolean selected = choice == spectrumMode ? spectrum : !spectrum;
            choice.setSelected(selected);
            choice.setTextColor(selected ? Color.WHITE : INK);
            choice.setBackground(UiStyle.ripple(this, selected ? TEAL : SOFT, 13, Color.TRANSPARENT));
        }
    }

    private void updatePitchAxis() {
        boolean notes = settings.getBoolean("pitch_note_axis", false);
        pitch.setNoteAxis(notes);
        axis.setText(notes ? "坐标：音名" : "坐标：Hz");
        ViewGroup.LayoutParams size = pitch.getLayoutParams();
        size.height = dp(notes ? 280 : 148);
        pitch.setLayoutParams(size);
    }

    private void showCursor() {
        double seconds = cursorUs / 1_000_000.0;
        selection.setText(getString(R.string.analysis_cursor_position, time(cursorUs)));
        waveform.setCursor(seconds);
        spectrogram.setCursor(seconds);
        pitch.setCursor(seconds);
        SoundFrame frame = result.frameAt(seconds);
        if (frame == shownFrame && pitchValue.length() > 0) return;
        shownFrame = frame;
        if (frame == null) pitchValue.setText("此位置没有分析数据");
        else if (frame.pitchHz <= 0) pitchValue.setText("未检测到有效音高");
        else pitchValue.setText(String.format(Locale.ROOT, "%.1f Hz  %s  %+.0f 音分",
                frame.pitchHz, PitchDetector.note(frame.pitchHz), PitchDetector.noteCents(frame.pitchHz)));
        harmonics.setFrame(frame);
        StabilityMetrics metrics = frame == null ? null : frame.stability;
        stability.setText(getString(R.string.analysis_stability_values,
                metric(metrics == null ? Double.NaN : metrics.pitchStdCents, "音分"),
                metric(metrics == null ? Double.NaN : metrics.levelStdDb, "dB"),
                metrics == null || metrics.frames < 8
                        ? "—" : String.format(Locale.ROOT, "%.0f%%", metrics.voicedFraction * 100)));
    }

    private static String metric(double value, String unit) {
        return Double.isFinite(value) ? String.format(Locale.ROOT, "%.1f %s", value, unit) : "—";
    }

    private int dp(int value) { return UiStyle.dp(this, value); }
    private LinearLayout column() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }
    private LinearLayout row() {
        LinearLayout layout = new LinearLayout(this);
        layout.setGravity(Gravity.CENTER_VERTICAL);
        return layout;
    }
    private LinearLayout.LayoutParams weighted() { return new LinearLayout.LayoutParams(0, -2, 1); }
    private LinearLayout card(LinearLayout parent) {
        LinearLayout layout = column();
        layout.setPadding(dp(12), dp(12), dp(12), dp(12));
        layout.setBackground(UiStyle.shape(this, Color.WHITE, 18, LINE));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(10);
        parent.addView(layout, params);
        return layout;
    }
    private void darkGraph(View graph) {
        graph.setBackground(UiStyle.shape(this, 0xff102f2a, 13, Color.TRANSPARENT));
        graph.setClipToOutline(true);
    }
    private SeekBar slider(String description, LinearLayout parent, int max) {
        SeekBar bar = new SeekBar(this);
        bar.setMax(max);
        bar.setContentDescription(description);
        parent.addView(bar, new LinearLayout.LayoutParams(-1, dp(48)));
        return bar;
    }
    private TextView heading(String text, int size) {
        TextView label = label(size, INK);
        label.setText(text);
        label.setTypeface(null, Typeface.BOLD);
        return label;
    }
    private TextView label(int size, int color) {
        TextView label = new TextView(this);
        label.setTextSize(size);
        label.setTextColor(color);
        label.setFontFeatureSettings("tnum");
        return label;
    }
    private TextView label(String text, int size, int color) {
        TextView label = label(size, color);
        label.setText(text);
        return label;
    }
    private Button button(String text, Runnable action) {
        return UiStyle.button(this, text, action, false);
    }
}
