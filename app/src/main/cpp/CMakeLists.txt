cmake_minimum_required(VERSION 3.13)
project(boxtordp LANGUAGES C)

# FreeRDP/WinPR/OpenSSL are prebuilt by native/build-native.sh into NATIVE_PREFIX
if(NOT NATIVE_PREFIX)
  message(FATAL_ERROR "pass -DNATIVE_PREFIX=<native/prefix/abi>")
endif()

add_library(boxtordp SHARED boxtordp.c)
target_compile_options(boxtordp PRIVATE -Wall -Wextra -Wno-unused-parameter)
target_include_directories(boxtordp PRIVATE
  ${NATIVE_PREFIX}/include/freerdp3
  ${NATIVE_PREFIX}/include/winpr3
  ${NATIVE_PREFIX}/include)
target_link_libraries(boxtordp PRIVATE
  ${NATIVE_PREFIX}/lib/libfreerdp-client3.so
  ${NATIVE_PREFIX}/lib/libfreerdp3.so
  ${NATIVE_PREFIX}/lib/libwinpr3.so
  android log)
