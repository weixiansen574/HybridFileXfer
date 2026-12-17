cmake_minimum_required(VERSION 3.22.1)

project("hybridfilexfer")

add_library(native-memory SHARED native-memory.cpp)

target_link_options(native-memory PRIVATE
        "-Wl,-z,max-page-size=16384"
        "-Wl,-z,common-page-size=16384")

find_library(log-lib log)

target_link_libraries(native-memory
        android
        log)
