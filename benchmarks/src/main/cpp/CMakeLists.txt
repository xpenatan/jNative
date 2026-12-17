cmake_minimum_required(VERSION 3.20)
project(jnative_benchmarks LANGUAGES C CXX)

add_subdirectory("${JNATIVE_RUNTIME_DIR}" runtime EXCLUDE_FROM_ALL)
add_executable(runtime_isolation_benchmark runtime_isolation_benchmark.cpp)
target_link_libraries(runtime_isolation_benchmark PRIVATE jnative_runtime)
