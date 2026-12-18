cmake_minimum_required(VERSION 3.22.1)
project(visionxr_cv_jni CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# This file lives at apps/android-kotlin/app/src/main/cpp/.
# The shared C++ core lives at <repo-root>/native/cv-cpp/.
get_filename_component(VISIONXR_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../../../../../../" ABSOLUTE)
set(VISIONXR_CV_DIR "${VISIONXR_ROOT}/native/cv-cpp")

add_library(visionxr_cv SHARED
    "${VISIONXR_CV_DIR}/src/visionxr_cv.cpp"
    "${VISIONXR_CV_DIR}/src/jni_bridge.cpp"
)
target_include_directories(visionxr_cv PRIVATE "${VISIONXR_CV_DIR}/include")

find_library(LOG_LIB log)
target_link_libraries(visionxr_cv ${LOG_LIB})
