cmake_minimum_required(VERSION 3.22.1)
project(arona_llama)

# Keep the host account and checkout paths out of __FILE__ and diagnostics
# embedded in the Android libraries, including FetchContent dependencies.
if(ANDROID AND CMAKE_CXX_COMPILER_ID MATCHES "Clang")
    add_compile_options("-ffile-prefix-map=${CMAKE_BINARY_DIR}=build"
                        "-ffile-prefix-map=${CMAKE_CURRENT_SOURCE_DIR}=src"
                        "-ffile-prefix-map=${ANDROID_NDK}=ndk")
endif()

# llama.cpp b6214 — локальный tarball в third_party (без git-клона при сборке).
include(FetchContent)

set(LLAMA_TARBALL "${CMAKE_CURRENT_SOURCE_DIR}/third_party/llama-b6214.tar.gz")
if(NOT EXISTS "${LLAMA_TARBALL}")
    message(FATAL_ERROR "llama.cpp tarball not found: ${LLAMA_TARBALL} (ожидается third_party/llama-b6214.tar.gz)")
endif()

FetchContent_Declare(
    llama_cpp
    URL "${LLAMA_TARBALL}"
    URL_HASH SHA256=a52836f66e6a64eeaaa1f6694e44cc469c0927bef628192a767a1c241be511f4
)

# Опции сборки llama.cpp: только движок, без примеров/сервера/тестов.
set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_COMMON OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
# Vulkan (Adreno 830 / Snapdragon 8 Elite): заголовки и либа — в NDK sysroot,
# шейдеры компилируются glslc из ${ANDROID_NDK}/shader-tools.
# Локально на Windows без хостового компилятора генератор шейдеров не собрать —
# там собираем CPU (Gradle property arona.vulkan=false -> -DARONA_VULKAN=OFF);
# в GitHub Actions (ubuntu, есть gcc) Vulkan включён полностью.
option(ARONA_VULKAN "Enable ggml-vulkan backend" ON)
set(GGML_VULKAN ${ARONA_VULKAN} CACHE BOOL "" FORCE)
set(GGML_VULKAN_RUN_TESTS OFF CACHE BOOL "" FORCE)
# Вложенный vulkan-shaders-gen (ExternalProject) ищет Ninja в PATH хоста —
# даём ему явный -G Ninja и CMAKE_MAKE_PROGRAM через CMAKE_ARGS ниже.
find_program(_ARONA_NINJA NAMES ninja PATHS "$ENV{ANDROID_SDK_ROOT}/cmake/3.22.1/bin" "$ENV{ANDROID_HOME}/cmake/3.22.1/bin" "$ENV{ANDROID_SDK}/cmake/3.22.1/bin")
if(NOT _ARONA_NINJA)
    set(_ARONA_NINJA "${CMAKE_MAKE_PROGRAM}")
endif()
message(STATUS "Arona Ninja: ${_ARONA_NINJA}")
# Прокидываем генератор во вложенный vulkan-shaders-gen: ggml собирает
# VULKAN_SHADER_GEN_CMAKE_ARGS сейчас; подмешиваем свои -G/-DCMAKE_MAKE_PROGRAM.
set(VULKAN_SHADER_GEN_CMAKE_ARGS
    -G Ninja
    -DCMAKE_MAKE_PROGRAM=${_ARONA_NINJA}
    CACHE STRING "" FORCE)
# Хостовый генератор шейдеров: свой toolchain (NDK clang + --target Windows),
# иначе ggml берёт NDK clang без target и линкер не находит Windows-библиотеки.
set(GGML_VULKAN_SHADERS_GEN_TOOLCHAIN
    "${CMAKE_CURRENT_SOURCE_DIR}/cmake/host-toolchain-windows.cmake"
    CACHE FILEPATH "" FORCE)
set(Vulkan_GLSLC_EXECUTABLE "${ANDROID_NDK}/shader-tools/${CMAKE_HOST_SYSTEM_NAME}/glslc${CMAKE_EXECUTABLE_SUFFIX}" CACHE FILEPATH "" FORCE)
if(NOT EXISTS "${Vulkan_GLSLC_EXECUTABLE}")
    # Фолбэк: ищем glslc в shader-tools рекурсивно
    file(GLOB_RECURSE _GLSLC "${ANDROID_NDK}/shader-tools/*glslc*")
    if(_GLSLC)
        list(GET _GLSLC 0 Vulkan_GLSLC_EXECUTABLE)
        set(Vulkan_GLSLC_EXECUTABLE "${_GLSLC}" CACHE FILEPATH "" FORCE)
    endif()
endif()
message(STATUS "Vulkan GLSLC: ${Vulkan_GLSLC_EXECUTABLE}")

FetchContent_MakeAvailable(llama_cpp)

# Release + максимальная скорость, 16 КБ страницы Android 15.
set(CMAKE_BUILD_TYPE Release CACHE STRING "" FORCE)
if(ANDROID_ABI STREQUAL "arm64-v8a")
    add_compile_options(-march=armv8.2-a+fp16+dotprod+i8mm)
endif()
set(CMAKE_SHARED_LINKER_FLAGS "${CMAKE_SHARED_LINKER_FLAGS} -Wl,-z,max-page-size=16384")

add_library(arona_llama SHARED llama_jni.cpp)
target_link_libraries(arona_llama PRIVATE llama log)
target_compile_options(arona_llama PRIVATE -O3 -DNDEBUG -fvisibility=hidden)
if(TARGET ggml-vulkan AND DEFINED ENV{VULKAN_HEADERS})
    file(TO_CMAKE_PATH "$ENV{VULKAN_HEADERS}" VK_HEADERS)
    target_include_directories(ggml-vulkan BEFORE PRIVATE "${VK_HEADERS}")
endif()
# b6214 otherwise ignores shader compilation exceptions and binds a null pipeline.
if(TARGET ggml-vulkan)
    set(VK_SOURCE "${llama_cpp_SOURCE_DIR}/ggml/src/ggml-vulkan/ggml-vulkan.cpp")
    file(READ "${VK_SOURCE}" VK_TEXT)
    if(VK_TEXT MATCHES "c[.]wait[(][)]")
        string(REPLACE "c.wait();" "c.get();" VK_TEXT "${VK_TEXT}")
        string(REPLACE "throw e;\n    }\n    pipeline->compiled" "throw std::runtime_error(std::string(\"Vulkan pipeline: \") + pipeline->name);\n    }\n    pipeline->compiled" VK_TEXT "${VK_TEXT}")
        file(WRITE "${VK_SOURCE}" "${VK_TEXT}")
    endif()
endif()
# Adreno: avoid subgroup reductions and the pipeline robustness override.
if(TARGET ggml-vulkan)
    file(READ "${VK_SOURCE}" VK_ORIG)
    set(VK_TEXT "${VK_ORIG}")
    string(REPLACE "device->pipeline_robustness = pl_robustness_features.pipelineRobustness;" "device->pipeline_robustness = false;" VK_TEXT "${VK_TEXT}")
    string(REPLACE "const bool s = device->subgroup_add && device->architecture != vk_device_architecture::AMD_GCN;" "const bool s = false;" VK_TEXT "${VK_TEXT}")
    string(REPLACE "uint32_t rm_kq = 2;" "uint32_t rm_kq = 1;" VK_TEXT "${VK_TEXT}")
    string(REPLACE "std::string(\"Vulkan pipeline: \") + pipeline->name" "std::string(\"VK: \") + pipeline->name + e.what()" VK_TEXT "${VK_TEXT}")
    if(NOT VK_ORIG STREQUAL VK_TEXT)
        file(WRITE "${VK_SOURCE}" "${VK_TEXT}")
    endif()
endif()
# Compile fixed-size Q4_K/Q6_K single-token kernels. Qualcomm rejects the
# specialization-dependent local arrays in the upstream shaders. Multi-token
# prefill uses the regular matrix kernel. Leave MUL_MAT_ID shaders untouched.
if(TARGET ggml-vulkan)
    file(READ "${VK_SOURCE}" VK_ORIG)
    set(VK_SUFFIX "|| src0->type == GGML_TYPE_BF16")
    set(VK_CALL ")) {\n        ggml_vk_mul_mat_vec_q_f16")
    set(VK_SINGLE " || (dst->ne[1] == 1 && (src0->type == GGML_TYPE_Q4_K || src0->type == GGML_TYPE_Q6_K))")
    string(REPLACE "${VK_SUFFIX} || ggml_is_quantized(src0->type)${VK_CALL}" "${VK_SUFFIX}${VK_CALL}" VK_TEXT "${VK_ORIG}")
    string(REPLACE "${VK_SUFFIX}${VK_CALL}" "${VK_SUFFIX}${VK_SINGLE}${VK_CALL}" VK_TEXT "${VK_TEXT}")
    string(FIND "${VK_TEXT}" "${VK_SUFFIX}${VK_SINGLE}${VK_CALL}" VK_MATCH)
    if(VK_MATCH EQUAL -1)
        message(FATAL_ERROR "Unexpected Vulkan matrix dispatch in llama.cpp")
    endif()
    if(NOT VK_ORIG STREQUAL VK_TEXT)
        file(WRITE "${VK_SOURCE}" "${VK_TEXT}")
    endif()
    get_filename_component(VK_DIR "${VK_SOURCE}" DIRECTORY)
    set(SHADERS "${VK_DIR}/vulkan-shaders")
    set(ARONA_COMP "${CMAKE_CURRENT_SOURCE_DIR}/adreno.comp")
    set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${ARONA_COMP}")
    file(READ "${ARONA_COMP}" CUSTOM_SHADER)
    foreach(KERNEL q4_k q6_k)
        set(PATH_COMP "${SHADERS}/mul_mat_vec_${KERNEL}.comp")
        if(NOT EXISTS "${PATH_COMP}.orig")
            configure_file("${PATH_COMP}" "${PATH_COMP}.orig" COPYONLY)
        endif()
        file(READ "${PATH_COMP}.orig" ORIGINAL)
        string(REPLACE "#version 450" "" ORIGINAL "${ORIGINAL}")
        set(UPDATED "#version 450\n#ifdef MUL_MAT_ID\n${ORIGINAL}\n#else\n${CUSTOM_SHADER}\n#endif\n")
        file(READ "${PATH_COMP}" CURRENT)
        if(NOT UPDATED STREQUAL CURRENT)
            file(WRITE "${PATH_COMP}" "${UPDATED}")
        endif()
    endforeach()
endif()
# ARONA_DOT_KERNEL: use subgroup arithmetic only for our fixed kernels.
if(TARGET ggml-vulkan)
    file(READ "${VK_SOURCE}" VK_ORIG)
    set(VK_TEXT "${VK_ORIG}")
    foreach(KERNEL q4_k q6_k)
        foreach(DTYPE f32 f16)
            foreach(PROP len data)
                set(ARRAY "arr_dmmv_${KERNEL}_${DTYPE}_f32_${PROP}")
                string(REPLACE "${ARRAY}[s]" "${ARRAY}[device->subgroup_add]" VK_TEXT "${VK_TEXT}")
            endforeach()
        endforeach()
    endforeach()
    if(NOT VK_ORIG STREQUAL VK_TEXT)
        file(WRITE "${VK_SOURCE}" "${VK_TEXT}")
    endif()
endif()
