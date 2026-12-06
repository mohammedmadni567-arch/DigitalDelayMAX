cmake_minimum_required(VERSION 3.22.1)
project("digitaldelaymax")

set(CMAKE_CXX_STANDARD 17)

find_package(oboe REQUIRED CONFIG)

add_library(native-lib SHARED native-lib.cpp)

find_library(log-lib log)

target_link_libraries(native-lib
    oboe::oboe
    ${log-lib}
)
