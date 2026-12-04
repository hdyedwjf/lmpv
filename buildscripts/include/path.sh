#!/bin/bash

DIR="$( cd "$( dirname "${BASH_SOURCE[0]}" )/.." && pwd )"

os=linux
[[ "$OSTYPE" == "darwin"* ]] && os=mac
export os

if [ "$os" == "mac" ]; then
	[ -z "$cores" ] && cores=$(sysctl -n hw.ncpu)
	# various things rely on GNU behaviour
	export INSTALL=`which ginstall`
	export SED=gsed
else
	[ -z "$cores" ] && cores=$(grep -c ^processor /proc/cpuinfo)
fi
cores=${cores:-4}

unset ANDROID_SDK_ROOT
export ANDROID_HOME="$DIR/sdk/android-sdk-$os"
# for all other NDK/compiler-related variables see buildall.sh

# Android ships libvulkan.so but no pkg-config file. Meson components (libplacebo,
# mpv) use pkg-config to detect it, so provide a minimal description in our prefix.
write_vulkan_pc () {
	mkdir -p "$prefix_dir/lib/pkgconfig"
	cat >"$prefix_dir/lib/pkgconfig/vulkan.pc" <<"END"
Name: Vulkan
Description: Android Vulkan loader
Version: 1.4.335
Libs: -lvulkan
Cflags:
END
}
