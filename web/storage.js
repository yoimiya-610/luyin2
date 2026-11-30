export function openLibrary() {
  return new Promise((resolve, reject) => {
    const request = indexedDB.open("luyin-local", 1);
    request.onupgradeneeded = () => {
      request.result.createObjectStore("clips", { keyPath: "id" });
      request.result.createObjectStore("settings");
    };
    request.onerror = () => reject(request.error);
    request.onsuccess = () => resolve(request.result);
  });
}

export function read(db, store, key) {
  return new Promise((resolve, reject) => {
    const source = db.transaction(store).objectStore(store);
    const request = key === undefined ? source.getAll() : source.get(key);
    request.onsuccess = () => resolve(request.result);
    request.onerror = () => reject(request.error);
  });
}

// Blob and metadata mutations that belong together commit in a single transaction.
export function write(db, { clips = [], removed = [], settings }) {
  return new Promise((resolve, reject) => {
    const transaction = db.transaction(["clips", "settings"], "readwrite");
    transaction.oncomplete = resolve;
    transaction.onabort = () => reject(transaction.error || Error("保存已取消"));
    const tracks = transaction.objectStore("clips");
    for (const clip of clips) tracks.put(clip);
    for (const id of removed) tracks.delete(id);
    if (settings) transaction.objectStore("settings").put(settings, "library");
  });
}

export function dateStamp(date = new Date()) {
  const two = value => String(value).padStart(2, "0");
  return `${date.getFullYear()}${two(date.getMonth() + 1)}${two(date.getDate())}`;
}

export function formatTime(seconds, decimal = false) {
  const value = Math.max(0, Number.isFinite(seconds) ? seconds : 0);
  const whole = Math.floor(value);
  const two = part => String(part).padStart(2, "0");
  const minutes = two(Math.floor(whole / 60) % 60);
  const prefix = whole >= 3600 ? `${Math.floor(whole / 3600)}:` : "";
  return `${prefix}${minutes}:${two(whole % 60)}${decimal ? "." + Math.floor(value % 1 * 10) : ""}`;
}
