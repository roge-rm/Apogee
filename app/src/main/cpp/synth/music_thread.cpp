#include "music_thread.h"

#include <chrono>

#include "music_decoder.h"

namespace apogee {

MusicThread::MusicThread(MusicPlayer& player) : player_(player), thread_([this] { run(); }) {}

MusicThread::~MusicThread() {
    {
        std::lock_guard<std::mutex> lock(mutex_);
        quit_ = true;
    }
    changed_.notify_one();
    thread_.join();
}

void MusicThread::load(int piece, std::vector<uint8_t> file) {
    auto shared = std::make_shared<const std::vector<uint8_t>>(std::move(file));
    {
        std::lock_guard<std::mutex> lock(mutex_);
        loadedPiece_ = piece;
        loaded_ = std::move(shared);
        woken_ = true;
    }
    changed_.notify_one();
}

void MusicThread::play(int piece, int start, float fadeSeconds) {
    player_.play(piece, start, fadeSeconds);
    {
        std::lock_guard<std::mutex> lock(mutex_);
        woken_ = true;
    }
    changed_.notify_one();
}

void MusicThread::pause(bool paused) {
    {
        std::lock_guard<std::mutex> lock(mutex_);
        paused_ = paused;
        woken_ = true;
    }
    changed_.notify_one();
}

void MusicThread::run() {
    MusicDecoder decoder;
    std::shared_ptr<const std::vector<uint8_t>> open;
    int openPiece = 0;
    std::vector<float> chunk(kMusicChunk * 2);
    MusicRequest request;

    std::unique_lock<std::mutex> lock(mutex_);
    while (!quit_) {
        const auto woken = [this] { return woken_ || quit_; };
        if (paused_ || player_.idle()) {
            changed_.wait(lock, woken);
            woken_ = false;
            continue;
        }
        if (!player_.next(request)) {
            // The ring's full. It holds over a second, so there's time to look again.
            changed_.wait_for(lock, std::chrono::milliseconds(150), woken);
            woken_ = false;
            continue;
        }
        if (openPiece != request.piece) {
            if (loadedPiece_ != request.piece) {
                // Its file is on the way, or something else is wanted by now.
                player_.giveBack();
                changed_.wait(lock, woken);
                woken_ = false;
                continue;
            }
            decoder.close();
            open = loaded_;
            openPiece = open && decoder.open(open->data(), static_cast<int>(open->size())) ? request.piece : 0;
        }
        lock.unlock();
        const int got = openPiece == request.piece ? decoder.read(request.position, chunk.data(), request.frames) : 0;
        player_.supply(chunk.data(), got);
        lock.lock();
    }
}

}  // namespace apogee
