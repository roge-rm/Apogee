// The decoding thread for a MusicPlayer, on Android and desktop. A browser has a Web Worker in its
// place (web/synth/synth-music.js).
#pragma once

#include <condition_variable>
#include <cstdint>
#include <memory>
#include <mutex>
#include <thread>
#include <vector>

#include "music.h"

namespace apogee {

class MusicThread {
public:
    explicit MusicThread(MusicPlayer& player);
    ~MusicThread();

    /** [piece]'s file, in place of any before it. Empty if there isn't one, and it's left silent. */
    void load(int piece, std::vector<uint8_t> file);
    /** MusicPlayer::play, waking the thread to it. */
    void play(int piece, int start, float fadeSeconds);
    /** Nothing's decoded while paused. */
    void pause(bool paused);

private:
    void run();

    MusicPlayer& player_;
    std::mutex mutex_;
    std::condition_variable changed_;
    bool woken_ = false, paused_ = false, quit_ = false;
    int loadedPiece_ = 0;
    // Shared, so a piece still fading out keeps its file while the next one arrives.
    std::shared_ptr<const std::vector<uint8_t>> loaded_;
    std::thread thread_;
};

}  // namespace apogee
