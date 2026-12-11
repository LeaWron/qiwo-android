cmake_minimum_required(VERSION 3.18)

project(fcitx5-android-lib-fcitx5-rime VERSION ${VERSION_NAME})

# For reproducible build
add_link_options("LINKER:--hash-style=gnu,--build-id=none")

# prefab dependency
find_package(fcitx5 REQUIRED CONFIG)
get_target_property(FCITX5_CMAKE_MODULES fcitx5::cmake INTERFACE_INCLUDE_DIRECTORIES)
set(CMAKE_MODULE_PATH ${FCITX5_CMAKE_MODULES} ${CMAKE_MODULE_PATH})

find_package(ECM MODULE)
find_package(Fcitx5Core MODULE)
find_package(Fcitx5Module MODULE)

# Qiwo: reuse the sources and data of the upstream rime plugin so the
# submodule layout stays identical to upstream (thin-patch friendly)
set(RIME_PLUGIN_SRC "${CMAKE_CURRENT_SOURCE_DIR}/../../../../../plugin/rime/src/main/cpp")

set(Rime_VERSION "1.12.0")
set(Rime_dependencies
        log # glog links to android log
        "${PREBUILT_DIR}/glog/${ANDROID_ABI}/lib/libglog.a"
        "${PREBUILT_DIR}/leveldb/${ANDROID_ABI}/lib/libleveldb.a"
        "${PREBUILT_DIR}/lua/${ANDROID_ABI}/lib/liblua_static.a"
        "${PREBUILT_DIR}/marisa/${ANDROID_ABI}/lib/libmarisa.a"
        "${PREBUILT_DIR}/opencc/${ANDROID_ABI}/lib/libopencc.a"
        "${PREBUILT_DIR}/yaml-cpp/${ANDROID_ABI}/lib/libyaml-cpp.a"
        )

add_library(Rime_static STATIC IMPORTED)
set_target_properties(Rime_static PROPERTIES
        IMPORTED_LOCATION "${PREBUILT_DIR}/librime/${ANDROID_ABI}/lib/librime.a"
        INTERFACE_INCLUDE_DIRECTORIES "${PREBUILT_DIR}/librime/${ANDROID_ABI}/include"
        INTERFACE_LINK_LIBRARIES "${Rime_dependencies}"
        )

set(RIME_TARGET $<LINK_LIBRARY:WHOLE_ARCHIVE,Rime_static>)
set(RIME_DATA_DIR "${CMAKE_INSTALL_DATADIR}/rime-data")
find_package(Python3 REQUIRED COMPONENTS Interpreter)
get_filename_component(QIWO_ANDROID_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../../../../.." ABSOLUTE)
set(QIWO_RIME_PATCHED "${CMAKE_CURRENT_BINARY_DIR}/qiwo-rime-safe-sync")
# Changing the patch or shared native helpers must invalidate restored .cxx staging.
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS
  "${QIWO_ANDROID_ROOT}/tools/prepare-rime-sync.py"
  "${QIWO_ANDROID_ROOT}/qiwo-sync-core/native/rime_sync.h")
file(GLOB_RECURSE QIWO_RIME_UPSTREAM_INPUTS CONFIGURE_DEPENDS "${RIME_PLUGIN_SRC}/fcitx5-rime/src/*")
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS ${QIWO_RIME_UPSTREAM_INPUTS})
execute_process(COMMAND "${Python3_EXECUTABLE}" "${QIWO_ANDROID_ROOT}/tools/prepare-rime-sync.py"
  "${RIME_PLUGIN_SRC}/fcitx5-rime" "${QIWO_RIME_PATCHED}" "${QIWO_ANDROID_ROOT}/qiwo-sync-core"
  RESULT_VARIABLE QIWO_RIME_PATCH_RESULT)
if(NOT QIWO_RIME_PATCH_RESULT EQUAL 0)
  message(FATAL_ERROR "Qiwo native safe-sync source preparation failed")
endif()
add_subdirectory("${QIWO_RIME_PATCHED}" fcitx5-rime)
# Export the loopback-only transport from the existing Lua host, not a second VM.
target_sources(rime PRIVATE "${CMAKE_CURRENT_SOURCE_DIR}/qiwo-ai-transport.cpp")

# Qiwo: ship qiwo-rime-data as the shared rime data (product schema set),
# instead of the upstream plugin's luna-pinyin base data. Installed with
# COMPONENT config so that the app's fcitxComponent includeLibs mechanism
# picks it up.
#
# qiwo-rime-data is the five-platform data repo: rime-frost 的 Qiwo 修改版——
# 内置默认开关、corrector 的共享目录回退、fluid_editor，并已裁掉造词原料
# others/（~103MB）与用不上的腾讯词库。那些排除现在只在数据仓里做一次，不再
# 由每个平台的构建各写一遍。
set(FROST_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../data/qiwo-rime-data")
if(NOT EXISTS "${FROST_DIR}/rime_frost.schema.yaml")
    message(FATAL_ERROR "qiwo-rime-data submodule is missing or empty: ${FROST_DIR}")
endif()
#
# LICENSE 与 QIWO-CHANGES.md 是有意随分发的：数据是 GPL-3.0，许可证正文（§4）
# 与改动声明（§5a）必须跟着每一份分发副本走，约 50KB。README.md 不在 GPL 的
# 要求内，和 .github/、tools/ 一起排除——它们都不是运行时数据，没有这几条
# EXCLUDE 就会随 assets 打进 APK。
install(DIRECTORY "${FROST_DIR}/"
        DESTINATION "${FCITX_INSTALL_DATADIR}/rime-data"
        COMPONENT config
        PATTERN ".git*" EXCLUDE
        PATTERN ".github" EXCLUDE
        PATTERN "tools" EXCLUDE
        PATTERN "optional_dicts" EXCLUDE
        PATTERN "qiwo_grammar.wanxiang.yaml" EXCLUDE
        PATTERN "README.md" EXCLUDE
        # Qiwo: 桌面版平台层（express_editor）只给桌面打包覆盖用，移动端不装
        PATTERN "qiwo_platform.desktop.yaml" EXCLUDE
        )

# Android dlopen resolves packaged libraries in the app linker namespace. Never
# load executable code from the external Rime user directory. Keep data submodule untouched.
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${FROST_DIR}/lua/ai_fallback_bridge.lua")
file(READ "${FROST_DIR}/lua/ai_fallback_bridge.lua" QIWO_AI_BRIDGE)
string(REPLACE "root .. \"qiwo_ai_transport.\" .. ext" "\"librime.so\"" QIWO_AI_BRIDGE "${QIWO_AI_BRIDGE}")
file(WRITE "${CMAKE_CURRENT_BINARY_DIR}/ai_fallback_bridge.lua" "${QIWO_AI_BRIDGE}")
install(FILES "${CMAKE_CURRENT_BINARY_DIR}/ai_fallback_bridge.lua"
        DESTINATION "${FCITX_INSTALL_DATADIR}/rime-data/lua" COMPONENT config)
