cmake_minimum_required(VERSION 3.22.1)
project(sonicmix LANGUAGES CXX)
# Oboe is consumed exclusively from its Maven Prefab package.
find_package(oboe REQUIRED CONFIG)
add_library(sonicmix SHARED AudioEngine.cpp AudioBridge.cpp PrototypeAudioEngine.cpp PrototypeBridge.cpp PrototypeMixer.cpp PrototypeGainLimiter.cpp OboeAudioOutput.cpp AAudioOutput.cpp)
target_compile_features(sonicmix PRIVATE cxx_std_17)
target_compile_options(sonicmix PRIVATE -O2 -Wall -Wextra -Wpedantic)
target_link_libraries(sonicmix PRIVATE oboe::oboe aaudio android log)
