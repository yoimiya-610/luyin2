const sampleRate = 16000;
const duration = 3;

export function demoClips(created = Date.now()) {
  return [
    ["demo-a4", "示例 · A4.wav", 440],
    ["demo-c5", "示例 · C5.wav", 523.251],
  ].map(([id, name, hz], i) => ({
    id, name, blob: createTone(hz), duration, source: "imported",
    extension: "wav", folder: "", created: created - i,
  }));
}

function createTone(hz) {
  const samples = sampleRate * duration;
  const bytes = new Uint8Array(44 + samples * 2);
  const view = new DataView(bytes.buffer);
  const text = (at, value) => bytes.set(new TextEncoder().encode(value), at);
  text(0, "RIFF");
  view.setUint32(4, bytes.length - 8, true);
  text(8, "WAVEfmt ");
  view.setUint32(16, 16, true);
  view.setUint16(20, 1, true);
  view.setUint16(22, 1, true);
  view.setUint32(24, sampleRate, true);
  view.setUint32(28, sampleRate * 2, true);
  view.setUint16(32, 2, true);
  view.setUint16(34, 16, true);
  text(36, "data");
  view.setUint32(40, samples * 2, true);
  for (let i = 0; i < samples; i++) {
    const t = i / sampleRate;
    const envelope = Math.min(1, t * 16, (duration - t) * 16);
    const phase = 2 * Math.PI * hz * t;
    const value = envelope * (.24 * Math.sin(phase) + .05 * Math.sin(2 * phase));
    view.setInt16(44 + 2 * i, Math.round(value * 32767), true);
  }
  return new Blob([bytes], { type: "audio/wav" });
}
