# Builds the LAME MP3 encoder (cpp/lame, LGPL, see cpp/lame/COPYING) plus our small JNI glue
# into one library, libprismlame.so. Android Studio / Gradle runs this; tools/export-test/run.sh
# builds the same files on a normal computer to test them.
# 3.10.2 is the CMake version Android's build tools use unless told otherwise.
cmake_minimum_required(VERSION 3.10.2)
project(prismlame C)

file(GLOB LAME_SOURCES ${CMAKE_CURRENT_SOURCE_DIR}/lame/*.c)
add_library(prismlame SHARED prism_lame.c ${LAME_SOURCES})
target_include_directories(prismlame PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/lame)
target_compile_definitions(prismlame PRIVATE HAVE_CONFIG_H=1)
target_compile_options(prismlame PRIVATE -O3 -w)
# Android 15 phones may use 16 KB memory pages: the library must be laid out for them.
set_target_properties(prismlame PROPERTIES LINK_FLAGS "-Wl,-z,max-page-size=16384")
target_link_libraries(prismlame m)
