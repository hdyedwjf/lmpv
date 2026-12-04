LOCAL_PATH:= $(call my-dir)

ifeq ($(TARGET_ARCH_ABI),armeabi-v7a)
PREFIX = $(PREFIX32)
endif
ifeq ($(TARGET_ARCH_ABI),arm64-v8a)
PREFIX = $(PREFIX64)
endif
ifeq ($(TARGET_ARCH_ABI),x86_64)
PREFIX = $(PREFIX_X64)
endif
ifeq ($(TARGET_ARCH_ABI),x86)
PREFIX = $(PREFIX_X86)
endif

include $(CLEAR_VARS)
LOCAL_MODULE := libswresample
LOCAL_SRC_FILES := $(PREFIX)/lib/$(LOCAL_MODULE).so
include $(PREBUILT_SHARED_LIBRARY)

include $(CLEAR_VARS)
LOCAL_MODULE := libpostproc
LOCAL_SRC_FILES := $(PREFIX)/lib/$(LOCAL_MODULE).so
# only include if library file exists
ifneq (,$(wildcard $(LOCAL_SRC_FILES)))
include $(PREBUILT_SHARED_LIBRARY)
endif

include $(CLEAR_VARS)
LOCAL_MODULE := libavutil
LOCAL_SRC_FILES := $(PREFIX)/lib/$(LOCAL_MODULE).so
include $(PREBUILT_SHARED_LIBRARY)

include $(CLEAR_VARS)
LOCAL_MODULE := libavcodec
LOCAL_SRC_FILES := $(PREFIX)/lib/$(LOCAL_MODULE).so
include $(PREBUILT_SHARED_LIBRARY)

include $(CLEAR_VARS)
LOCAL_MODULE := libavformat
LOCAL_SRC_FILES := $(PREFIX)/lib/$(LOCAL_MODULE).so
include $(PREBUILT_SHARED_LIBRARY)

include $(CLEAR_VARS)
LOCAL_MODULE := libswscale
LOCAL_SRC_FILES := $(PREFIX)/lib/$(LOCAL_MODULE).so
include $(PREBUILT_SHARED_LIBRARY)

include $(CLEAR_VARS)
LOCAL_MODULE := libavfilter
LOCAL_SRC_FILES := $(PREFIX)/lib/$(LOCAL_MODULE).so
include $(PREBUILT_SHARED_LIBRARY)

include $(CLEAR_VARS)
LOCAL_MODULE := libavdevice
LOCAL_SRC_FILES := $(PREFIX)/lib/$(LOCAL_MODULE).so
LOCAL_EXPORT_C_INCLUDES := $(PREFIX)/include
include $(PREBUILT_SHARED_LIBRARY)

include $(CLEAR_VARS)
LOCAL_MODULE := libmpv
LOCAL_SRC_FILES := $(PREFIX)/lib/libmpv.so
LOCAL_EXPORT_C_INCLUDES := $(PREFIX)/include
include $(PREBUILT_SHARED_LIBRARY)

# libadrenotools is only usable on 64-bit ARM (Turnip). Other ABIs keep the
# stock Vulkan loader and simply report that custom drivers are unsupported.
ADRENOTOOLS_DIR := $(LOCAL_PATH)/../cpp/libadrenotools
ADRENOTOOLS_SRC := ../cpp/libadrenotools

ifeq ($(TARGET_ARCH_ABI),arm64-v8a)

include $(CLEAR_VARS)
LOCAL_MODULE := linkernsbypass
LOCAL_SRC_FILES := \
	$(ADRENOTOOLS_SRC)/lib/linkernsbypass/android_linker_ns.cpp \
	$(ADRENOTOOLS_SRC)/lib/linkernsbypass/elf_soname_patcher.cpp
LOCAL_C_INCLUDES := $(ADRENOTOOLS_DIR)/lib/linkernsbypass
LOCAL_CPPFLAGS := -std=c++17 -Wall -Wextra
include $(BUILD_STATIC_LIBRARY)

include $(CLEAR_VARS)
LOCAL_MODULE := adrenotools
LOCAL_SRC_FILES := \
	$(ADRENOTOOLS_SRC)/src/driver.cpp \
	$(ADRENOTOOLS_SRC)/src/bcenabler.cpp
LOCAL_C_INCLUDES := \
	$(ADRENOTOOLS_DIR)/include \
	$(ADRENOTOOLS_DIR)/src \
	$(ADRENOTOOLS_DIR)/lib/linkernsbypass \
	$(ADRENOTOOLS_DIR)
LOCAL_CPPFLAGS := -std=c++17 -Wall -Wextra
LOCAL_STATIC_LIBRARIES := linkernsbypass
include $(BUILD_STATIC_LIBRARY)

# Loaded at runtime by libadrenotools from the app's native library directory.
include $(CLEAR_VARS)
LOCAL_MODULE := hook_impl
LOCAL_SRC_FILES := $(ADRENOTOOLS_SRC)/src/hook/hook_impl.cpp
LOCAL_C_INCLUDES := \
	$(ADRENOTOOLS_DIR)/include \
	$(ADRENOTOOLS_DIR)/src \
	$(ADRENOTOOLS_DIR)/src/hook \
	$(ADRENOTOOLS_DIR)/lib/linkernsbypass
LOCAL_CPPFLAGS := -std=c++17 -Wall -Wextra -fvisibility=hidden
LOCAL_STATIC_LIBRARIES := linkernsbypass
LOCAL_LDLIBS := -landroid -ldl -llog
include $(BUILD_SHARED_LIBRARY)

include $(CLEAR_VARS)
LOCAL_MODULE := main_hook
LOCAL_SRC_FILES := $(ADRENOTOOLS_SRC)/src/hook/main_hook.c
LOCAL_C_INCLUDES := \
	$(ADRENOTOOLS_DIR)/include \
	$(ADRENOTOOLS_DIR)/src \
	$(ADRENOTOOLS_DIR)/src/hook
LOCAL_LDFLAGS := -Wl,-z,global
LOCAL_SHARED_LIBRARIES := hook_impl
LOCAL_LDLIBS := -landroid -ldl -llog
include $(BUILD_SHARED_LIBRARY)

# Loaded on demand by the app so that the linker-namespace hooks are only
# installed when a custom driver is actually configured.
include $(CLEAR_VARS)
LOCAL_MODULE := adrenotools_bridge
LOCAL_SRC_FILES := adrenotools_jni.cpp
LOCAL_CPPFLAGS := -std=c++11 -DMPV_HAS_ADRENOTOOLS=1
LOCAL_C_INCLUDES := $(ADRENOTOOLS_DIR)/include
LOCAL_STATIC_LIBRARIES := adrenotools linkernsbypass
LOCAL_SHARED_LIBRARIES := mpv
LOCAL_LDLIBS := -landroid -ldl -llog
include $(BUILD_SHARED_LIBRARY)

endif

include $(CLEAR_VARS)

LOCAL_MODULE    := libplayer
LOCAL_CFLAGS    := -Werror
LOCAL_CPPFLAGS  += -std=c++11
LOCAL_SRC_FILES := \
	main.cpp \
	render.cpp \
	log.cpp \
	jni_utils.cpp \
	property.cpp \
	event.cpp \
	thumbnail.cpp
LOCAL_LDLIBS    := -llog -latomic -ldl -landroid
LOCAL_SHARED_LIBRARIES := swscale avcodec mpv

include $(BUILD_SHARED_LIBRARY)
