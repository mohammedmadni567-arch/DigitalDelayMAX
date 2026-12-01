cmake_minimum_required(VERSION 3.22.1)
project("ddm_audio")

find_package(oboe REQUIRED CONFIG)

add_library(ddm_audio SHARED native-lib.cpp)

target_link_libraries(ddm_audio
    oboe::oboe
    log)
    
