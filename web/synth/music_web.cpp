// The phone's music decoder (app/src/main/cpp/synth) with a plain C face, built as WebAssembly for
// the page's Web Worker (synth-music.js), which is the only thread that uses it.
#include <emscripten/emscripten.h>

#include <cstdlib>

#include "synth/music.h"
#include "synth/music_decoder.h"

namespace {

apogee::MusicDecoder decoder;
uint8_t* file = nullptr;
float out[2 * apogee::kMusicChunk];

}  // namespace

extern "C" {

/** Room for a file of [size] bytes in place of the last one, or null. */
EMSCRIPTEN_KEEPALIVE uint8_t* music_file(int size) {
    decoder.close();
    std::free(file);
    file = static_cast<uint8_t*>(std::malloc(size));
    return file;
}

EMSCRIPTEN_KEEPALIVE int music_open(int size) { return decoder.open(file, size) ? 1 : 0; }
EMSCRIPTEN_KEEPALIVE float* music_out() { return out; }

/** [frames] interleaved frames from [position] into music_out(). 0 if they can't be read. */
EMSCRIPTEN_KEEPALIVE int music_read(double position, int frames) {
    if (frames > apogee::kMusicChunk) return 0;
    return decoder.read(static_cast<int64_t>(position), out, frames);
}

}  // extern "C"
