# libsbc (vendored)

Google's SBC codec, https://github.com/google/libsbc, Apache License 2.0
(see LICENSE). Copied unmodified from upstream commit
6e505650145c9973d08a0bdd5e5f5e1914305e40 (2022-09-13): `include/sbc.h`,
`src/sbc.c`, `src/bits.c`, `src/bits.h`. The ARM assembly variant and the
command-line tools are not included.

Used by `xvsbc.c` for the Bluetooth handheld radio bridge (SBC audio over
the radio's audio channel).
