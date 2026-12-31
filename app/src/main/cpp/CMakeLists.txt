cmake_minimum_required(VERSION 3.22.1)
project(panoengine CXX)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_FLAGS_RELEASE "-O3 -DNDEBUG")
set(CMAKE_CXX_FLAGS_RELWITHDEBINFO "-O3 -g -DNDEBUG")

set(OpenCV_STATIC ON)
set(OpenCV_DIR ${OPENCV_ROOT}/jni)
find_package(OpenCV REQUIRED COMPONENTS core imgproc imgcodecs features2d flann calib3d stitching)

add_library(panoengine SHARED jni_bridge.cpp pano_engine.cpp matcher.cpp bundle.cpp warp.cpp gpu_warper.cpp jpeg_writer.cpp perf.cpp)
target_include_directories(panoengine PRIVATE ${OpenCV_INCLUDE_DIRS})
target_compile_options(panoengine PRIVATE -Wall -Wextra -ffunction-sections -fdata-sections -fvisibility=hidden)
# Hata iletilerindeki dosya yolları derleyen bilgisayarın klasörlerini APK'ya taşımasın
target_compile_options(panoengine PRIVATE
    "-ffile-prefix-map=${CMAKE_CURRENT_SOURCE_DIR}/=" "-ffile-prefix-map=${OPENCV_ROOT}/=opencv/")
target_link_libraries(panoengine PRIVATE ${OpenCV_LIBS} EGL GLESv3 android log dl)
target_link_options(panoengine PRIVATE -Wl,--gc-sections -Wl,--exclude-libs,ALL)
