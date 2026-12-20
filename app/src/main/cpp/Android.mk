LOCAL_PATH := $(call my-dir)
include $(CLEAR_VARS)
MIRAGE_DIRECT_GEN_DIR ?= $(LOCAL_PATH)/../../../build/generated/directWorkshopNative
LOCAL_MODULE := mirage_scene_decoder
LOCAL_C_INCLUDES := $(MIRAGE_DIRECT_GEN_DIR)
LOCAL_SRC_FILES := scene_decoder.cpp scene_etc2.cpp direct_workshop_native.cpp lz4/lz4.c
LOCAL_CFLAGS := -O3 -fno-strict-aliasing -fvisibility=hidden -ffunction-sections -fdata-sections \
    -fstack-protector-strong -D_FORTIFY_SOURCE=2
# Enable strict warnings on all first-party C++ sources without warning on vendored lz4/lz4.c.
LOCAL_CPPFLAGS := -Wall -Wextra -Wno-unused-parameter
LOCAL_LDFLAGS := -Wl,--gc-sections -Wl,--exclude-libs,ALL -Wl,-z,max-page-size=16384 \
    -Wl,--version-script=$(LOCAL_PATH)/mirage_scene_decoder.map
include $(BUILD_SHARED_LIBRARY)
