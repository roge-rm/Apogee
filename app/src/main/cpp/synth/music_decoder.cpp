#include "music_decoder.h"

#include <algorithm>
#include <cstdint>

#include "music.h"

#define STB_VORBIS_NO_STDIO
#define STB_VORBIS_NO_PUSHDATA_API
#define STB_VORBIS_NO_INTEGER_CONVERSION
#include "stb_vorbis/stb_vorbis.c"

namespace apogee {

namespace {
/** How long the join takes to smooth over: 10 ms. */
constexpr int kJoinFrames = kMusicRate / 100;
}  // namespace

bool MusicDecoder::open(const uint8_t* bytes, int size) {
    close();
    if (!bytes || size <= 0) return false;
    int error = 0;
    file_ = stb_vorbis_open_memory(bytes, size, &error, nullptr);
    if (!file_) return false;
    const stb_vorbis_info info = stb_vorbis_get_info(file_);
    length_ = static_cast<int64_t>(stb_vorbis_stream_length_in_samples(file_));
    if (info.channels != 2 || info.sample_rate != kMusicRate || length_ <= kMusicChunk || length_ > INT32_MAX) {
        close();
        return false;
    }
    return true;
}

void MusicDecoder::close() {
    if (file_) stb_vorbis_close(file_);
    file_ = nullptr;
    length_ = at_ = 0;
    joinLeft_ = 0;
    wrapped_ = false;
}

int MusicDecoder::read(int64_t position, float* out, int frames) {
    if (!file_ || position < 0) return 0;
    position %= length_;
    if (position != at_) {
        if (!(position == 0 ? stb_vorbis_seek_start(file_) : stb_vorbis_seek(file_, static_cast<unsigned>(position)))) return 0;
        at_ = position;
        joinLeft_ = 0;
        wrapped_ = false;
    }
    int done = 0;
    while (done < frames) {
        float* here = out + done * 2;
        const int want = static_cast<int>(std::min<int64_t>(frames - done, length_ - at_));
        const int got = stb_vorbis_get_samples_float_interleaved(file_, 2, here, want * 2);
        // Short of its own length, it's damaged.
        if (got <= 0) return 0;
        if (wrapped_) {
            // Carry on the line the end was on, and ease over to the beginning.
            for (int c = 0; c < 2; ++c) join_[c] = 2.0f * last_[c] - before_[c] - here[c];
            joinLeft_ = kJoinFrames;
            wrapped_ = false;
        }
        for (int i = 0; i < got && joinLeft_ > 0; ++i, --joinLeft_) {
            const float x = static_cast<float>(joinLeft_) / kJoinFrames;
            const float gain = x * x * (3.0f - 2.0f * x);
            here[i * 2] += join_[0] * gain;
            here[i * 2 + 1] += join_[1] * gain;
        }
        for (int c = 0; c < 2; ++c) {
            before_[c] = got > 1 ? here[(got - 2) * 2 + c] : last_[c];
            last_[c] = here[(got - 1) * 2 + c];
        }
        done += got;
        at_ += got;
        if (at_ >= length_) {
            if (!stb_vorbis_seek_start(file_)) return 0;
            at_ = 0;
            wrapped_ = true;
        }
    }
    return frames;
}

}  // namespace apogee
