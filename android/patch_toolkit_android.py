#!/usr/bin/env python3
"""Apply the Android-only Vulkan loader hook to the external ps3recomp checkout."""
import pathlib
import sys

root = pathlib.Path(sys.argv[1])
source = root / "libs/video/rsx_vulkan_backend.c"
if not source.is_file():
    raise SystemExit(f"ERROR: toolkit Vulkan backend not found: {source}")
text = source.read_text()
if "des_android_vulkan_library" in text:
    print("Android Vulkan loader hook already present")
    raise SystemExit(0)

needle = '''static int vk_load_library(void)
{
    static const char* names[] = { "libvulkan.so.1", "libvulkan.so" };'''
if text.count(needle) != 1:
    raise SystemExit("ERROR: unsupported ps3recomp Vulkan loader source; expected one POSIX vk_load_library block")

replacement = '''#if defined(__ANDROID__)
extern void* des_android_vulkan_library(void) __attribute__((weak));
#endif
static int vk_load_library(void)
{
#if defined(__ANDROID__)
    if (des_android_vulkan_library)
        s_vk.lib = des_android_vulkan_library();
#endif
    static const char* names[] = { "libvulkan.so.1", "libvulkan.so" };'''
text = text.replace(needle, replacement, 1)
source.write_text(text)
print(f"Patched Android custom Vulkan loader hook: {source}")
