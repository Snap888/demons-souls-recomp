#!/usr/bin/env python3
"""Apply Android-only AdrenoTools and persistent decoded-texture cache hooks to ps3recomp."""
import pathlib
import sys

root = pathlib.Path(sys.argv[1])

# Pass the AdrenoTools-owned loader handle to the Vulkan backend instead of reopening
# the system loader. The port prepares this handle before the RSX backend initializes.
backend = root / "libs/video/rsx_vulkan_backend.c"
if not backend.is_file():
    raise SystemExit(f"ERROR: toolkit Vulkan backend not found: {backend}")
text = backend.read_text()
if "des_android_vulkan_library" not in text:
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
    backend.write_text(text)
    print(f"Patched AdrenoTools Vulkan loader: {backend}")
else:
    print("AdrenoTools Vulkan loader hook already present")

# Persist the CPU-decoded form of static guest textures. The key uses the full
# source-content hash plus every decode parameter; animated/rewritten textures
# deliberately bypass disk cache. GPU VkImage objects are never persisted.
draw = root / "libs/video/rsx_draw_engine.c"
if not draw.is_file():
    print("Texture cache hook skipped: rsx_draw_engine.c not found")
    raise SystemExit(0)
text = draw.read_text()
if "eng_texture_disk_cache_load" not in text:
    sig = '''static u32 eng_texture_upload(u32 location, u32 offset, u32 fmt, u32 w, u32 h,
                              u32 levels, u32 pitch, int cube, u32 remap, u32 depth,
                              u32 into)
{'''
    helpers = r'''
static u64 s_texture_disk_hits, s_texture_disk_misses;

static int eng_texture_disk_cache_path(char* out, size_t cap, u64 hash, u32 fmt,
                                       u32 w, u32 h, u32 levels, u32 pitch,
                                       u32 cube, u32 face, u32 mip, u32 rgba)
{
    const char* root = getenv("PS3RECOMP_TEXTURE_CACHE");
    if (!root || !*root || !hash) return 0;
    snprintf(out, cap, "%s/%016llx_%08x_%ux%u_%u_%u_%u_%u_%u_%u.bin",
             root, (unsigned long long)hash, fmt, w, h, levels, pitch,
             cube, face, mip, rgba);
    return 1;
}

static int eng_texture_disk_cache_load(const char* path, void* dst, size_t bytes)
{
    FILE* f = fopen(path, "rb");
    if (!f) return 0;
    const size_t n = fread(dst, 1, bytes, f);
    const int exact = n == bytes && fgetc(f) == EOF;
    fclose(f);
    if (exact) { s_texture_disk_hits++; return 1; }
    remove(path);
    return 0;
}

static void eng_texture_disk_cache_store(const char* path, const void* src, size_t bytes)
{
    char tmp[1024];
    if (snprintf(tmp, sizeof tmp, "%s.tmp", path) >= (int)sizeof tmp) return;
    FILE* f = fopen(tmp, "wb");
    if (!f) return;
    const int ok = fwrite(src, 1, bytes, f) == bytes && fflush(f) == 0;
    fclose(f);
    if (!ok || rename(tmp, path) != 0) remove(tmp);
}

'''
    if text.count(sig) != 1:
        print("Texture cache hook skipped: toolkit eng_texture_upload signature changed")
    else:
        text = text.replace(sig, helpers + sig.replace("u32 into)\n{", "u32 into, u64 disk_hash)\n{"), 1)
        decode = '''            rsx_texture_decode(g.tex_staging, tl->dst_row_bytes,
                               face + lv[m].offset, lv[m].w, lv[m].h, tl,
                               rsx_texture_argb_is_rgba());
            g.be->texture_upload(g.be->user, handle, f, m, lv[m].w, lv[m].h,
                                 g.tex_staging, tl->dst_row_bytes, tl->rows);'''
        cached = r'''            const u32 rgba_order = (u32)rsx_texture_argb_is_rgba();
            const size_t decoded_bytes = (size_t)tl->dst_row_bytes * tl->rows;
            char cache_path[1024];
            const int cache_key = depth <= 1 &&
                eng_texture_disk_cache_path(cache_path, sizeof cache_path, disk_hash, fmt,
                    w, h, nlv, pitch, (u32)cube, f, m, rgba_order);
            if (!cache_key || !eng_texture_disk_cache_load(cache_path, g.tex_staging, decoded_bytes)) {
                if (cache_key) s_texture_disk_misses++;
                rsx_texture_decode(g.tex_staging, tl->dst_row_bytes,
                                   face + lv[m].offset, lv[m].w, lv[m].h, tl, rgba_order);
                if (cache_key) eng_texture_disk_cache_store(cache_path, g.tex_staging, decoded_bytes);
            }
            if ((s_texture_disk_hits + s_texture_disk_misses) &&
                ((s_texture_disk_hits + s_texture_disk_misses) % 128u) == 0)
                fprintf(stderr, "[texture cache] hits=%llu misses=%llu\n",
                        (unsigned long long)s_texture_disk_hits, (unsigned long long)s_texture_disk_misses);
            g.be->texture_upload(g.be->user, handle, f, m, lv[m].w, lv[m].h,
                                 g.tex_staging, tl->dst_row_bytes, tl->rows);'''
        if text.count(decode) != 1:
            print("Texture cache hook skipped: decode/upload block changed")
        else:
            text = text.replace(decode, cached, 1)
            text = text.replace('''                const u32 fresh = eng_texture_upload(location, offset, fmt, w, h,
                                                     levels, pitch, cube, remap, depth, into);''',
'''                const u32 fresh = eng_texture_upload(location, offset, fmt, w, h,
                                                     levels, pitch, cube, remap, depth, into, disk_hash);''', 1)
            text = text.replace('''            if (e->rewritten && readable) {
                hash = ~e->content_hash;''',
'''            u64 disk_hash = hash;
            if (e->rewritten && readable) {
                disk_hash = 0;  /* guest-rendered/animated contents are not persistent cache entries */
                hash = ~e->content_hash;''', 1)
            text = text.replace('''    e.handle = eng_texture_upload(location, offset, fmt, w, h, levels, pitch,
                                  cube, remap, depth, 0u);''',
'''    e.handle = eng_texture_upload(location, offset, fmt, w, h, levels, pitch,
                                  cube, remap, depth, 0u, e.content_hash);''', 1)
            draw.write_text(text)
            print(f"Patched persistent decoded-texture cache: {draw}")
else:
    print("Persistent decoded-texture cache hook already present")


# Real Vulkan GPU timestamps around each submitted RSX command buffer. These are
# device timestamp queries (not CPU present-call estimates); unsupported queue
# families leave the feature off without affecting rendering.
backend = root / "libs/video/rsx_vulkan_backend.c"
text = backend.read_text()
if "s_vk.gpu_query" not in text:
    replacements = [
        (
            '    X(vkDestroyDevice) X(vkGetDeviceQueue) X(vkDeviceWaitIdle) \\',
            '    X(vkDestroyDevice) X(vkGetDeviceQueue) X(vkDeviceWaitIdle) \\\n'
            '    X(vkCreateQueryPool) X(vkDestroyQueryPool) X(vkGetQueryPoolResults) \\'
        ),
        (
            '    X(vkCmdPipelineBarrier) X(vkCmdClearColorImage)',
            '    X(vkCmdPipelineBarrier) X(vkCmdResetQueryPool) X(vkCmdWriteTimestamp) X(vkCmdClearColorImage)'
        ),
        (
            '    u32              queue_family;\n',
            '    u32              queue_family;\n'
            '    u32              timestamp_valid_bits;\n'
            '    double           timestamp_period_ns;\n'
            '    VkQueryPool      gpu_query;\n'
            '    int              gpu_timing;\n'
            '    double           gpu_epoch, gpu_sum_ms, gpu_max_ms;\n'
            '    u32              gpu_samples;\n'
        ),
        (
            '        *family = i; return 0;',
            '        s_vk.timestamp_valid_bits = props[i].timestampValidBits;\n'
            '        *family = i; return 0;'
        ),
        (
            '    s_vk.max_dim = p.limits.maxImageDimension2D >= 4096u ? p.limits.maxImageDimension2D : 4096u;',
            '    s_vk.max_dim = p.limits.maxImageDimension2D >= 4096u ? p.limits.maxImageDimension2D : 4096u;\n'
            '    s_vk.timestamp_period_ns = p.limits.timestampPeriod;\n'
            '    { const char* e = getenv("PS3RECOMP_VK_GPU_TIMING"); s_vk.gpu_timing = e && !strcmp(e, "1"); }'
        ),
        (
            '    pvkGetDeviceQueue(s_vk.device, s_vk.queue_family, 0, &s_vk.queue);\n',
            '    pvkGetDeviceQueue(s_vk.device, s_vk.queue_family, 0, &s_vk.queue);\n'
            '    if (s_vk.gpu_timing && s_vk.timestamp_valid_bits && s_vk.timestamp_period_ns > 0.0) {\n'
            '        VkQueryPoolCreateInfo qci = { .sType = VK_STRUCTURE_TYPE_QUERY_POOL_CREATE_INFO,\n'
            '            .queryType = VK_QUERY_TYPE_TIMESTAMP, .queryCount = 2 };\n'
            '        if (pvkCreateQueryPool(s_vk.device, &qci, NULL, &s_vk.gpu_query) != VK_SUCCESS)\n'
            '            s_vk.gpu_timing = 0;\n'
            '        else VK_LOG("GPU timestamp queries enabled (period %.3f ns, valid bits %u)\\\\n",\n'
            '                   s_vk.timestamp_period_ns, s_vk.timestamp_valid_bits);\n'
            '    } else if (s_vk.gpu_timing) {\n'
            '        s_vk.gpu_timing = 0;\n'
            '        VK_LOG("GPU timestamp queries unsupported by the graphics queue; CPU timing remains available\\\\n");\n'
            '    }\n'
        ),
        (
            '    VK_CHECK(pvkBeginCommandBuffer(s_vk.cmd, &bi), "vkBeginCommandBuffer");\n',
            '    VK_CHECK(pvkBeginCommandBuffer(s_vk.cmd, &bi), "vkBeginCommandBuffer");\n'
            '    if (s_vk.gpu_query) {\n'
            '        pvkCmdResetQueryPool(s_vk.cmd, s_vk.gpu_query, 0, 2);\n'
            '        pvkCmdWriteTimestamp(s_vk.cmd, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, s_vk.gpu_query, 0);\n'
            '    }\n'
        ),
        (
            'static int vk_submit_and_wait(void)\n{\n'
            '    VK_CHECK(pvkEndCommandBuffer(s_vk.cmd), "vkEndCommandBuffer");',
            'static int vk_submit_and_wait(void)\n{\n'
            '    if (s_vk.gpu_query)\n'
            '        pvkCmdWriteTimestamp(s_vk.cmd, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, s_vk.gpu_query, 1);\n'
            '    VK_CHECK(pvkEndCommandBuffer(s_vk.cmd), "vkEndCommandBuffer");'
        ),
        (
            '    VK_CHECK(pvkWaitForFences(s_vk.device, 1, &s_vk.fence, VK_TRUE, UINT64_MAX), "vkWaitForFences");\n'
            '    return 0;\n'
            '}',
            '    VK_CHECK(pvkWaitForFences(s_vk.device, 1, &s_vk.fence, VK_TRUE, UINT64_MAX), "vkWaitForFences");\n'
            '    if (s_vk.gpu_query) {\n'
            '        u64 q[2] = { 0, 0 };\n'
            '        if (pvkGetQueryPoolResults(s_vk.device, s_vk.gpu_query, 0, 2, sizeof q, q,\n'
            '                                   sizeof(u64), VK_QUERY_RESULT_64_BIT) == VK_SUCCESS) {\n'
            '            u64 delta = q[1] - q[0];\n'
            '            if (s_vk.timestamp_valid_bits < 64)\n'
            '                delta &= (((u64)1 << s_vk.timestamp_valid_bits) - 1u);\n'
            '            const double ms = delta * s_vk.timestamp_period_ns / 1000000.0;\n'
            '            s_vk.gpu_sum_ms += ms;\n'
            '            if (ms > s_vk.gpu_max_ms) s_vk.gpu_max_ms = ms;\n'
            '            s_vk.gpu_samples++;\n'
            '            struct timespec now; clock_gettime(CLOCK_MONOTONIC, &now);\n'
            '            const double sec = (double)now.tv_sec + (double)now.tv_nsec * 1e-9;\n'
            '            if (s_vk.gpu_epoch == 0.0) s_vk.gpu_epoch = sec;\n'
            '            if (sec - s_vk.gpu_epoch >= 1.0) {\n'
            '                if (s_vk.gpu_samples)\n'
            '                    VK_LOG("[GPU time] submissions=%u avg_ms=%.3f max_ms=%.3f\\\\n",\n'
            '                           s_vk.gpu_samples, s_vk.gpu_sum_ms / s_vk.gpu_samples, s_vk.gpu_max_ms);\n'
            '                s_vk.gpu_epoch = sec; s_vk.gpu_sum_ms = s_vk.gpu_max_ms = 0.0; s_vk.gpu_samples = 0;\n'
            '            }\n'
            '        }\n'
            '    }\n'
            '    return 0;\n'
            '}'
        ),
        (
            '        if (s_vk.present_pool)  pvkDestroyCommandPool(s_vk.device, s_vk.present_pool, NULL);\n'
            '        pvkDestroyDevice(s_vk.device, NULL);',
            '        if (s_vk.present_pool)  pvkDestroyCommandPool(s_vk.device, s_vk.present_pool, NULL);\n'
            '        if (s_vk.gpu_query) pvkDestroyQueryPool(s_vk.device, s_vk.gpu_query, NULL);\n'
            '        pvkDestroyDevice(s_vk.device, NULL);'
        ),
    ]
    for old, new in replacements:
        if old not in text:
            raise SystemExit("ERROR: toolkit Vulkan GPU-timestamp patch context changed; refusing a partial patch")
        text = text.replace(old, new, 1)
    backend.write_text(text)
    print(f"Patched Vulkan GPU timestamp queries: {backend}")
else:
    print("Vulkan GPU timestamp queries already present")
