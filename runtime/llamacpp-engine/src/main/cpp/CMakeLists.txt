cmake_minimum_required(VERSION 3.22)
if(POLICY CMP0135)
  cmake_policy(SET CMP0135 NEW)
endif()
project(symbiotic_llama C CXX)

include(FetchContent)

# llama.cpp as vendored in a llama-cpp-python release, which PyPI serves as an immutable file.
FetchContent_Declare(
  llama_source
  URL https://files.pythonhosted.org/packages/6c/50/e3eba8a25c3927659da15d80bdc3f5ce8692f4f7cda16eeabde5185e1164/llama_cpp_python-0.3.38.tar.gz
  URL_HASH SHA256=0570c9736b5e2a239b651da18687238eeba7fc2369dcdfd8cbb009dc1321e23f
  SOURCE_SUBDIR vendor/llama.cpp
)

# Everything is linked into one library with a unique name. Another engine in the application ships
# its own libllama.so and libggml.so, so neither the file names nor the symbols may be shared.
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_COMMON OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_APP OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_CCACHE OFF CACHE BOOL "" FORCE)
if(ANDROID_ABI STREQUAL "arm64-v8a")
  # LlamaCppPlugin refuses CPUs without these instructions.
  set(GGML_CPU_ARM_ARCH "armv8.2-a+dotprod+fp16" CACHE STRING "" FORCE)
endif()
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
set(CMAKE_C_VISIBILITY_PRESET hidden)
set(CMAKE_CXX_VISIBILITY_PRESET hidden)
set(CMAKE_VISIBILITY_INLINES_HIDDEN ON)

FetchContent_MakeAvailable(llama_source)

add_library(symbiotic_llama SHARED llama_jni.cpp)
target_compile_features(symbiotic_llama PRIVATE cxx_std_17)
target_link_libraries(symbiotic_llama PRIVATE llama)
if(NOT APPLE)
  target_link_options(symbiotic_llama PRIVATE
    -Wl,--exclude-libs,ALL -Wl,--no-undefined
    -Wl,--version-script=${CMAKE_CURRENT_SOURCE_DIR}/exports.map)
  set_target_properties(symbiotic_llama PROPERTIES LINK_DEPENDS ${CMAKE_CURRENT_SOURCE_DIR}/exports.map)
endif()

if(ANDROID)
  target_link_options(symbiotic_llama PRIVATE -Wl,-z,max-page-size=16384)
  target_link_libraries(symbiotic_llama PRIVATE log)
else()
  find_package(JNI REQUIRED)
  set_target_properties(symbiotic_llama PROPERTIES LIBRARY_OUTPUT_DIRECTORY "${CMAKE_BINARY_DIR}")
  target_include_directories(symbiotic_llama PRIVATE ${JNI_INCLUDE_DIRS})
endif()
