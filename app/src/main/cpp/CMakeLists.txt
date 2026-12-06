cmake_minimum_required(VERSION 3.22.1)
project("quest3d_openxr")

find_package(OpenXR REQUIRED CONFIG)

add_library(
    quest3d_openxr
    SHARED
    openxr_cinema_jni.cpp
)

target_link_libraries(
    quest3d_openxr
    PRIVATE
    OpenXR::openxr_loader
    EGL
    GLESv3
    android
    log
    m
)
