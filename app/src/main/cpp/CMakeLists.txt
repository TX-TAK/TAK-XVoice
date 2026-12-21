cmake_minimum_required(VERSION 3.22.1)
project(xvusbaudio C)

add_library(xvusbaudio SHARED usbaudio.c)
target_link_libraries(xvusbaudio log)
# 16 KB page alignment (Google Play requirement for native libs at targetSdk 35+).
target_link_options(xvusbaudio PRIVATE "-Wl,-z,max-page-size=16384")

# SBC codec for the Bluetooth handheld radio bridge: Google's libsbc (Apache-2.0), vendored unmodified.
add_library(xvsbc SHARED
    xvsbc.c
    third_party/libsbc/src/sbc.c
    third_party/libsbc/src/bits.c)
target_include_directories(xvsbc PRIVATE third_party/libsbc/include third_party/libsbc/src)
target_compile_options(xvsbc PRIVATE -O2)
target_link_options(xvsbc PRIVATE "-Wl,-z,max-page-size=16384")
