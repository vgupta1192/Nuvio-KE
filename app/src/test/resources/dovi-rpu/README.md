# dovi-rpu: real Dolby Vision RPUs for the RPU guard test

Spec 162 S3 (A8 Y1-1), 2026-11-28. The `.bin` files are test assets of quietvoid/dovi_tool
(`assets/tests/`, commit `41dae646193c12de152333ff5dbc33579cb9ef4a`, MIT, `LICENSE-dovi_tool`): RPUs
that libdovi's own tests parse, as unspec62 NALs behind a 4-byte start code. `p8_001_end_crc32.bin` holds
three RPUs back to back. `app/src/test/cpp/dovi_rpu_guard_test.cpp` (run by `scripts/test-dv-native.sh`)
checks that `app/src/main/cpp/dovi_rpu_guard.h` passes every one with libdovi's profile and refuses
damaged copies.

At porting time every RPU in that dovi_tool folder (29 files, 701 RPUs in its multi-RPU files) passed
the guard with the profile libdovi's tests assert.
