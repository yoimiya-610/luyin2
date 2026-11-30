const PALETTE = ["#102e29", "#234e68", "#605e95", "#b76586", "#f0ad62", "#f9e4a5"];
const SIZE = 512;
const HANN = Float64Array.from({ length: SIZE }, (_, i) => (1 - Math.cos(2 * Math.PI * i / (SIZE - 1))) / 2);
const offlineFrames = new WeakMap();

export function grid(canvas) {
  const size = canvas.getBoundingClientRect();
  if (size.width === 0 || size.height === 0) return null;
  const scale = Math.min(window.devicePixelRatio || 1, 2);
  const w = Math.round(size.width * scale);
  const h = Math.round(size.height * scale);
  if (canvas.width !== w || canvas.height !== h) {
    canvas.width = w;
    canvas.height = h;
  }
  const context = canvas.getContext("2d");
  context.fillStyle = "#0d2925";
  context.fillRect(0, 0, w, h);
  context.strokeStyle = "#214c3e";
  context.beginPath();
  for (let x = 1; x < 8; x++) {
    context.moveTo(w * x / 8, 0);
    context.lineTo(w * x / 8, h);
  }
  for (let y = 1; y < 4; y++) {
    context.moveTo(0, h * y / 4);
    context.lineTo(w, h * y / 4);
  }
  context.stroke();
  return { context, w, h, scale };
}

export function drawWave(canvas, samples) {
  const plot = grid(canvas);
  if (!plot || !samples) return;
  const { context, w, h, scale } = plot;
  context.strokeStyle = "#b8ebc7";
  context.lineWidth = 1.6 * scale;
  context.beginPath();
  for (let i = 0; i < samples.length; i++) {
    const x = w * i / (samples.length - 1);
    const y = h * (.5 - samples[i] * .44);
    if (i === 0) context.moveTo(x, y);
    else context.lineTo(x, y);
  }
  context.stroke();
}

export function drawSpectrum(canvas, columns) {
  const plot = grid(canvas);
  if (!plot || columns.length === 0) return;
  const { context, w, h } = plot;
  const width = w / 100;
  for (let x = 0; x < columns.length; x++) {
    const values = columns[x];
    const height = h / values.length;
    for (let y = 0; y < values.length; y++) {
      context.fillStyle = PALETTE[Math.min(PALETTE.length - 1, Math.floor(values[y] / 256 * PALETTE.length))];
      context.fillRect(w - (columns.length - x) * width, h - (y + 1) * height, Math.ceil(width), Math.ceil(height));
    }
  }
}

function spectrumAt(samples, center, rate) {
  const real = new Float64Array(SIZE);
  const imaginary = new Float64Array(SIZE);
  for (let i = 0, reversed = 0; i < SIZE; i++) {
    real[reversed] = (samples[center + i - SIZE / 2] || 0) * HANN[i];
    let bit = SIZE >> 1;
    while (reversed & bit) {
      reversed ^= bit;
      bit >>= 1;
    }
    reversed ^= bit;
  }
  for (let width = 2; width <= SIZE; width *= 2) {
    for (let start = 0; start < SIZE; start += width) {
      for (let j = 0; j < width / 2; j++) {
        const a = start + j;
        const b = a + width / 2;
        const phase = -2 * Math.PI * j / width;
        const re = real[b] * Math.cos(phase) - imaginary[b] * Math.sin(phase);
        const im = real[b] * Math.sin(phase) + imaginary[b] * Math.cos(phase);
        real[b] = real[a] - re;
        imaginary[b] = imaginary[a] - im;
        real[a] += re;
        imaginary[a] += im;
      }
    }
  }
  const stop = Math.min(SIZE / 2, Math.ceil(6000 * SIZE / rate));
  return Uint8Array.from({ length: 72 }, (_, i) => {
    const bin = Math.min(SIZE / 2 - 1, Math.round(i * stop / 72));
    const db = 20 * Math.log10(Math.hypot(real[bin], imaginary[bin]) / (SIZE / 4) + 1e-7);
    return Math.round(255 * Math.max(0, Math.min(1, (db + 85) / 72)));
  });
}

export function drawOffline(canvas, samples, rate, start, end, at, mode) {
  if (!samples || end <= start) {
    grid(canvas);
    return;
  }
  const cached = offlineFrames.get(canvas);
  let chart = cached?.chart;
  const dirty = !cached || cached.samples !== samples || cached.start !== start || cached.end !== end || cached.mode !== mode;
  if (dirty) {
    if (mode === "spectrum") {
      chart = Array.from({ length: 100 }, (_, i) => spectrumAt(samples,
        Math.round((start + (end - start) * (i + .5) / 100) * rate), rate));
    } else {
      const count = 360;
      chart = Float32Array.from({ length: count }, (_, i) => {
        const first = Math.floor((start + (end - start) * i / count) * rate);
        const last = Math.max(first + 1, Math.ceil((start + (end - start) * (i + 1) / count) * rate));
        let peak = 0;
        for (let j = first; j < last && j < samples.length; j++) peak = Math.max(peak, Math.abs(samples[j]));
        return peak;
      });
    }
    offlineFrames.set(canvas, { samples, start, end, mode, chart });
  }
  if (mode === "spectrum") drawSpectrum(canvas, chart);
  else {
    const plot = grid(canvas);
    if (!plot) return;
    const { context, w, h, scale } = plot;
    context.strokeStyle = "#a3d7b4";
    context.lineWidth = scale;
    context.beginPath();
    for (let i = 0; i < chart.length; i++) {
      const x = (i + .5) / chart.length * w;
      const amplitude = chart[i] * h * .47;
      context.moveTo(x, h / 2 - amplitude);
      context.lineTo(x, h / 2 + amplitude);
    }
    context.stroke();
  }
  const context = canvas.getContext("2d");
  const x = Math.max(0, Math.min(canvas.width - 1, (at - start) / (end - start) * canvas.width));
  context.fillStyle = "#f3ca83";
  context.fillRect(x, 0, 2, canvas.height);
}

export function measure(samples, sampleRate) {
  if (samples.length < 64) return { hz: 0, db: -Infinity };
  const step = Math.max(1, Math.round(sampleRate / 12000));
  const values = Float32Array.from({ length: Math.floor(samples.length / step) }, (_, i) => samples[i * step]);
  const mean = values.reduce((a, b) => a + b, 0) / values.length;
  const power = values.reduce((sum, sample) => sum + (sample - mean) ** 2, 0) / values.length;
  const db = 10 * Math.log10(power);
  if (db < -55) return { hz: 0, db };
  const rate = sampleRate / step;
  const minLag = Math.max(2, Math.floor(rate / 1600));
  const maxLag = Math.min(Math.floor(rate / 45), Math.floor(values.length / 2) - 1);
  const scores = new Float32Array(maxLag + 2);
  let best = 0;
  for (let lag = minLag; lag <= maxLag; lag++) {
    let cross = 0, energy = 0;
    for (let i = 0; i < values.length - maxLag; i++) {
      const a = values[i] - mean, b = values[i + lag] - mean;
      cross += a * b;
      energy += a * a + b * b;
    }
    scores[lag] = 2 * cross / (energy || 1);
    best = Math.max(best, scores[lag]);
  }
  for (let lag = minLag + 1; lag < maxLag; lag++) {
    if (scores[lag] < Math.max(.78, best * .93) || scores[lag] < scores[lag - 1] || scores[lag] < scores[lag + 1]) continue;
    const curvature = scores[lag - 1] - 2 * scores[lag] + scores[lag + 1];
    const offset = curvature ? .5 * (scores[lag - 1] - scores[lag + 1]) / curvature : 0;
    return { hz: rate / (lag + offset), db };
  }
  return { hz: 0, db };
}

export function pitchLabel(hz) {
  if (!(hz > 0)) return "— Hz";
  const midi = Math.round(69 + 12 * Math.log2(hz / 440));
  const names = ["C", "C♯", "D", "D♯", "E", "F", "F♯", "G", "G♯", "A", "A♯", "B"];
  return `${names[(midi % 12 + 12) % 12]}${Math.floor(midi / 12) - 1} · ${hz.toFixed(1)} Hz`;
}
