import { openLibrary, read, write, dateStamp, formatTime } from "./storage.js";
import { grid, drawWave, drawSpectrum, drawOffline, measure, pitchLabel } from "./graphs.js";
import { demoClips } from "./demo.js";

const $ = id => document.getElementById(id);
const all = selector => [...document.querySelectorAll(selector)];
const pages = { library: "录音库", studio: "录音室", player: "播放", presets: "预设队列", analysis: "离线分析" };
const ids = new Map();
const selected = new Set();
const audio = new Audio();
const analysisAudio = new Audio();
const supportedFormats = [
  ["audio/webm;codecs=opus", "WebM · Opus", "webm"],
  ["audio/mp4", "M4A", "m4a"],
  ["audio/ogg;codecs=opus", "Ogg · Opus", "ogg"],
].filter(([mime]) => globalThis.MediaRecorder?.isTypeSupported(mime));

let db;
let pendingWrite = Promise.resolve();
let model = { folders: [], presets: [], queue: [], mode: "ordered", recordingDay: "", recordingNumber: 0 };
let page = "library", filter = "all", folder = "", keyword = "";
let currentId, audioUrl, visited = new Set();
let session, capture, latestSegments = [], starting = false, saving = false, working = false;
let graphMode = "wave", liveWave, liveColumns = [];
let analysis, analysisReturn = "library", analysisMode = "spectrum";
let noticeTimer, animation;

function node(tag, content, className) {
  const element = document.createElement(tag);
  if (content) element.textContent = content;
  if (className) element.className = className;
  return element;
}

function action(label, callback, className = "") {
  const button = node("button", label, className);
  button.type = "button";
  button.addEventListener("click", () => run(callback));
  return button;
}

function notify(message) {
  const box = $("notice");
  box.textContent = message;
  box.hidden = false;
  clearTimeout(noticeTimer);
  noticeTimer = setTimeout(() => { box.hidden = true; }, 4200);
}

async function run(task) {
  if (working) return;
  working = true;
  try {
    await task();
  } catch (error) {
    console.error(error);
    const message = error.name === "QuotaExceededError" ? "浏览器存储空间不足" : error.message;
    notify(message || "操作未完成，请重试");
  } finally {
    working = false;
  }
}

function commit(change = {}, clips = [], removed = []) {
  const task = pendingWrite.then(async () => {
    const next = { ...model, ...change };
    await write(db, { settings: next, clips, removed });
    model = next;
    clips.forEach(clip => ids.set(clip.id, clip));
    removed.forEach(id => ids.delete(id));
    render();
  });
  pendingWrite = task.catch(() => {});
  return task;
}

function dialog(title, content, options = {}) {
  $("dialog-title").textContent = title;
  $("dialog-content").replaceChildren(content);
  $("dialog-confirm").hidden = !options.confirm;
  $("dialog-confirm").textContent = options.confirm || "确认";
  $("dialog").returnValue = "";
  $("dialog").showModal();
  return new Promise(resolve => {
    $("dialog").addEventListener("close", () => resolve($("dialog").returnValue === "confirm"), { once: true });
  });
}

async function askName(title, value = "") {
  const field = node("input", null, "field");
  field.value = value;
  field.required = true;
  field.maxLength = 100;
  field.setAttribute("aria-label", title);
  field.autofocus = true;
  field.addEventListener("keydown", event => {
    if (event.key === "Enter" && !event.isComposing) {
      event.preventDefault();
      field.form.requestSubmit($("dialog-confirm"));
    }
  });
  const confirmed = await dialog(title, field, { confirm: "保存" });
  return confirmed ? field.value.trim() : "";
}

async function menu(title, entries) {
  let selectedAction;
  const panel = node("div", null, "menu");
  entries.forEach(([label, callback]) => {
    const button = node("button", label);
    button.type = "button";
    button.addEventListener("click", () => {
      selectedAction = callback;
      $("dialog").close();
    });
    panel.append(button);
  });
  await dialog(title, panel);
  if (selectedAction) await selectedAction();
}

function empty(label, ...buttons) {
  const panel = node("div", null, "empty");
  const mark = node("span", null, "mark");
  mark.setAttribute("aria-hidden", "true");
  for (let i = 0; i < 5; i++) mark.append(node("i"));
  panel.append(mark, node("h2", label));
  if (buttons.length) {
    const controls = node("div", null, "actions empty-actions");
    controls.append(...buttons);
    panel.append(controls);
  }
  return panel;
}

function details(title, description) {
  const info = node("div", null, "info");
  const name = node("b", title, "ellipsis");
  name.style.display = "block";
  name.title = title;
  info.append(name, node("p", description, "ellipsis"));
  return info;
}

function rowMenu(label, callback) {
  const more = action("⋯", callback, "quiet more");
  more.setAttribute("aria-label", label);
  return more;
}

function clipRow(clip, scope, index) {
  const row = node("div", null, "list-row");
  if (scope === "library") {
    const check = node("input");
    check.type = "checkbox";
    check.checked = selected.has(clip.id);
    check.setAttribute("aria-label", `选择 ${clip.name}`);
    row.dataset.selected = check.checked;
    check.addEventListener("change", () => {
      if (check.checked) selected.add(clip.id);
      else selected.delete(clip.id);
      row.dataset.selected = check.checked;
      renderSelection();
    });
    row.append(check);
  } else {
    row.append(node("span", String(index + 1), "row-index data"));
    if (scope === "queue") row.dataset.selected = currentId === clip.id;
  }
  const folderName = model.folders.find(item => item.id === clip.folder)?.name;
  row.append(details(clip.name, [clip.source === "recorded" ? "本机录音" : "已导入", folderName].filter(Boolean).join(" · ")));
  row.append(node("span", clip.duration > 0 ? formatTime(clip.duration) : "—", "data meta"));
  if (scope === "queue") {
    const play = action("播放", () => playTrack(clip.id, true), "quiet");
    play.setAttribute("aria-label", `播放 ${clip.name}`);
    row.append(play);
  }
  row.append(rowMenu(`${clip.name}的更多操作`, () => clipMenu(clip, scope)));
  return row;
}

function replaceList(id, entries, fallback) {
  $(id).replaceChildren(...(entries.length ? entries : [fallback]));
}

function renderLibrary() {
  const clips = [...ids.values()].sort((a, b) => b.created - a.created).filter(clip =>
    (filter === "all" || filter === clip.source) &&
    (!folder || clip.folder === folder) && clip.name.toLowerCase().includes(keyword));
  const fallback = ids.size ? empty("没有符合条件的录音") : empty("暂无录音",
    action("导入录音", () => $("files").click()), action("载入试听示例", loadDemo, "quiet"));
  replaceList("library-list", clips.map(clip => clipRow(clip, "library")), fallback);
  const options = [new Option("全部文件夹", ""), ...model.folders.map(item => new Option(item.name, item.id))];
  options.push(new Option("＋ 新建文件夹", "create"));
  $("folders").replaceChildren(...options);
  $("folders").value = folder;
  all("[data-filter]").forEach(button => button.setAttribute("aria-pressed", button.dataset.filter === filter));
  if (page === "library") $("page-meta").textContent = `${clips.length} 段录音`;
  renderSelection();
}

function renderSelection() {
  $("selection-bar").hidden = selected.size === 0;
  $("selection-count").textContent = `已选 ${selected.size} 段`;
}

function renderQueue() {
  const entries = model.queue.map((id, i) => ids.has(id) ? clipRow(ids.get(id), "queue", i) : null).filter(Boolean);
  replaceList("queue-list", entries, empty("队列为空", action("打开录音库", () => showPage("library"))));
}

function renderPresets() {
  const entries = model.presets.map(preset => {
    const row = node("div", null, "list-row");
    row.append(node("span", "▤", "row-icon"),
      details(preset.name, `${preset.ids.length} 段 · ${new Date(preset.created).toLocaleDateString("zh-CN")}`),
      action("载入", () => loadPreset(preset)),
      rowMenu(`${preset.name}的更多操作`, () => presetMenu(preset)));
    return row;
  });
  replaceList("preset-list", entries, empty("暂无预设"));
}

function renderSegments() {
  const list = (session?.ids || latestSegments).map(id => ids.get(id)).filter(Boolean);
  replaceList("segments", list.map((clip, i) => clipRow(clip, "session", i)), empty("暂无录音片段"));
}

function render() {
  renderLibrary();
  renderQueue();
  renderPresets();
  renderSegments();
  syncPlayers();
  syncStudio();
  if (page === "player") $("page-meta").textContent = `${model.queue.length} 段录音`;
  if (page === "presets") $("page-meta").textContent = `${model.presets.length} 组预设`;
}

function showPage(target) {
  if (page === "analysis" && target !== "analysis") closeAnalysis();
  if (capture?.trial && target !== "studio") stopTrial();
  page = target;
  $("page-title").textContent = pages[target];
  $("page-meta").textContent = target === "analysis" ? analysis.clip.name : target === "studio" ? "麦克风" : "";
  all(".page").forEach(section => { section.hidden = section.id !== `${target}-page`; });
  all("[data-page]").forEach(button => {
    if (button.dataset.page === target) button.setAttribute("aria-current", "page");
    else button.removeAttribute("aria-current");
  });
  const topAction = $("page-action");
  const actions = {
    library: ["＋ 导入录音", "import"],
    player: ["保存为预设", "save-preset"],
    presets: ["保存当前队列", "save-preset"],
    analysis: ["返回", "back"],
  };
  topAction.hidden = !actions[target];
  if (actions[target]) [topAction.textContent, topAction.dataset.action] = actions[target];
  document.querySelector(".workspace-grid").classList.toggle("full", target === "player" || target === "analysis");
  const slot = target === "player" ? $("player-controls-slot") : $("player-dock");
  if ($("playback-card").parentNode !== slot) slot.append($("playback-card"));
  window.scrollTo(0, 0);
  render();
  if (target === "studio") redrawLive();
}

async function importFiles(files) {
  const allowed = files.filter(file => file.type.startsWith("audio/") ||
    /\.(aac|amr|flac|m4a|mp3|mp4|ogg|opus|wav|webm)$/i.test(file.name));
  if (!allowed.length) return notify("请选择音频文件");
  const newClips = await Promise.all(allowed.map(async blob => ({
    id: crypto.randomUUID(), name: blob.name, created: Date.now(), blob,
    source: "imported", folder, duration: await readDuration(blob),
  })));
  await commit({}, newClips);
  notify(`已导入 ${newClips.length} 段录音`);
}

async function loadDemo() {
  const examples = demoClips();
  const queue = [...new Set([...model.queue, ...examples.map(clip => clip.id)])];
  await commit({ queue }, examples.filter(clip => !ids.has(clip.id)));
  showPage("player");
}

function readDuration(blob) {
  return new Promise(resolve => {
    const probe = new Audio();
    const url = URL.createObjectURL(blob);
    let ended = false;
    const finish = value => {
      if (ended) return;
      ended = true;
      clearTimeout(timer);
      probe.removeAttribute("src");
      probe.load();
      URL.revokeObjectURL(url);
      resolve(Number.isFinite(value) ? value : 0);
    };
    const timer = setTimeout(() => finish(0), 2500);
    probe.preload = "metadata";
    probe.onloadedmetadata = () => finish(probe.duration);
    probe.onerror = () => finish(0);
    probe.src = url;
  });
}

async function createFolder() {
  const name = await askName("新建文件夹");
  if (!name) return;
  const item = { id: crypto.randomUUID(), name };
  await commit({ folders: [...model.folders, item] });
  folder = item.id;
  renderLibrary();
}

async function moveToFolder(items) {
  if (!items.length) return;
  const picker = node("select", null, "field");
  picker.setAttribute("aria-label", "目标文件夹");
  picker.append(new Option("未分类", ""), ...model.folders.map(item => new Option(item.name, item.id)), new Option("＋ 新建文件夹", "create"));
  if (!(await dialog("移动到文件夹", picker, { confirm: "移动" }))) return;
  let target = picker.value;
  let folders = model.folders;
  if (target === "create") {
    const name = await askName("新建文件夹");
    if (!name) return;
    target = crypto.randomUUID();
    folders = [...folders, { id: target, name }];
  }
  await commit({ folders }, items.map(clip => ({ ...clip, folder: target })));
  selected.clear();
  renderLibrary();
}

async function removeClips(items) {
  if (!items.length || !await dialog("删除录音", node("p", `从网页录音库删除 ${items.length} 段录音？`), { confirm: "删除" })) return;
  const removed = new Set(items.map(clip => clip.id));
  await commit({
    queue: model.queue.filter(id => !removed.has(id)),
    presets: model.presets.map(preset => ({ ...preset, ids: preset.ids.filter(id => !removed.has(id)) })),
  }, [], [...removed]);
  for (const id of removed) selected.delete(id);
  if (removed.has(currentId)) releaseAudio();
  render();
}

function download(clip) {
  const suffix = /\.([a-z0-9]+)$/i.exec(clip.blob.name || "")?.[0];
  const extension = clip.extension ? "." + clip.extension : suffix || "";
  const url = URL.createObjectURL(clip.blob);
  const link = node("a");
  link.href = url;
  link.download = extension && !clip.name.toLowerCase().endsWith(extension.toLowerCase()) ? clip.name + extension : clip.name;
  document.body.append(link);
  link.click();
  link.remove();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}

async function clipMenu(clip, scope) {
  const entries = [
    ["离线分析", () => openAnalysis(clip)],
    ["下载音频", () => download(clip)],
    ["重命名", async () => {
      const name = await askName("重命名录音", clip.name);
      if (name) await commit({}, [{ ...clip, name }]);
    }],
  ];
  if (scope === "queue") {
    entries.push(["上移", () => moveQueue(clip.id, -1)], ["下移", () => moveQueue(clip.id, 1)],
      ["移出队列", () => setQueue(model.queue.filter(id => id !== clip.id))]);
  } else {
    entries.unshift(["加入队列", () => enqueue([clip.id])]);
    entries.push(["移动到文件夹", () => moveToFolder([clip])], ["删除录音", () => removeClips([clip])]);
  }
  await menu(clip.name, entries);
}

function nextIndex(delta, automatic = false) {
  const position = model.queue.indexOf(currentId);
  if (automatic && model.mode === "repeat") return position;
  if (automatic && model.mode === "shuffle") {
    const remaining = model.queue.filter(id => !visited.has(id));
    return remaining.length ? model.queue.indexOf(remaining[Math.floor(Math.random() * remaining.length)]) : -1;
  }
  return position < 0 ? 0 : position + delta;
}

function releaseAudio() {
  audio.pause();
  audio.removeAttribute("src");
  audio.load();
  if (audioUrl) URL.revokeObjectURL(audioUrl);
  currentId = audioUrl = undefined;
  syncPlayers();
}

async function playTrack(id, start = false) {
  if (!ids.has(id)) return;
  if (capture) return notify("请先暂停录音或停止试音");
  analysisAudio.pause();
  if (currentId !== id) {
    releaseAudio();
    currentId = id;
    audioUrl = URL.createObjectURL(ids.get(id).blob);
    audio.src = audioUrl;
  } else if (start || audio.ended) audio.currentTime = 0;
  visited.add(id);
  try {
    await audio.play();
  } catch {
    notify("无法播放该文件，请检查浏览器是否支持此格式");
  }
  renderQueue();
  syncPlayers();
}

async function setQueue(queue) {
  await commit({ queue });
  visited = new Set(currentId ? [currentId] : []);
  if (currentId && !queue.includes(currentId)) releaseAudio();
  renderQueue();
}

async function enqueue(newIds) {
  if (!newIds.length) return;
  await setQueue([...new Set([...model.queue, ...newIds])]);
  selected.clear();
  renderLibrary();
  notify("已加入播放队列");
}

async function moveQueue(id, delta) {
  const queue = [...model.queue];
  const from = queue.indexOf(id), to = from + delta;
  if (to < 0 || to >= queue.length) return;
  [queue[from], queue[to]] = [queue[to], queue[from]];
  await setQueue(queue);
}

async function savePreset() {
  if (!model.queue.length) return notify("播放队列为空");
  const name = await askName("保存播放队列");
  if (!name) return;
  await commit({ presets: [preset(name, model.queue), ...model.presets] });
  notify("已保存预设");
}

function preset(name, clips) {
  return { id: crypto.randomUUID(), name, ids: [...clips], created: Date.now() };
}

async function loadPreset(item) {
  await setQueue(item.ids.filter(id => ids.has(id)));
  showPage("player");
}

async function presetMenu(item) {
  await menu(item.name, [
    ["载入队列", () => loadPreset(item)],
    ["追加到队列", () => enqueue(item.ids.filter(id => ids.has(id)))],
    ["重命名", async () => {
      const name = await askName("重命名预设", item.name);
      if (name) await commit({ presets: model.presets.map(old => old.id === item.id ? { ...old, name } : old) });
    }],
    ["删除预设", async () => {
      if (await dialog("删除预设", node("p", item.name), { confirm: "删除" })) {
        await commit({ presets: model.presets.filter(old => old.id !== item.id) });
      }
    }],
  ]);
}

function syncPlayers() {
  const track = ids.get(currentId);
  $("player-dock").dataset.hasTrack = !!track;
  $("current-track").textContent = track?.name || "未播放";
  $("queue-count").textContent = model.queue.length ? `${model.queue.length} 段录音` : "队列为空";
  $("play-toggle").textContent = audio.paused ? "播放" : "暂停";
  $("play-toggle").disabled = model.queue.length === 0;
  const duration = Number.isFinite(audio.duration) ? audio.duration : track?.duration || 0;
  $("play-time").textContent = `${formatTime(audio.currentTime)} / ${formatTime(duration)}`;
  $("play-position").disabled = !(duration > 0);
  if (!$("play-position").matches(":active")) $("play-position").value = duration ? audio.currentTime / duration * 1000 : 0;
  $("play-mode").value = model.mode;
}

function syncStudio() {
  const status = $("record-status");
  const live = !!capture;
  const trial = capture?.trial;
  status.dataset.live = live;
  status.lastChild.textContent = starting ? "正在打开麦克风" : saving ? "正在保存片段" : trial ? "试音中" : live ? "录音中" :
    session?.pending ? "片段待保存" : session ? "录音已暂停" : "准备就绪";
  $("record-clock").textContent = formatTime(live ? (performance.now() - capture.started) / 1000 : session?.total || 0);
  $("record-button").textContent = session?.pending ? "保存片段" : live && !trial ? "暂停并保存" :
    session ? "继续录音" : "开始长录音";
  $("record-button").disabled = starting || saving || !!trial;
  $("trial-button").textContent = trial ? "停止试音" : "开始试音";
  $("trial-button").disabled = starting || saving || !!session;
  $("finish-button").disabled = starting || saving || !session;
  $("formats").disabled = starting || saving || live || !!session;
}

async function startCapture(trial) {
  if (!navigator.mediaDevices?.getUserMedia) return notify("请在 HTTPS 或 localhost 上使用麦克风");
  if (!trial && !globalThis.MediaRecorder) return notify("此浏览器无法录制音频");
  audio.pause();
  analysisAudio.pause();
  starting = true;
  syncStudio();
  let stream, context;
  try {
    context = new AudioContext();
    await context.resume();
    stream = await navigator.mediaDevices.getUserMedia({ audio: {
      echoCancellation: false, noiseSuppression: false, autoGainControl: false,
    } });
    if (trial && (page !== "studio" || document.hidden)) {
      stream.getTracks().forEach(track => track.stop());
      await context.close();
      return;
    }
    liveWave = null;
    liveColumns = [];
    $("live-pitch").textContent = "— Hz";
    const input = context.createMediaStreamSource(stream);
    const analyser = context.createAnalyser();
    analyser.fftSize = 4096;
    input.connect(analyser);
    const recording = { stream, context, analyser, trial, started: performance.now(), lastFrame: 0, lastPitch: 0 };
    if (!trial) {
      const format = session?.format || supportedFormats[Number($("formats").value)];
      const recorder = new MediaRecorder(stream, format ? { mimeType: format[0] } : undefined);
      const chunks = [];
      recording.file = new Promise(resolve => {
        recorder.addEventListener("dataavailable", event => {
          if (event.data.size) chunks.push(event.data);
        });
        recorder.addEventListener("stop", () => resolve(new Blob(chunks, { type: recorder.mimeType || chunks[0]?.type })), { once: true });
      });
      recording.recorder = recorder;
      recorder.start(1500);
      if (!session) session = { ids: [], total: 0, format, started: new Date() };
    }
    capture = recording;
    for (const track of stream.getAudioTracks()) track.addEventListener("ended", () => {
      if (capture !== recording) return;
      if (trial) stopTrial();
      else void saveInterruptedSegment(recording);
    });
    if (recording.recorder) recording.recorder.addEventListener("stop", () => {
      if (capture === recording) void saveInterruptedSegment(recording);
    }, { once: true });
    updateAnimation();
  } catch (error) {
    stream?.getTracks().forEach(track => track.stop());
    if (context && context.state !== "closed") await context.close();
    notify(error.name === "NotAllowedError" ? "麦克风权限未开启" : "无法打开麦克风");
  } finally {
    starting = false;
    syncStudio();
  }
}

async function saveInterruptedSegment(recording) {
  if (capture !== recording) return;
  try {
    await saveSegment();
    notify("录音中断，已处理当前片段");
  } catch (error) {
    console.error(error);
    notify("片段尚未保存，请在录音室重试");
  }
}

function detachCapture() {
  const old = capture;
  capture = null;
  old.stream.getTracks().forEach(track => track.stop());
  if (old.context.state !== "closed") void old.context.close();
  return old;
}

function stopTrial() {
  if (capture?.trial) detachCapture();
  syncStudio();
}

async function saveSegment() {
  if (saving) return;
  saving = true;
  syncStudio();
  try {
    if (capture && !capture.trial) {
      const recording = capture;
      capture = null; // Ignore the recorder's own stop notification during an intentional stop.
      const seconds = (performance.now() - recording.started) / 1000;
      if (recording.recorder.state !== "inactive") recording.recorder.stop();
      recording.stream.getTracks().forEach(track => track.stop());
      if (recording.context.state !== "closed") void recording.context.close();
      const blob = await recording.file;
      if (blob.size) session.pending = { blob, seconds };
    }
    if (!session?.pending) return;
    const { blob, seconds } = session.pending;
    const day = dateStamp();
    const number = model.recordingDay === day ? model.recordingNumber + 1 : 1;
    const extension = session.format?.[2] || (blob.type.includes("mp4") ? "m4a" : blob.type.includes("ogg") ? "ogg" : "webm");
    const clip = { id: crypto.randomUUID(), name: `${day}-${number}`, blob, extension, duration: seconds,
      source: "recorded", folder: "", created: Date.now() };
    await commit({ recordingDay: day, recordingNumber: number }, [clip]);
    session.ids.push(clip.id);
    session.total += seconds;
    session.pending = undefined;
  } finally {
    saving = false;
    syncStudio();
    renderSegments();
  }
}

async function finishRecording() {
  if (!session) return;
  await saveSegment();
  if (session.ids.length) {
    const name = `${dateStamp(session.started)} ${session.started.toLocaleTimeString("zh-CN", { hour12: false })} 长录音`;
    const result = preset(name, session.ids.filter(id => ids.has(id)));
    if (result.ids.length) await commit({ presets: [result, ...model.presets] });
    notify("录音已结束，片段已保存");
  }
  latestSegments = session.ids;
  session = undefined;
  syncStudio();
  renderSegments();
}

function redrawLive() {
  const chart = $("live-chart");
  if (graphMode === "spectrum") drawSpectrum(chart, liveColumns);
  else drawWave(chart, liveWave);
  $("live-axis").replaceChildren(node("span", graphMode === "spectrum" ? "0–6 kHz" : "窗口起点"), node("span", "当前"));
}

function liveFrame(now) {
  if (now - capture.lastFrame < 55) return;
  capture.lastFrame = now;
  if (!liveWave) liveWave = new Float32Array(capture.analyser.fftSize);
  capture.analyser.getFloatTimeDomainData(liveWave);
  if (graphMode === "spectrum") {
    capture.frequency ||= new Uint8Array(capture.analyser.frequencyBinCount);
    capture.analyser.getByteFrequencyData(capture.frequency);
    const bins = Math.min(capture.frequency.length - 1, 6000 * capture.analyser.fftSize / capture.context.sampleRate);
    liveColumns.push(Uint8Array.from({ length: 64 }, (_, i) => capture.frequency[Math.round(i * bins / 64)]));
    if (liveColumns.length > 100) liveColumns.shift();
    drawSpectrum($("live-chart"), liveColumns);
  } else drawWave($("live-chart"), liveWave);
  if (now - capture.lastPitch >= 180) {
    const result = measure(liveWave, capture.context.sampleRate);
    $("live-pitch").textContent = pitchLabel(result.hz);
    syncStudio();
    capture.lastPitch = now;
  }
}

function openAnalysis(clip) {
  audio.pause();
  analysisReturn = page;
  const input = { clip, url: URL.createObjectURL(clip.blob), duration: clip.duration, at: 0, start: 0, measuredAt: -1 };
  analysis = input;
  analysisAudio.src = input.url;
  $("analysis-status").textContent = "正在分析";
  $("offline-pitch").textContent = $("offline-level").textContent = "—";
  showPage("analysis");
  refreshAnalysis();
  void keepAnalysisAwake(input);
  void decodeAnalysis(input);
}

async function keepAnalysisAwake(input) {
  if (document.hidden || input.wakeLock?.released === false || !navigator.wakeLock) return;
  try {
    const lock = await navigator.wakeLock.request("screen");
    if (analysis === input) input.wakeLock = lock;
    else await lock.release();
  } catch {
    // The browser may deny the wake lock in low-power mode.
  }
}

function closeAnalysis() {
  if (!analysis) return;
  const url = analysis.url;
  if (analysis.wakeLock) void analysis.wakeLock.release();
  analysis = null;
  analysisAudio.pause();
  analysisAudio.removeAttribute("src");
  analysisAudio.load();
  URL.revokeObjectURL(url);
}

async function decodeAnalysis(input) {
  try {
    if (input.clip.blob.size > 140 * 1024 ** 2 || input.duration > 5400) {
      if (analysis === input) $("analysis-status").textContent = "文件较长，仅提供播放";
      return;
    }
    const context = new OfflineAudioContext(1, 1, 16000);
    const sound = await context.decodeAudioData(await input.clip.blob.arrayBuffer());
    if (analysis !== input) return;
    const samples = new Float32Array(sound.length);
    for (let channel = 0; channel < sound.numberOfChannels; channel++) {
      const data = sound.getChannelData(channel);
      for (let i = 0; i < samples.length; i++) samples[i] += data[i] / sound.numberOfChannels;
    }
    input.samples = samples;
    input.duration = sound.duration;
    input.rate = sound.sampleRate;
    $("analysis-status").textContent = "";
    refreshAnalysis();
  } catch {
    if (analysis === input) $("analysis-status").textContent = "无法分析此格式";
  }
}

function refreshAnalysis() {
  if (!analysis || page !== "analysis") return;
  const { duration, at, start, samples, rate } = analysis;
  const end = Math.min(duration || 0, start + 12);
  $("analysis-time").textContent = `${formatTime(at, true)} / ${formatTime(duration, true)}`;
  $("cursor-time").textContent = formatTime(at, true);
  $("analysis-position").value = duration ? at / duration * 10000 : 0;
  $("analysis-cursor").value = end > start ? (at - start) / (end - start) * 1000 : 0;
  $("analysis-position").disabled = !(duration > 0);
  $("analysis-cursor").disabled = !(end > start);
  $("analysis-play").disabled = !duration && analysisAudio.readyState === 0;
  $("analysis-play").textContent = analysisAudio.paused ? "播放" : "暂停";
  $("analysis-axis").replaceChildren(node("span", formatTime(start, true)),
    node("span", analysisMode === "spectrum" ? "0–6 kHz" : ""), node("span", formatTime(end, true)));
  drawOffline($("offline-chart"), samples, rate, start, end, at, analysisMode);
  if (samples && (analysis.measuredAt < 0 || Math.abs(at - analysis.measuredAt) >= .12)) {
    const from = Math.max(0, Math.floor((at - .14) * rate));
    const to = Math.min(samples.length, Math.max(from + 1, Math.ceil((at + .14) * rate)));
    const result = measure(samples.subarray(from, to), rate);
    $("offline-pitch").textContent = pitchLabel(result.hz);
    $("offline-level").textContent = Number.isFinite(result.db) ? `${result.db.toFixed(1)} dBFS` : "—";
    analysis.measuredAt = at;
  }
}

function setAnalysisTime(at, center = false) {
  if (!analysis) return;
  analysis.at = Math.max(0, Math.min(analysis.duration, at));
  if (center || analysis.at > analysis.start + 7 || analysis.at < analysis.start) {
    const desired = Math.max(0, analysis.at - 6);
    analysis.start = Math.min(Math.max(0, analysis.duration - 12), center ? desired : Math.floor(desired * 4) / 4);
  }
  refreshAnalysis();
}

function seekAnalysis(at, center = false) {
  setAnalysisTime(at, center);
  if (analysisAudio.readyState > 0) analysisAudio.currentTime = analysis.at;
}

function updateAnimation() {
  if (animation) return;
  animation = requestAnimationFrame(now => {
    animation = 0;
    if (capture && page === "studio") liveFrame(now);
    if (capture && page === "studio") updateAnimation();
  });
}

function showHelp() {
  const guide = node("div");
  [
    "录音库 · 选择手机或电脑里的音频文件，也可以载入两段内置示例试听。勾选多段后可以加入队列、移动或删除。",
    "录音室 · 试音只显示图表。长录音每次暂停保存一段，结束时生成预设。录音格式由浏览器提供。",
    "离线分析 · 从录音菜单打开。上方进度条跳转整段录音，图下进度条在当前范围内微调。",
    "录音和导入的副本保存在当前浏览器。清除网站数据会移除这些副本，请下载重要录音备份。",
  ].forEach(text => guide.append(node("p", text)));
  return dialog("使用帮助", guide);
}

const selectedClips = () => [...selected].map(id => ids.get(id)).filter(Boolean);
const actions = {
  import: () => $("files").click(),
  help: showHelp,
  "enqueue-selected": () => enqueue([...selected]),
  "move-selected": () => moveToFolder(selectedClips()),
  "delete-selected": () => removeClips(selectedClips()),
  "clear-selection": () => { selected.clear(); renderLibrary(); },
  play: () => audio.paused ? playTrack(currentId || model.queue[0]) : audio.pause(),
  prev: () => playTrack(model.queue[nextIndex(-1)], true),
  next: () => playTrack(model.queue[nextIndex(1)], true),
  "save-preset": savePreset,
  "clear-queue": async () => {
    if (model.queue.length && await dialog("清空队列", node("p", `移出队列中的 ${model.queue.length} 段录音？`), { confirm: "清空" })) await setQueue([]);
  },
  record: () => capture || session?.pending ? saveSegment() : startCapture(false),
  trial: () => capture?.trial ? stopTrial() : startCapture(true),
  finish: finishRecording,
  back: () => showPage(analysisReturn),
  "analysis-play": async () => {
    if (capture) return notify("请先暂停录音或停止试音");
    if (!analysisAudio.paused) return analysisAudio.pause();
    audio.pause();
    if (analysisAudio.ended) setAnalysisTime(0, true);
    analysisAudio.currentTime = analysis.at;
    try { await analysisAudio.play(); } catch { notify("无法播放这段录音"); }
  },
};

async function init() {
  db = await openLibrary();
  const [clips, settings] = await Promise.all([read(db, "clips"), read(db, "settings", "library")]);
  clips.forEach(clip => ids.set(clip.id, clip));
  if (settings) model = { ...model, ...settings };
  model.queue = model.queue.filter(id => ids.has(id));
  $("formats").replaceChildren(...(supportedFormats.length ?
    supportedFormats.map((format, index) => new Option(format[1], index)) : [new Option("浏览器默认格式", "")]));
  document.addEventListener("click", event => {
    const button = event.target.closest("button");
    if (!button || button.disabled) return;
    if (button.dataset.action) void run(actions[button.dataset.action]);
    if (button.dataset.page) {
      showPage(button.dataset.page);
      updateAnimation();
    }
    if (button.dataset.filter) { filter = button.dataset.filter; renderLibrary(); }
    if (button.dataset.graph) {
      graphMode = button.dataset.graph;
      all("[data-graph]").forEach(item => item.setAttribute("aria-pressed", item === button));
      redrawLive();
    }
    if (button.dataset.analysisGraph) {
      analysisMode = button.dataset.analysisGraph;
      all("[data-analysis-graph]").forEach(item => item.setAttribute("aria-pressed", item === button));
      refreshAnalysis();
    }
  });
  $("files").addEventListener("change", () => {
    const files = [...$("files").files];
    $("files").value = "";
    if (files.length) void run(() => importFiles(files));
  });
  $("search").addEventListener("input", () => { keyword = $("search").value.toLowerCase().trim(); renderLibrary(); });
  $("folders").addEventListener("change", () => {
    if ($("folders").value === "create") {
      $("folders").value = folder;
      void run(createFolder);
    } else {
      folder = $("folders").value;
      renderLibrary();
    }
  });
  $("play-mode").addEventListener("change", () => {
    const mode = $("play-mode").value;
    visited = new Set(currentId ? [currentId] : []);
    void run(() => commit({ mode }));
  });
  $("play-position").addEventListener("input", () => {
    const duration = Number.isFinite(audio.duration) ? audio.duration : ids.get(currentId)?.duration || 0;
    if (duration && audio.readyState > 0) audio.currentTime = duration * Number($("play-position").value) / 1000;
  });
  ["loadedmetadata", "play", "pause", "ended", "timeupdate"].forEach(event => audio.addEventListener(event, syncPlayers));
  audio.addEventListener("ended", () => {
    const next = model.queue[nextIndex(1, true)];
    if (next) void playTrack(next, true);
    else visited.clear();
  });
  audio.addEventListener("error", () => {
    if (audio.getAttribute("src")) notify("浏览器无法解码这段音频");
  });
  $("analysis-position").addEventListener("input", () => seekAnalysis(analysis.duration * Number($("analysis-position").value) / 10000, true));
  $("analysis-cursor").addEventListener("input", () => seekAnalysis(analysis.start +
    Math.min(12, analysis.duration - analysis.start) * Number($("analysis-cursor").value) / 1000));
  analysisAudio.addEventListener("loadedmetadata", () => {
    if (!analysis) return;
    if (Number.isFinite(analysisAudio.duration)) analysis.duration = analysisAudio.duration;
    refreshAnalysis();
  });
  for (const event of ["play", "pause", "timeupdate", "ended"]) analysisAudio.addEventListener(event, () => {
    if (analysis) setAnalysisTime(analysisAudio.currentTime);
  });
  window.addEventListener("resize", () => {
    if (page === "studio") redrawLive();
    else if (page === "analysis") refreshAnalysis();
  });
  document.addEventListener("visibilitychange", () => {
    if (document.hidden && capture?.trial) stopTrial();
    if (!document.hidden && analysis) void keepAnalysisAwake(analysis);
  });
  window.addEventListener("beforeunload", event => {
    if ((capture && !capture.trial) || saving || session?.pending) { event.preventDefault(); event.returnValue = ""; }
  });
  showPage("library");
}

init().catch(error => {
  console.error(error);
  notify("浏览器存储不可用，请从 HTTPS 或 localhost 打开网页");
  grid($("live-chart"));
});
