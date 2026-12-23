// Checks how loud some sounds are as a phone plays them, off the device, through the game's synth.
//
//     ./gradlew :app:soundTest
//
// Exits with 1 if a check fails.
#include <algorithm>
#include <cmath>
#include <cstdio>
#include <functional>
#include <vector>

#include "../synth/synth.h"
#include "measure.h"

using namespace apogee;

namespace {

int failures = 0;

void check(bool ok, const char* what) {
    std::printf("%s  %s\n", ok ? "ok  " : "FAIL", what);
    if (!ok) ++failures;
}

/** Whatever [play] does to a synth each 10 ms, over [seconds], with the limiter off. */
std::vector<float> render(float seconds, float room, const std::function<void(Synth&, int)>& play) {
    Synth synth(kMeasureRate, 48);
    synth.limiting = false;
    synth.setRoom(room);
    constexpr int kBlock = 480;
    const int blocks = static_cast<int>(seconds * kMeasureRate) / kBlock;
    std::vector<float> out(static_cast<size_t>(blocks) * kBlock * 2);
    for (int b = 0; b < blocks; ++b) {
        play(synth, b);
        synth.render(out.data() + static_cast<size_t>(b) * kBlock * 2, kBlock);
    }
    return out;
}

std::vector<float> sea(float loud, float rough, float storm) {
    return render(150, 0.15f, [=](Synth& synth, int) {
        Scene scene;
        scene.count = 1;
        SceneEntry& e = scene.entries[0];
        e.key = 1; e.recipe = recipe::SEA;
        e.p[0] = loud; e.p[1] = rough; e.p[2] = storm;
        synth.publishScene(scene);
    });
}

std::vector<float> shot(int recipe, float kind, uint32_t seed, float room = 0.15f, int flags = 0) {
    return render(3.5f, room, [=](Synth& synth, int block) {
        if (block != 0) return;
        Event e;
        e.recipe = recipe; e.seed = seed; e.flags = flags;
        e.p[0] = kind;
        synth.pushEvent(e);
    });
}

float peak(const std::vector<float>& x, size_t from = 0) {
    float most = 0;
    for (size_t i = from; i < x.size(); ++i) most = std::max(most, std::fabs(x[i]));
    return most;
}

float smoothstep(float lo, float hi, float x) {
    float t = clampf((x - lo) / (hi - lo), 0, 1);
    return t * t * (3 - 2 * t);
}

}  // namespace

int main() {
    // A storm coming up over a rough sea.
    std::vector<double> levels;
    float most = 0;
    for (int i = 0; i <= 4; ++i) {
        auto out = sea(1, 1, i / 4.0f);
        levels.push_back(loudness(out, true));
        most = std::max(most, peak(out));
        std::printf("      storm %.2f  %.1f phone LUFS\n", i / 4.0f, levels.back());
    }
    const double rise = levels.back() - loudness(sea(1, 0.8f, 0), true);
    std::printf("      a storm is %.1f dB over a rough sea\n", rise);
    check(rise > 3 && rise < 5, "a storm is 3 to 5 dB louder than a rough sea on a phone");
    bool even = true;
    for (int i = 1; i <= 4; ++i) even = even && levels[i] - levels[i - 1] > 0.3 && levels[i] - levels[i - 1] < 1.6;
    check(even, "it rises evenly as the storm does");

    // As GameSession drives it, by the height of the waves.
    double before = -200;
    bool rising = true;
    for (float height = 0.5f; height <= 9.0f; height += 1.0f) {
        const float rough = smoothstep(0.3f, 4, height);
        const double level = loudness(sea(0.35f + 0.65f * rough, rough, smoothstep(2, 9, height)), true);
        std::printf("      waves %.1f m  %.1f phone LUFS\n", height, level);
        rising = rising && level > before - 0.1 && (before < -100 || level - before < 6);
        before = level;
    }
    check(rising, "bigger waves are never quieter, and never jump");
    check(most < 0.9f, "the storm sea doesn't reach the limiter");

    // The success sounds, dry and in the room a craft in space has.
    double last = -200;
    bool fuller = true, clean = true, quiet = true;
    for (int kind = 0; kind <= 3; ++kind) {
        auto out = shot(recipe::SUCCESS, static_cast<float>(kind), 1);
        const double level = loudness(out, true);
        std::printf("      success %d  %.1f phone LUFS\n", kind, level);
        fuller = fuller && level > last;
        last = level;
        clean = clean && peak(shot(recipe::SUCCESS, static_cast<float>(kind), 1, 0.45f)) < 0.3f;
        // The voice ends without a step.
        float step = 0;
        const size_t end = static_cast<size_t>((kind == 0 ? 1.5f : 2.0f + 0.3f * kind) * kMeasureRate) * 2;
        for (size_t i = end - 200; i < end + 200; i += 2) step = std::max(step, std::fabs(out[i + 2] - out[i]));
        quiet = quiet && step < 1e-3f && peak(out, out.size() - 4800) < 1e-3f;
    }
    check(fuller, "a landing, a feat, silver and gold are each fuller than the last");
    check(clean, "no success sound comes near clipping");
    check(quiet, "each one rings out to nothing");
    double caution = loudness(shot(recipe::CAUTION, 0, 1), true);
    check(last < caution - 4, "all are well under a warning");

    double stage = 0;
    float loudest = 0;
    for (uint32_t seed = 1; seed <= 20; ++seed) {
        auto out = shot(recipe::STAGE, 1, seed * 7919);
        stage += loudness(out, true) / 20;
        loudest = std::max(loudest, peak(out));
    }
    std::printf("      staging %.1f phone LUFS\n", stage);
    check(stage > -45 && stage < -41, "staging is heard on a phone, and still quiet");
    check(loudest < 0.5f, "staging doesn't come near clipping");
    return failures == 0 ? 0 : 1;
}
