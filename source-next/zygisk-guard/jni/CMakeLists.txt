cmake_minimum_required(VERSION 3.22.1)
project(databackup_zygisk_guard LANGUAGES CXX)

if(PROJECT_IS_TOP_LEVEL)
    add_library(guard SHARED)
    target_link_options(guard PRIVATE -Wl,-z,max-page-size=16384 -Wl,--exclude-libs,ALL -Wl,--gc-sections -Wl,-z,now -Wl,--no-undefined -s)
    set_target_properties(guard PROPERTIES PREFIX "" OUTPUT_NAME "${ANDROID_ABI}")
    add_executable(companion_test EXCLUDE_FROM_ALL)
else()
    # Use object libraries to index the sources without building the guard or its test with the app.
    add_library(guard OBJECT)
    add_library(companion_test OBJECT)
endif()

target_sources(guard PRIVATE module.cpp companion.cpp)
target_compile_features(guard PRIVATE cxx_std_17)
target_include_directories(guard PRIVATE ../../native/src/main/jni/nativelib)
target_compile_options(guard PRIVATE -Wall -Wextra -Werror -fno-exceptions -fno-rtti -fvisibility=hidden -fvisibility-inlines-hidden)

target_sources(companion_test PRIVATE ../tests/companion_test.cpp)
target_compile_features(companion_test PRIVATE cxx_std_17)
target_include_directories(companion_test PRIVATE . ../../native/src/main/jni/nativelib)
target_compile_options(companion_test PRIVATE -Wall -Wextra -Werror -UNDEBUG)
