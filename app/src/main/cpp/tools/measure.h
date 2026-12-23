// How loud a rendered sound is and where its energy sits, for the gallery and the sound test.
#pragma once

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <string>
#include <vector>

#include "../synth/dsp.h"

namespace apogee {

constexpr float kMeasureRate = 48000.0f;

/** A direct-form biquad in double, for measuring. */
struct Biquad {
    double b0, b1, b2, a1, a2, z1 = 0, z2 = 0;
    double run(double x) {
        double y = b0 * x + z1;
        z1 = b1 * x - a1 * y + z2;
        z2 = b2 * x - a2 * y;
        return y;
    }
};

/**
 * How loud it sounds rather than its power: ITU-R BS.1770 K-weighting (a lift above about 1.5 kHz,
 * a cut below about 60 Hz) at 48 kHz, in LUFS.
 */
inline double loudness(const std::vector<float>& stereo, bool phone = false) {
    // A phone speaker gives little below about 350 Hz, so a fourth-order high pass there too.
    auto highPass = [](double freq) {
        double w = 2.0 * M_PI * freq / 48000.0, alpha = std::sin(w) / (2.0 * 0.7071), c = std::cos(w), a0 = 1 + alpha;
        return Biquad{(1 + c) / 2 / a0, -(1 + c) / a0, (1 + c) / 2 / a0, -2 * c / a0, (1 - alpha) / a0};
    };
    double sum = 0;
    for (int ch = 0; ch < 2; ++ch) {
        Biquad shelf{1.53512485958697, -2.69169618940638, 1.19839281085285, -1.69065929318241, 0.73248077421585};
        Biquad high{1.0, -2.0, 1.0, -1.99004745483398, 0.99007225036621};
        Biquad speaker1 = highPass(350), speaker2 = highPass(350);
        for (size_t i = ch; i < stereo.size(); i += 2) {
            double x = stereo[i];
            if (phone) x = speaker2.run(speaker1.run(x));
            double y = high.run(shelf.run(x));
            sum += y * y;
        }
    }
    return -0.691 + 10.0 * std::log10(std::max(1e-12, sum / std::max<size_t>(1, stereo.size() / 2)));
}

/** Where the energy sits: dB in each octave from 63 Hz to 8 kHz, relative to the loudest. */
inline std::string octaves(const std::vector<float>& stereo) {
    const float centres[] = {63, 125, 250, 500, 1000, 2000, 4000, 8000};
    double energy[8] = {};
    for (int b = 0; b < 8; ++b) {
        Svf f;
        f.set(centres[b], 1.41f, kMeasureRate);
        for (size_t i = 0; i < stereo.size(); i += 2) { f.process(stereo[i]); energy[b] += f.band * f.band; }
    }
    double most = *std::max_element(energy, energy + 8);
    std::string line;
    char cell[16];
    for (double e : energy) {
        std::snprintf(cell, sizeof cell, "%5.0f", 10.0 * std::log10(std::max(1e-12, e / most)));
        line += cell;
    }
    return line;
}

}  // namespace apogee
