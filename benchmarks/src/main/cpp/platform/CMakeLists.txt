# Included from the generated project after jnative_app has been configured.
# The reference uses the same target SDK and Release flags, with no jNative linkage.
add_executable(reference "${CMAKE_CURRENT_LIST_DIR}/reference.cpp")
target_compile_features(reference PRIVATE cxx_std_17)
target_compile_options(reference PRIVATE -fno-fast-math -ffp-contract=off)
get_target_property(ipo jnative_app INTERPROCEDURAL_OPTIMIZATION_RELEASE)
set_target_properties(reference PROPERTIES INTERPROCEDURAL_OPTIMIZATION_RELEASE "${ipo}" MACOSX_BUNDLE FALSE)

if(EMSCRIPTEN)
    target_compile_options(reference PRIVATE -pthread -fwasm-exceptions)
    target_link_options(reference PRIVATE -pthread -fwasm-exceptions
        -sPROXY_TO_PTHREAD=1 -sEXIT_RUNTIME=1 -sALLOW_MEMORY_GROWTH=1)
else()
    find_package(Threads REQUIRED)
    target_link_libraries(reference PRIVATE Threads::Threads)
endif()

if(DEFINED BENCHMARK_BUNDLE_PREFIX)
    function(benchmark_app target suffix)
        set_target_properties(${target} PROPERTIES
            MACOSX_BUNDLE TRUE
            MACOSX_BUNDLE_GUI_IDENTIFIER "${BENCHMARK_BUNDLE_PREFIX}.${suffix}"
            MACOSX_BUNDLE_BUNDLE_VERSION "1"
            MACOSX_BUNDLE_SHORT_VERSION_STRING "1.0"
            XCODE_ATTRIBUTE_PRODUCT_BUNDLE_IDENTIFIER "${BENCHMARK_BUNDLE_PREFIX}.${suffix}"
            XCODE_ATTRIBUTE_CODE_SIGN_STYLE "Automatic")
    endfunction()
    benchmark_app(jnative_app generated)
    benchmark_app(reference reference)
endif()

file(GENERATE OUTPUT "${CMAKE_CURRENT_BINARY_DIR}/reference-$<CONFIG>.txt"
    CONTENT "$<TARGET_FILE:reference>")
