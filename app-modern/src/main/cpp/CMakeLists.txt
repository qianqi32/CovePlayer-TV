cmake_minimum_required(VERSION 3.22)
project(cove LANGUAGES C CXX)
foreach(dir MDK_ROOT MPV_ROOT MPV_INCLUDE)
    file(TO_CMAKE_PATH "${${dir}}" ${dir})
endforeach()
set(archive "${MPV_ROOT}/default-${ANDROID_ABI}.jar")
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${archive}")
file(ARCHIVE_EXTRACT INPUT "${archive}" DESTINATION "${CMAKE_CURRENT_BINARY_DIR}")
add_library(mpv SHARED IMPORTED)
set_target_properties(mpv PROPERTIES IMPORTED_LOCATION "${CMAKE_CURRENT_BINARY_DIR}/lib/${ANDROID_ABI}/libmpv.so")
add_library(mdk SHARED IMPORTED)
set_target_properties(mdk PROPERTIES IMPORTED_LOCATION "${MDK_ROOT}/lib/${ANDROID_ABI}/libmdk.so")
add_library(cove SHARED kernels.cpp)
target_compile_features(cove PRIVATE cxx_std_17)
target_include_directories(cove PRIVATE "${MDK_ROOT}/include" "${MPV_INCLUDE}")
target_link_libraries(cove PRIVATE mdk mpv)

set(UDFREAD_VERSION_MAJOR 1)
set(UDFREAD_VERSION_MINOR 2)
set(UDFREAD_VERSION_MICRO 0)
configure_file(libudfread/udfread-version.h.in udfread-version.h @ONLY)
add_library(udfread SHARED
    libudfread/default_blockinput.c
    libudfread/ecma167.c
    libudfread/udfread.c
    libudfread/udfread-version.c)
target_include_directories(udfread PUBLIC libudfread PRIVATE "${CMAKE_CURRENT_BINARY_DIR}")
target_compile_definitions(udfread PRIVATE UDFREAD_API_EXPORT HAVE_PTHREAD_H=1
    HAVE_UDFREAD_VERSION_H=1 HAVE_UNISTD_H=1 HAVE_FCNTL_H=1)
set_target_properties(udfread PROPERTIES C_VISIBILITY_PRESET hidden)
add_library(coveiso SHARED iso.cpp)
target_compile_features(coveiso PRIVATE cxx_std_17)
target_link_libraries(coveiso PRIVATE udfread)
