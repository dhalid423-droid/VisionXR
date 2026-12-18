cmake_minimum_required(VERSION 3.22.1)
project(skv_cv_jni CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# This file lives at apps/android-kotlin/app/src/main/cpp/.
# The shared C++ core lives at <repo-root>/native/cv-cpp/.
get_filename_component(SKV_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../../../../../../" ABSOLUTE)
set(SKV_CV_DIR "${SKV_ROOT}/native/cv-cpp")

add_library(skv_cv SHARED
    "${SKV_CV_DIR}/src/skv_cv.cpp"
    "${SKV_CV_DIR}/src/jni_bridge.cpp"
)
target_include_directories(skv_cv PRIVATE "${SKV_CV_DIR}/include")

find_library(LOG_LIB log)
target_link_libraries(skv_cv ${LOG_LIB})
