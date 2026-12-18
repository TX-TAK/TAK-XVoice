cmake_minimum_required(VERSION 3.22.1)
project(usbiso C)

add_library(usbiso SHARED usbiso.c)
target_link_libraries(usbiso log)
# 16 KB page alignment (Play requirement for targetSdk 35+ native libs).
target_link_options(usbiso PRIVATE "-Wl,-z,max-page-size=16384")
