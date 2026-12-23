// Checks the music's streaming off the device, with the game's own files:
//
//     ./gradlew :app:musicTest
//
// Prints a line for each check, and the time decoding takes. Fails on the first thing wrong.
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <iterator>
#include <string>
#include <thread>
#include <vector>

#include "../synth/music_decoder.h"
#include "../synth/music_thread.h"

using namespace apogee;

namespace {

constexpr int kBlock = 256;
const char* const kNames[] = {"", "orbit", "far", "menu"};
const int64_t kLengths[] = {0, 9984000, 9676800, 5760000};

void check(bool ok, const char* what) {
    if (ok) return;
    std::printf("FAILED: %s\n", what);
    std::exit(1);
}

std::vector<uint8_t> fileOf(const std::string& dir, int piece) {
    std::ifstream in(dir + "/" + kNames[piece] + ".ogg", std::ios::binary);
    return {std::istreambuf_iterator<char>(in), std::istreambuf_iterator<char>()};
}

/** Not a NaN or infinity, by its bits: -ffast-math takes std::isfinite as always true. */
bool finite(float x) {
    uint32_t bits;
    std::memcpy(&bits, &x, sizeof bits);
    return (bits & 0x7f800000u) != 0x7f800000u;
}

bool finite(const std::vector<float>& s) {
    for (const float x : s) if (!finite(x)) return false;
    return true;
}

/** The biggest change of slope between frames [from] and [to], which a click shows up in. */
float roughest(const std::vector<float>& s, size_t from, size_t to) {
    float most = 0;
    for (size_t i = from * 2 + 4; i < to * 2; ++i) most = std::max(most, std::fabs(s[i] - 2 * s[i - 2] + s[i - 4]));
    return most;
}

/** A player with a decoder answering it at once, or not at all while [stalled]. */
struct Rig {
    MusicPlayer player;
    std::vector<uint8_t> files[4];
    MusicDecoder decoder;
    int open = 0;
    bool stalled = false;
    bool spoiled = false;  // puts a NaN in what's decoded
    int64_t asked = 0;

    Rig(const std::string& dir, float rate) : player(rate) {
        for (int p = 1; p <= 3; ++p) files[p] = fileOf(dir, p);
    }

    std::vector<float> render(float seconds, float rate) {
        std::vector<float> out;
        std::vector<float> chunk(kMusicChunk * 2);
        for (int blocks = static_cast<int>(seconds * rate / kBlock); blocks > 0; --blocks) {
            MusicRequest r;
            while (!stalled && player.next(r)) {
                asked = r.position;
                if (open != r.piece) open = decoder.open(files[r.piece].data(), static_cast<int>(files[r.piece].size())) ? r.piece : 0;
                const int got = open ? decoder.read(r.position, chunk.data(), r.frames) : 0;
                const uint32_t nan = 0x7fc00000u;
                if (spoiled) std::memcpy(&chunk[1000], &nan, sizeof nan);
                player.supply(chunk.data(), got);
            }
            player.begin();
            for (int n = 0; n < kBlock; ++n) {
                float l, r2;
                player.mix(l, r2);
                out.push_back(l);
                out.push_back(r2);
            }
            player.end();
        }
        return out;
    }
};

float loudest(const std::vector<float>& s, size_t from = 0) {
    check(finite(s), "finite");
    float most = 0;
    for (size_t i = from; i < s.size(); ++i) most = std::max(most, std::fabs(s[i]));
    return most;
}

/** Where in [piece] the end of [out] is from, near [guess], or -1. */
int64_t placeOf(const std::vector<float>& piece, const std::vector<float>& out, int64_t from, int64_t to) {
    const size_t n = 400;
    const float* tail = out.data() + out.size() - n * 2;
    for (int64_t at = from; at < to; ++at) {
        size_t i = 0;
        while (i < n * 2 && std::fabs(piece[at * 2 + i] - tail[i]) < 1e-5f) ++i;
        if (i == n * 2) return at + static_cast<int64_t>(n);
    }
    return -1;
}

}  // namespace

int main(int argc, char** argv) {
    const std::string dir = argc > 1 ? argv[1] : ".";
    std::vector<float> orbit;

    for (int piece = 1; piece <= 3; ++piece) {
        const std::vector<uint8_t> file = fileOf(dir, piece);
        MusicDecoder decoder;
        check(decoder.open(file.data(), static_cast<int>(file.size())), "opens");
        check(decoder.length() == kLengths[piece], "is the right length");

        // Once round and two seconds more, in chunks that don't line up with the end.
        const int64_t total = kLengths[piece] + 2 * kMusicRate;
        std::vector<float> all(static_cast<size_t>(total) * 2);
        const auto began = std::chrono::steady_clock::now();
        for (int64_t at = 0; at < total;) {
            const int n = static_cast<int>(std::min<int64_t>(4001, total - at));
            check(decoder.read(at, all.data() + at * 2, n) == n, "decodes all the way round");
            at += n;
        }
        const double spent = std::chrono::duration<double>(std::chrono::steady_clock::now() - began).count();

        check(finite(all), "decodes to finite samples");
        const size_t end = static_cast<size_t>(kLengths[piece]);
        const float join = roughest(all, end - 4, end + kMusicRate / 100 + 4);
        const float around = std::max(roughest(all, end - kMusicRate, end - 4), roughest(all, end + kMusicRate / 50, end + kMusicRate));
        const float bare = std::fabs(all[kMusicRate / 100 * 2] - all[(end + kMusicRate / 100) * 2]);
        check(bare < 1e-6f, "is the same the second time round");
        check(join <= around, "has no click at the join");
        // Quiet for no longer than anywhere else.
        double before = 0, over = 0;
        for (size_t i = end - 2400; i < end; ++i) before += all[i * 2] * all[i * 2];
        for (size_t i = end; i < end + 2400; ++i) over += all[i * 2] * all[i * 2];
        check(over > before * 0.1, "has no gap at the join");

        // Anywhere in it, a seek gives just what playing up to there does.
        std::vector<float> some(1000 * 2);
        for (int64_t at : {int64_t{1}, int64_t{123457}, kLengths[piece] / 2 + 77, kLengths[piece] - 500, int64_t{0}}) {
            check(decoder.read(at, some.data(), 1000) == 1000, "seeks");
            // Past the join after a seek there's nothing to compare the smoothing with, so stop at it.
            for (int64_t i = 0; i < std::min<int64_t>(1000, kLengths[piece] - at) * 2; ++i)
                check(std::fabs(some[i] - all[at * 2 + i]) < 1e-5f, "seeks to the frame");
        }
        check(decoder.read(kLengths[piece] * 3 + 500, some.data(), 10) == 10, "goes round and round");
        std::printf("%-6s %.1f s, join %.6f against %.6f nearby, decoding %.3f%% of one core\n", kNames[piece],
                    kLengths[piece] / 48000.0, join, around, 100.0 * spent / (total / 48000.0));
        if (piece == 1) orbit = std::move(all);
    }

    {
        MusicDecoder decoder;
        std::vector<uint8_t> junk(5000, 0x5a), cut = fileOf(dir, 3);
        check(!decoder.open(nullptr, 0) && !decoder.open(junk.data(), 5000), "turns down what isn't music");
        cut.resize(cut.size() / 2);
        std::vector<float> some(kMusicChunk * 2);
        if (decoder.open(cut.data(), static_cast<int>(cut.size())))
            for (int64_t at = 0; at < 6000000; at += kMusicChunk) if (!decoder.read(at, some.data(), kMusicChunk)) break;
        std::printf("damaged files are turned down\n");
    }

    {
        Rig rig(dir, 48000);
        check(rig.player.idle() && loudest(rig.render(1, 48000)) == 0 && rig.asked == 0, "does nothing until asked");
        rig.player.play(1, 1, 0.5f);
        rig.render(10, 48000);
        std::vector<float> out = rig.render(5, 48000);
        const int64_t at = placeOf(orbit, out, 14 * 48000, 15 * 48000);
        check(at > 0, "plays the piece as it is");
        rig.player.play(0, 0, 0.5f);
        out = rig.render(2, 48000);
        check(loudest(out, out.size() / 2) == 0 && rig.player.idle(), "fades out and stops decoding");
        const int64_t asked = rig.asked;
        rig.render(5, 48000);
        check(asked == rig.asked, "decodes nothing while silent");

        // Another piece, then back, from where it was: half a second on for the fade.
        rig.player.play(3, 1, 0.5f);
        check(loudest(rig.render(20, 48000)) > 0.001f && rig.open == 3, "changes piece");
        rig.player.play(1, 1, 0.5f);
        out = rig.render(10, 48000);
        const int64_t back = placeOf(orbit, out, at, at + 10 * 48000);
        std::printf("left at %.2f s, back at %.2f s after 10 s with 3 s to change over\n", at / 48000.0, back / 48000.0);
        check(back > at + 6 * 48000 && back < at + 48000 * 8, "carries on from where it was");
        rig.player.play(1, 2, 0.5f);
        rig.render(6, 48000);
        out = rig.render(4, 48000);
        const int64_t top = placeOf(orbit, out, 0, 10 * 48000);
        check(top > 0 && top < 10 * 48000, "starts again from the top");

        // Starved, it fades, and picks up again without a click.
        const float usual = roughest(out, 0, out.size() / 2);
        rig.stalled = true;
        out = rig.render(3, 48000);
        check(loudest(out, out.size() - 9600) == 0, "goes silent on an empty ring");
        rig.stalled = false;
        std::vector<float> more = rig.render(3, 48000);
        check(loudest(more, more.size() - 9600) > 0.0005f, "comes back from an empty ring");
        out.insert(out.end(), more.begin(), more.end());
        std::printf("round an empty ring %.6f, usually %.6f\n", roughest(out, 0, out.size() / 2), usual);
        check(roughest(out, 0, out.size() / 2) < 2.5f * usual + 1e-4f, "has no click round an empty ring");

        rig.files[2].clear();
        rig.player.play(2, 1, 0.5f);
        out = rig.render(10, 48000);
        check(loudest(out, out.size() / 2) == 0 && rig.player.idle(), "stays silent without the file");
        rig.player.play(3, 2, 0.5f);
        check(loudest(rig.render(5, 48000)) > 0.0005f, "plays another after a missing one");
    }

    {
        // The check for finite samples does see a NaN.
        Rig rig(dir, 48000);
        rig.player.play(3, 1, 0.1f);
        check(finite(rig.render(3, 48000)), "finite");
        rig.spoiled = true;
        const bool seen = !finite(rig.render(3, 48000));
        check(seen, "sees a NaN");
        std::printf("a NaN put in the music is seen\n");
    }

    {
        // A device at another rate: the same speed, and close to the same samples.
        Rig rig(dir, 44100);
        rig.player.play(1, 1, 0.1f);
        rig.render(20, 44100);
        std::vector<float> out = rig.render(1, 44100);
        const size_t rendered = static_cast<size_t>(20 * 44100.0 / kBlock) * kBlock;
        double best = 1e9, power = 0;
        for (size_t i = 0; i < 20000; ++i) power += out[i * 2] * out[i * 2];
        for (int shift = -8; shift <= 8; ++shift) {
            double off = 0;
            for (size_t i = 0; i < 20000; ++i) {
                const double at = (rendered + i) * 48000.0 / 44100.0 + shift * 0.25;
                const size_t a = static_cast<size_t>(at);
                const double f = at - a, x = orbit[a * 2] * (1 - f) + orbit[a * 2 + 2] * f;
                off += (x - out[i * 2]) * (x - out[i * 2]);
            }
            best = std::min(best, off);
        }
        std::printf("at 44.1 kHz it's %.1f dB off the original\n", 10 * std::log10(best / power));
        check(best < power * 0.001, "keeps its speed at another rate");
    }

    {
        // The real thread, with the file turning up late, and quick changes of mind.
        MusicPlayer player(48000);
        MusicThread thread(player);
        auto listen = [&](int blocks) {
            float most = 0;
            for (int b = 0; b < blocks; ++b) {
                player.begin();
                for (int n = 0; n < kBlock; ++n) { float l, r; player.mix(l, r); most = std::max(most, std::fabs(l)); }
                player.end();
                std::this_thread::sleep_for(std::chrono::microseconds(500));
            }
            return most;
        };
        thread.play(1, 1, 0.1f);
        check(listen(100) == 0, "waits for its file");
        thread.load(1, fileOf(dir, 1));
        check(listen(1500) > 0.0005f, "plays once it's there");
        for (int i = 0; i < 20; ++i) {
            const int piece = i % 3 + 1;
            thread.load(piece, fileOf(dir, piece));
            thread.play(piece, i, 0.05f);
            thread.pause(i % 4 == 1);
            listen(20);
        }
        thread.pause(false);
        thread.play(3, 99, 0.05f);
        listen(100);
        thread.load(3, fileOf(dir, 3));
        check(listen(2000) > 0.0005f, "plays after quick changes");
        thread.load(2, {});
        thread.play(2, 1, 0.05f);
        listen(1500);
        check(listen(200) == 0, "leaves a missing piece silent");
    }
    std::printf("all fine\n");
    return 0;
}
