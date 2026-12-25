cmake_minimum_required(VERSION 3.22)
project(archivist CXX)
# x265 is built once by native/build-x265.sh
set(X265 ${CMAKE_CURRENT_SOURCE_DIR}/../../../../native/out)
add_library(x265 STATIC IMPORTED)
set_target_properties(x265 PROPERTIES IMPORTED_LOCATION ${X265}/${ANDROID_ABI}/libx265.a)
# The same encoder built for 10-bit colour, which HDR needs.
add_library(x265_main10 STATIC IMPORTED)
set_target_properties(x265_main10 PROPERTIES IMPORTED_LOCATION ${X265}/${ANDROID_ABI}/libx265_main10.a)
add_library(archivist SHARED x265jni.cpp)
# The resize loops are far too slow unoptimised, also while testing.
target_compile_options(archivist PRIVATE -O3)
target_include_directories(archivist PRIVATE ${X265}/include)
target_link_libraries(archivist x265 x265_main10 log)
# -Bsymbolic: x265's hand-written routines refer to their own data directly.
target_link_options(archivist PRIVATE -Wl,-z,max-page-size=16384 -Wl,-Bsymbolic)
