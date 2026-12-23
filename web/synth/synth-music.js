// Decodes the music for a web page, off the page's own thread and the audio one. The page says
// which file each piece is, and the synth's worklet asks for frames over its own port and gets them
// back there. A piece that can't be loaded answers with none, and stays silent.

const WASI = { fd_write: () => 0, fd_close: () => 0, fd_seek: () => 0 };

const decoder = fetch('synth-music.wasm')
  .then((r) => { if (!r.ok) throw new Error('synth-music.wasm ' + r.status); return r.arrayBuffer(); })
  .then((wasm) => WebAssembly.instantiate(wasm, { wasi_snapshot_preview1: WASI }))
  .then(({ instance }) => { instance.exports._initialize(); return instance.exports; });
decoder.catch((e) => console.warn('ApogeeAudio: no music', e));

/** The page's word on each piece's file. A request can get here before it does. */
const files = new Map();
function fileOf(piece) {
  if (!files.has(piece)) {
    let named;
    const url = new Promise((resolve) => { named = resolve; });
    files.set(piece, { url, named });
  }
  return files.get(piece);
}

let open = 0;

async function read({ piece, position, frames }) {
  const e = await decoder;
  if (open !== piece) {
    const url = await fileOf(piece).url;
    const r = await fetch(url);
    if (!r.ok) throw new Error(url + ' ' + r.status);
    const bytes = new Uint8Array(await r.arrayBuffer());
    open = 0;
    const at = e.music_file(bytes.length);
    if (!at) throw new Error('no room for ' + url);
    new Uint8Array(e.memory.buffer, at, bytes.length).set(bytes);
    if (!e.music_open(bytes.length)) throw new Error('could not read ' + url);
    open = piece;
  }
  const got = e.music_read(position, frames);
  return got ? new Float32Array(e.memory.buffer, e.music_out(), got * 2).slice() : null;
}

self.onmessage = (event) => {
  const m = event.data;
  if (m.type === 'file') fileOf(m.piece).named(m.url);
  else if (m.type === 'port') {
    m.port.onmessage = async (asked) => {
      let frames = null;
      try {
        frames = await read(asked.data);
      } catch (e) {
        console.warn('ApogeeAudio: no music', e);
      }
      m.port.postMessage({ frames }, frames ? [frames.buffer] : []);
    };
  }
};
