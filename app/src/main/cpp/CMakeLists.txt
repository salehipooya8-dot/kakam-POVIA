cmake_minimum_required(VERSION 3.18.1)
project(povia_native C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_C_STANDARD 11)
# a Debug build of the speech engines is unusably slow, so always build optimized
set(CMAKE_BUILD_TYPE Release CACHE STRING "" FORCE)
set(CMAKE_C_FLAGS_RELEASE "-O3 -DNDEBUG")
set(CMAKE_CXX_FLAGS_RELEASE "-O3 -DNDEBUG")

# ---------------- Whisper (whisper.cpp v1.7.4 is cloned here by the workflow) ----------------
if (EXISTS ${CMAKE_CURRENT_SOURCE_DIR}/whisper.cpp/CMakeLists.txt)
    set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
    set(WHISPER_BUILD_TESTS OFF CACHE BOOL "" FORCE)
    set(WHISPER_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
    set(WHISPER_BUILD_SERVER OFF CACHE BOOL "" FORCE)
    set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
    set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
    set(GGML_LLAMAFILE OFF CACHE BOOL "" FORCE)

    add_subdirectory(whisper.cpp ${CMAKE_CURRENT_BINARY_DIR}/whisper_build)

    add_library(povia_whisper SHARED whisper_jni.cpp)
    target_include_directories(povia_whisper PRIVATE
        ${CMAKE_CURRENT_SOURCE_DIR}/whisper.cpp
        ${CMAKE_CURRENT_SOURCE_DIR}/whisper.cpp/include
        ${CMAKE_CURRENT_SOURCE_DIR}/whisper.cpp/ggml/include)
    target_link_libraries(povia_whisper PRIVATE whisper log android)
endif()

# ---------------- TinyASR (Telegram). libtinyasr.a is built by the workflow with cargo-ndk ----------------
set(TINY_LIB ${CMAKE_CURRENT_SOURCE_DIR}/tinyasr/lib/${ANDROID_ABI}/libtinyasr.a)
if (EXISTS ${TINY_LIB} AND EXISTS ${CMAKE_CURRENT_SOURCE_DIR}/tinyasr/include/tinyasr.h)
    add_library(tinyasr_static STATIC IMPORTED)
    set_target_properties(tinyasr_static PROPERTIES IMPORTED_LOCATION ${TINY_LIB})

    add_library(povia_tinyasr SHARED tinyasr_jni.cpp)
    target_include_directories(povia_tinyasr PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/tinyasr/include)
    target_link_libraries(povia_tinyasr PRIVATE tinyasr_static log dl m)
endif()
