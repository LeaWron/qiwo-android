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

# shared rime data; installed with COMPONENT config so that the app's
# fcitxComponent includeLibs mechanism picks it up
install(FILES
        "${RIME_PLUGIN_SRC}/default.yaml"
        "${RIME_PLUGIN_SRC}/rime-essay/essay.txt"
        "${RIME_PLUGIN_SRC}/rime-prelude/key_bindings.yaml"
        "${RIME_PLUGIN_SRC}/rime-prelude/punctuation.yaml"
        "${RIME_PLUGIN_SRC}/rime-prelude/symbols.yaml"
        "${RIME_PLUGIN_SRC}/rime-luna-pinyin/luna_pinyin_fluency.schema.yaml"
        "${RIME_PLUGIN_SRC}/rime-luna-pinyin/luna_pinyin_simp.schema.yaml"
        "${RIME_PLUGIN_SRC}/rime-luna-pinyin/luna_pinyin_tw.schema.yaml"
        "${RIME_PLUGIN_SRC}/rime-luna-pinyin/luna_pinyin.dict.yaml"
        "${RIME_PLUGIN_SRC}/rime-luna-pinyin/luna_pinyin.schema.yaml"
        "${RIME_PLUGIN_SRC}/rime-luna-pinyin/luna_quanpin.schema.yaml"
        "${RIME_PLUGIN_SRC}/rime-luna-pinyin/pinyin.yaml"
        "${RIME_PLUGIN_SRC}/rime-stroke/stroke.dict.yaml"
        "${RIME_PLUGIN_SRC}/rime-stroke/stroke.schema.yaml"
        DESTINATION "${FCITX_INSTALL_DATADIR}/rime-data"
        COMPONENT config
        )
