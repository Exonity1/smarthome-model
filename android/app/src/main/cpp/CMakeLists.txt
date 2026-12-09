cmake_minimum_required(VERSION 3.22.1)
project(smai C CXX)

set(CMAKE_C_STANDARD 11)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)  # static llama libs end up in a shared JNI lib

# llama.cpp is unusably slow without optimizations: optimize also in Debug builds
# (the later -O3 overrides the -O0 that Debug adds).
add_compile_options(-O3 -DNDEBUG)

# --- llama.cpp (vendored, see llama.cpp/VERSION.txt) ---
set(BUILD_SHARED_LIBS   OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_COMMON  OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS   OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS   OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER  OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_APP     OFF CACHE BOOL "" FORCE)
set(LLAMA_OPENSSL       OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE         OFF CACHE BOOL "" FORCE)  # baseline ARMv8-A NEON: runs on every arm64 device
set(GGML_OPENMP         OFF CACHE BOOL "" FORCE)  # ggml's own thread pool, no libomp needed
set(GGML_CPU_KLEIDIAI   OFF CACHE BOOL "" FORCE)  # would download sources at build time
set(GGML_BACKEND_DL     OFF CACHE BOOL "" FORCE)
set(GGML_CCACHE         OFF CACHE BOOL "" FORCE)
add_subdirectory(llama.cpp)

# --- JNI bridge ---
add_library(smai SHARED smai_llm.cpp)
target_link_libraries(smai PRIVATE llama ggml)
# 16-KB-Speicherseiten (Android 15+ Geraete); doppelt zur Gradle-Option, schadet nicht
target_link_options(smai PRIVATE "-Wl,-z,max-page-size=16384")
if (ANDROID)
    target_link_libraries(smai PRIVATE android log)
endif()
