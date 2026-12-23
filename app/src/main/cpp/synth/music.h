// Music through the MUSIC bus, streamed. A decoding thread fills a ring that the audio thread
// plays from, so at most about 1.4 s is ever held decoded. No locks, and the audio thread doesn't
// allocate.
//
// Three callers: the game thread says what to play, one decoding thread asks next() what's wanted
// and hands it over with supply(), and the audio thread mixes. In a browser the last two are both
// the audio worklet, with a Web Worker decoding.
#pragma once

#include <atomic>
#include <cstdint>
#include <vector>

namespace apogee {

/** What the pieces are recorded at, in Hz. */
constexpr int kMusicRate = 48000;
/** Pieces are numbered from 1. MusicPiece in audio/MusicScene.kt has the same numbers. */
constexpr int kMusicPieces = 3;
/** The most decoded in one go, in frames. */
constexpr int kMusicChunk = 4096;

/** Wanted next: [frames] of [piece] from [position], which counts on past the end of each loop. */
struct MusicRequest {
    int piece = 0;
    int64_t position = 0;
    int frames = 0;
};

class MusicPlayer {
public:
    explicit MusicPlayer(float sampleRate);

    /**
     * Game thread: fade to [piece] over [fadeSeconds], or out with 0. The same [start] number as
     * the piece had last carries on from where it was, and a new one plays it from the top.
     */
    void play(int piece, int start, float fadeSeconds);

    /** Decoding thread: what to decode now. False with nothing to do, or while the last is still out. */
    bool next(MusicRequest& request);
    /** Decoding thread: the frames next() asked for, interleaved. 0 [frames] means it can't be played. */
    void supply(const float* stereo, int frames);
    /** Decoding thread: gives back what next() asked for, to be asked again. */
    void giveBack() { asked_ = false; }
    /** Decoding thread: silent with nothing wanted, so there's no work until play() is called. */
    bool idle() const;

    /** Audio thread: begin() before a block, mix() for each frame of it, then end(). */
    void begin();
    void mix(float& left, float& right);
    void end();

private:
    static constexpr uint32_t kRing = 65536;      // frames, a power of two
    static constexpr uint32_t kRefill = 16384;    // free frames before topping it up
    static constexpr uint32_t kPrefill = 8192;    // frames there before a piece starts
    static constexpr float kChangeSeconds = 3.0f; // out, when another piece is coming

    void pop(float& left, float& right);

    std::vector<float> ring_;
    std::atomic<uint32_t> head_{0};    // written up to, by the decoding thread
    std::atomic<uint32_t> tail_{0};    // played up to, by the audio thread
    std::atomic<uint32_t> skipTo_{0};  // where the newest piece begins

    // Piece (8 bits), start (24) and fade in ms (32), in one so they're always read together.
    std::atomic<uint64_t> wanted_{0};
    std::atomic<uint32_t> ready_{0};   // the piece and start that can be played, or 0
    std::atomic<bool> silent_{true};

    // The decoding thread's own.
    struct Place { uint32_t key = 0; int64_t position = 0; };
    Place left_[kMusicPieces + 1];     // where each piece was left
    uint32_t filling_ = 0;             // the piece and start being decoded
    std::atomic<uint32_t> failed_{0};
    uint32_t firstFrame_ = 0;          // ring frame the filling began at, and its place in the piece
    int64_t firstPosition_ = 0;
    bool asked_ = false;

    // The audio thread's own.
    float sampleRate_;
    double ratio_;                     // recorded frames per frame played
    double phase_ = 0;
    float history_[4][2] = {};
    uint32_t blockHead_ = 0, blockTail_ = 0;
    uint32_t dryAt_ = 0;               // with fewer frames left than this it fades before running dry
    bool on_ = false;
    float fade_ = 0, fadeStep_ = 0;
    float flow_ = 0, flowStep_ = 0;    // a short fade round an empty ring
};

}  // namespace apogee
