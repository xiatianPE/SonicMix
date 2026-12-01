cmake_minimum_required(VERSION 3.22.1)
project(sonicmix LANGUAGES CXX)

find_package(oboe REQUIRED CONFIG)

add_library(sonicmix SHARED AudioEngine.cpp AudioBridge.cpp)
target_compile_features(sonicmix PRIVATE cxx_std_20)
target_compile_options(sonicmix PRIVATE -O2 -Wall -Wextra)
target_link_libraries(sonicmix PRIVATE oboe::oboe android log)
