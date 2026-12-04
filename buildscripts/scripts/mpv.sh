#!/bin/bash -e

. ../../include/path.sh

build=_build$ndk_suffix

if [ "$1" == "build" ]; then
	true
elif [ "$1" == "clean" ]; then
	rm -rf $build
	exit 0
else
	exit 255
fi

write_vulkan_pc

# Apply local patches. They are kept in buildscripts/patches so the source
# tree (which is re-cloned by download-deps.sh) stays reproducible.
patch_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")/../patches" && pwd)"
if [ -d "$patch_dir" ]; then
	for patch in "$patch_dir"/mpv-*.patch; do
		[ -e "$patch" ] || continue
		if git apply --check "$patch" 2>/dev/null; then
			echo "Applying $(basename "$patch")"
			git apply "$patch"
		elif git apply --reverse --check "$patch" 2>/dev/null; then
			echo "$(basename "$patch") already applied"
		else
			echo "Failed to apply $(basename "$patch")" >&2
			exit 1
		fi
	done
fi

unset CC CXX # meson wants these unset

meson setup $build --cross-file "$prefix_dir"/crossfile.txt \
	--default-library shared \
	-Diconv=disabled -D{lua,libcurl}=enabled -Dvulkan=enabled \
	-Dlibmpv=true -Dcplayer=false \
	-Dmanpage-build=disabled

ninja -C $build -j$cores
if [ -f $build/libmpv.a ]; then
	echo >&2 "Meson fucked up, forcing rebuild."
	$0 clean
	exec $0 build
fi
DESTDIR="$prefix_dir" ninja -C $build install
