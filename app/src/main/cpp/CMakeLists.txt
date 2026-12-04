cmake_minimum_required(VERSION 3.10.2)
project(camrec_shm C)

set(CMAKE_C_STANDARD 99)

add_library(camrec_shm SHARED ion_mapper.c)
