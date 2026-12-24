cmake_minimum_required(VERSION 3.22.1)
project(codeassist_pty LANGUAGES C)

add_library(codeassist_pty SHARED pty_bridge.c)

target_compile_options(codeassist_pty PRIVATE -O2 -Wall -Wextra)

# Android 15/16 16 KB page-size alignment for all ABIs.
target_link_options(codeassist_pty PRIVATE "-Wl,-z,max-page-size=16384")

target_link_libraries(codeassist_pty log)
