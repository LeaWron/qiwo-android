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
add_subdirectory("${RIME_PLUGIN_SRC}/fcitx5-rime" fcitx5-rime)

# Qiwo: ship qiwo-rime-data as the shared rime data (product schema set),
# instead of the upstream plugin's luna-pinyin base data. Installed with
# COMPONENT config so that the app's fcitxComponent includeLibs mechanism
# picks it up.
#
# qiwo-rime-data is the five-platform data repo: rime-frost with the
# dictionary-making raw materials (others/, ~103MB) and the unused tencent
# dict already removed, plus the corrector.lua shared-data-dir fallback that
# upstream is missing. The old per-platform EXCLUDE patterns for those are
# therefore gone -- the exclusion now lives in the data repo itself, once,
# instead of being re-stated in every platform's build.
set(FROST_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../data/qiwo-rime-data")
#
# LICENSE, README.md and QIWO-CHANGES.md are shipped on purpose: the data is
# GPL-3.0, so the license text (GPL-3 §4) and the statement of modifications
# (§5a) must travel with every distributed copy. They total ~50KB.
#
# .github/ 与 tools/ 是数据仓自己的 CI 与校验脚本，不是运行时数据——没有这两条
# EXCLUDE 就会随 assets 一起打进 APK。
install(DIRECTORY "${FROST_DIR}/"
        DESTINATION "${FCITX_INSTALL_DATADIR}/rime-data"
        COMPONENT config
        PATTERN ".git*" EXCLUDE
        PATTERN ".github" EXCLUDE
        PATTERN "tools" EXCLUDE
        )
