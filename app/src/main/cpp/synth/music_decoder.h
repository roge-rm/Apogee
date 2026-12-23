// Decodes one piece of music (Ogg Vorbis, 48 kHz stereo) a little at a time, round and round. It
// allocates, so it's never used on the audio thread.
#pragma once

#include <cstdint>

struct stb_vorbis;

namespace apogee {

class MusicDecoder {
public:
    MusicDecoder() = default;
    ~MusicDecoder() { close(); }
    MusicDecoder(const MusicDecoder&) = delete;
    MusicDecoder& operator=(const MusicDecoder&) = delete;

    /** Opens a file of [size] bytes. [bytes] isn't copied, so it has to last until close(). */
    bool open(const uint8_t* bytes, int size);
    void close();

    /**
     * [frames] interleaved frames from [position] into [out]. Any position past the end is further
     * round the loop. Following on from the last read is cheap; anywhere else seeks. Returns
     * [frames], or 0 if it can't be read.
     */
    int read(int64_t position, float* out, int frames);

    /** The loop's length, in frames. */
    int64_t length() const { return length_; }

private:
    stb_vorbis* file_ = nullptr;
    int64_t length_ = 0;
    int64_t at_ = 0;
    // Over the join: how far the end is from the beginning, faded out from the first frame.
    bool wrapped_ = false;
    int joinLeft_ = 0;
    float join_[2] = {};
    float last_[2] = {}, before_[2] = {};
};

}  // namespace apogee
