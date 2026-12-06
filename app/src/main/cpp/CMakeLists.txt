cmake_minimum_required(VERSION 3.22.1)
project(xvusbaudio C)

add_library(xvusbaudio SHARED usbaudio.c)
target_link_libraries(xvusbaudio log)
# 16 KB page alignment (Google Play requirement for native libs at targetSdk 35+).
target_link_options(xvusbaudio PRIVATE "-Wl,-z,max-page-size=16384")
