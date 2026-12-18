cmake_minimum_required(VERSION 3.16)
project(visionxr_cv CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Core library - shared by the CLI demo, tests and (via JNI) the Android app.
add_library(visionxr_cv src/visionxr_cv.cpp)
target_include_directories(visionxr_cv PUBLIC include)

add_executable(visionxr_cv_demo src/main.cpp)
target_link_libraries(visionxr_cv_demo PRIVATE visionxr_cv)

enable_testing()
add_executable(visionxr_cv_tests tests/cv_tests.cpp)
target_link_libraries(visionxr_cv_tests PRIVATE visionxr_cv)
add_test(NAME cv_tests COMMAND visionxr_cv_tests)

# Optional JNI bridge (Kotlin -> C++). Desktop: pass -DVISIONXR_BUILD_JNI=ON with
# a JDK installed. Android: the app module builds this same file with the NDK.
option(VISIONXR_BUILD_JNI "Build the JNI bridge used by the Kotlin app" OFF)
if(VISIONXR_BUILD_JNI)
    find_package(JNI REQUIRED)
    target_sources(visionxr_cv PRIVATE src/jni_bridge.cpp)
    target_include_directories(visionxr_cv PRIVATE ${JNI_INCLUDE_DIRS})
endif()
