#include "music.h"

#include <algorithm>
#include <cmath>
#include <cstring>

namespace apogee {

namespace {
uint32_t keyOf(uint64_t wanted) { return static_cast<uint32_t>(wanted >> 32); }
int pieceOf(uint32_t key) { return static_cast<int>(key >> 24); }
}  // namespace

MusicPlayer::MusicPlayer(float sampleRate)
    : ring_(kRing * 2, 0.0f), sampleRate_(sampleRate), ratio_(kMusicRate / static_cast<double>(sampleRate)) {
    flowStep_ = 1.0f / (0.005f * sampleRate);
    dryAt_ = static_cast<uint32_t>(0.006 * kMusicRate) + 8;
}

void MusicPlayer::play(int piece, int start, float fadeSeconds) {
    if (piece < 0 || piece > kMusicPieces) piece = 0;
    const uint32_t key = piece ? (static_cast<uint32_t>(piece) << 24) | (static_cast<uint32_t>(start) & 0xffffff) : 0;
    const uint32_t ms = static_cast<uint32_t>(std::min(60.0f, std::max(0.0f, fadeSeconds)) * 1000.0f);
    wanted_.store((static_cast<uint64_t>(key) << 32) | ms, std::memory_order_release);
}

bool MusicPlayer::idle() const {
    const uint32_t key = keyOf(wanted_.load(std::memory_order_acquire));
    return (key == 0 || key == failed_.load(std::memory_order_relaxed)) && silent_.load(std::memory_order_acquire);
}

bool MusicPlayer::next(MusicRequest& request) {
    if (asked_) return false;
    const uint32_t key = keyOf(wanted_.load(std::memory_order_acquire));
    const bool silent = silent_.load(std::memory_order_acquire);
    if (silent) {
        if (key == 0 || key == failed_.load(std::memory_order_relaxed)) return false;
        if (key != filling_) {
            // Nothing's playing from the ring, so the new piece can take it over.
            ready_.store(0, std::memory_order_release);
            const uint32_t head = head_.load(std::memory_order_relaxed);
            const uint32_t tail = tail_.load(std::memory_order_acquire);
            if (filling_) {
                // Not past its beginning yet if it never played.
                const int32_t played = std::max(0, static_cast<int32_t>(tail - firstFrame_));
                left_[pieceOf(filling_)] = {filling_, firstPosition_ + played};
            }
            const Place& place = left_[pieceOf(key)];
            firstPosition_ = place.key == key ? place.position : 0;
            firstFrame_ = head;
            filling_ = key;
            skipTo_.store(head, std::memory_order_release);
        }
    }
    if (filling_ == 0 || filling_ == failed_.load(std::memory_order_relaxed)) return false;
    const uint32_t head = head_.load(std::memory_order_relaxed);
    const uint32_t space = kRing - (head - tail_.load(std::memory_order_acquire));
    // Once topping up has begun, fill it right up.
    const bool filling = ready_.load(std::memory_order_relaxed) == 0 || space < kRefill;
    if (space < (filling ? static_cast<uint32_t>(kMusicChunk) : kRefill)) return false;
    request.piece = pieceOf(filling_);
    request.position = firstPosition_ + static_cast<int32_t>(head - firstFrame_);
    request.frames = kMusicChunk;
    asked_ = true;
    return true;
}

void MusicPlayer::supply(const float* stereo, int frames) {
    if (!asked_) return;
    asked_ = false;
    if (frames <= 0) {
        failed_.store(filling_, std::memory_order_relaxed);
        return;
    }
    frames = std::min(frames, kMusicChunk);
    const uint32_t head = head_.load(std::memory_order_relaxed);
    for (int i = 0; i < frames; ++i) {
        const uint32_t at = (head + i) & (kRing - 1);
        ring_[at * 2] = stereo[i * 2];
        ring_[at * 2 + 1] = stereo[i * 2 + 1];
    }
    head_.store(head + frames, std::memory_order_release);
    if (head + frames - firstFrame_ >= kPrefill) ready_.store(filling_, std::memory_order_release);
}

void MusicPlayer::begin() {
    const uint64_t wanted = wanted_.load(std::memory_order_acquire);
    const uint32_t key = keyOf(wanted);
    const uint32_t ready = ready_.load(std::memory_order_acquire);
    on_ = key != 0 && key == ready;
    if (on_) silent_.store(false, std::memory_order_release);
    const float seconds = key != 0 && !on_ ? kChangeSeconds : static_cast<float>(wanted & 0xffffffffu) / 1000.0f;
    fadeStep_ = 1.0f / std::max(1.0f, std::max(0.005f, seconds) * sampleRate_);

    blockTail_ = tail_.load(std::memory_order_relaxed);
    const uint32_t skip = skipTo_.load(std::memory_order_acquire);
    if (static_cast<int32_t>(skip - blockTail_) > 0) {
        blockTail_ = skip;
        flow_ = 0;
        phase_ = 0;
        std::memset(history_, 0, sizeof history_);
    }
    blockHead_ = head_.load(std::memory_order_acquire);
}

void MusicPlayer::pop(float& left, float& right) {
    const uint32_t at = blockTail_ & (kRing - 1);
    left = ring_[at * 2];
    right = ring_[at * 2 + 1];
    ++blockTail_;
}

void MusicPlayer::mix(float& left, float& right) {
    left = right = 0;
    if (on_) fade_ = std::min(1.0f, fade_ + fadeStep_);
    else if (fade_ > 0) fade_ = std::max(0.0f, fade_ - fadeStep_);
    if (fade_ <= 0) return;

    // Down to nothing before the ring runs out, and back once there's a good amount in it.
    const uint32_t there = blockHead_ - blockTail_;
    const uint32_t dry = static_cast<uint32_t>(dryAt_ * std::max(1.0, ratio_));
    if (flow_ <= 0 && there < dry + kMusicChunk / 2) return;
    flow_ = there > dry ? std::min(1.0f, flow_ + flowStep_) : std::max(0.0f, flow_ - flowStep_);
    if (flow_ <= 0 || there < 4 + static_cast<uint32_t>(ratio_)) { flow_ = 0; return; }

    if (ratio_ == 1.0) {
        pop(left, right);
    } else {
        // Another rate: a cubic through the four nearest frames.
        phase_ += ratio_;
        while (phase_ >= 1.0) {
            phase_ -= 1.0;
            std::memmove(history_[0], history_[1], sizeof(float) * 6);
            pop(history_[3][0], history_[3][1]);
        }
        const float t = static_cast<float>(phase_);
        float out[2];
        for (int c = 0; c < 2; ++c) {
            const float a = history_[0][c], b = history_[1][c], d = history_[2][c], e = history_[3][c];
            out[c] = b + 0.5f * t * (d - a + t * (2.0f * a - 5.0f * b + 4.0f * d - e + t * (3.0f * (b - d) + e - a)));
        }
        left = out[0];
        right = out[1];
    }
    const float gain = fade_ * fade_ * flow_;
    left *= gain;
    right *= gain;
}

void MusicPlayer::end() {
    tail_.store(blockTail_, std::memory_order_release);
    if (!on_ && fade_ <= 0) silent_.store(true, std::memory_order_release);
}

}  // namespace apogee
