// Spec 162 S3 (A8 Y1-1) host test for app/src/main/cpp/dovi_rpu_guard.h (run: scripts/test-dv-native.sh).
// Real RPUs (app/src/test/resources/dovi-rpu, dovi_tool test assets) must pass with libdovi's profile;
// damaged copies and the shapes that abort libdovi must be refused.
#include <cstdio>
#include <cstdlib>
#include <string>
#include <vector>

#include "../../main/cpp/dovi_rpu_guard.h"

using Bytes = std::vector<uint8_t>;
static int g_failures = 0;

#define CHECK(cond, ...)                                              \
    do {                                                              \
        if (!(cond)) {                                                \
            std::fprintf(stderr, "FAIL %s:%d: ", __FILE__, __LINE__); \
            std::fprintf(stderr, __VA_ARGS__);                        \
            std::fprintf(stderr, "\n");                               \
            ++g_failures;                                             \
        }                                                             \
    } while (0)

static Bytes read_file(const std::string& path) {
    Bytes out;
    FILE* f = std::fopen(path.c_str(), "rb");
    if (f == nullptr) return out;
    int c;
    while ((c = std::fgetc(f)) != EOF) out.push_back(static_cast<uint8_t>(c));
    std::fclose(f);
    return out;
}

// The RPUs of a file, split at 4-byte start codes (each keeps its start code, as libdovi reads it).
static std::vector<Bytes> rpus_of(const Bytes& file) {
    std::vector<size_t> starts;
    for (size_t i = 0; i + 4 <= file.size(); ++i) {
        if (file[i] == 0 && file[i + 1] == 0 && file[i + 2] == 0 && file[i + 3] == 1) starts.push_back(i);
    }
    std::vector<Bytes> out;
    for (size_t k = 0; k < starts.size(); ++k) {
        const size_t end = k + 1 < starts.size() ? starts[k + 1] : file.size();
        out.emplace_back(file.begin() + static_cast<long>(starts[k]), file.begin() + static_cast<long>(end));
    }
    return out;
}

// The payload with each 00 00 03 emulation-prevention byte removed (the raw form a caller may pass).
static Bytes unescaped(const Bytes& b) {
    Bytes out;
    for (size_t i = 0; i < b.size(); ++i) {
        if (i >= 2 && b[i] == 3 && b[i - 1] == 0 && b[i - 2] == 0) continue;
        out.push_back(b[i]);
    }
    return out;
}

static bool has_escape(const Bytes& b) {
    for (size_t i = 2; i < b.size(); ++i) {
        if (b[i] == 3 && b[i - 1] == 0 && b[i - 2] == 0) return true;
    }
    return false;
}

static int verdict(const Bytes& b, bool escaped = true, int* profile = nullptr) {
    return dovi_guard::check(b.data(), b.size(), escaped, profile);
}

int main(int argc, char** argv) {
    if (argc < 2) {
        std::fprintf(stderr, "usage: %s <dovi-rpu dir>\n", argv[0]);
        return 2;
    }
    const std::string dir = argv[1];
    struct Asset { const char* name; int profile; size_t rpus; };
    const Asset assets[] = {
        {"profile4.bin", 4, 1}, {"profile5.bin", 5, 1}, {"profile8.bin", 8, 1}, {"fel_orig.bin", 7, 1},
        {"mel_orig.bin", 7, 1}, {"mel_variable_l8_length13.bin", 7, 1}, {"cmv40_full_rpu.bin", 8, 1},
        {"p8_001_end_crc32.bin", 8, 3},
    };
    size_t checked = 0;
    for (const Asset& a : assets) {
        const Bytes file = read_file(dir + "/" + a.name);
        CHECK(!file.empty(), "%s missing", a.name);
        const std::vector<Bytes> rpus = rpus_of(file);
        CHECK(rpus.size() == a.rpus, "%s: %zu RPUs, expected %zu", a.name, rpus.size(), a.rpus);
        for (const Bytes& rpu : rpus) {
            int profile = -1;
            const int v = verdict(rpu, true, &profile);
            CHECK(v == dovi_guard::kOk && profile == a.profile, "%s: verdict %d profile %d", a.name, v, profile);
            ++checked;

            // Every asset carries 00 00 03 escapes, so the escaped path is exercised on real data;
            // the same RPU with them removed passes as raw.
            CHECK(has_escape(rpu), "%s: no 00 00 03 escape", a.name);
            CHECK(verdict(unescaped(rpu), false) == dovi_guard::kOk, "%s: raw form refused", a.name);

            // The same RPU behind the 7C 01 NAL header our MKV path hands the bridge.
            Bytes nal(rpu.begin() + 4, rpu.end());
            CHECK(verdict(nal) == dovi_guard::kOk, "%s: bare NAL refused", a.name);

            // Trailing zero padding is allowed.
            Bytes padded = rpu;
            padded.insert(padded.end(), 8, 0);
            CHECK(verdict(padded) == dovi_guard::kOk, "%s: padded copy refused", a.name);

            // Any changed payload byte fails (checksum or a shape check).
            for (size_t i = 8; i + 6 < rpu.size(); i += 7) {
                Bytes bad = rpu;
                bad[i] ^= 0x40;
                CHECK(verdict(bad) != dovi_guard::kOk, "%s: byte %zu flipped still passes", a.name, i);
            }
        }
    }

    // Shapes refused before any parse.
    const Bytes good = rpus_of(read_file(dir + "/profile8.bin")).at(0);
    Bytes zeros(64, 0);
    zeros[3] = 1;
    zeros[4] = 25;
    CHECK(verdict(zeros) != dovi_guard::kOk, "mostly-zero RPU passes");
    CHECK(verdict(Bytes(good.begin(), good.begin() + 20)) == dovi_guard::kTooShort, "short RPU not too short");
    Bytes huge = good;
    huge.resize(dovi_guard::kMaxRpuBytes + 1, 0);
    CHECK(verdict(huge) == dovi_guard::kTooLarge, "oversized RPU not too large");
    Bytes no_start = good;
    no_start[4] = 26;
    CHECK(verdict(no_start) != dovi_guard::kOk, "wrong NAL type passes");
    Bytes no_end = good;
    no_end.back() = 0x81;
    CHECK(verdict(no_end) == dovi_guard::kNoEndByte, "missing 0x80 end byte not refused");
    CHECK(verdict(Bytes(), true) == dovi_guard::kTooShort, "empty RPU not too short");
    CHECK(dovi_guard::check(nullptr, 100, true, nullptr) == dovi_guard::kTooShort, "null data not refused");

    // CRC-32/MPEG-2 check value.
    const char* nine = "123456789";
    CHECK(dovi_guard::crc32_mpeg2(reinterpret_cast<const uint8_t*>(nine), 9) == 0x0376E6E7U, "crc32 check value");

    if (g_failures != 0) {
        std::fprintf(stderr, "dovi-rpu-guard: %d failure(s)\n", g_failures);
        return 1;
    }
    std::printf("dovi-rpu-guard: %zu real RPUs pass with libdovi's profile; damaged copies refused\n", checked);
    return 0;
}
