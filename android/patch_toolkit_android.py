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
            if (mod_key && f == 0 && m == 0)
                eng_texmod_dump(mod_key, mod_key0, location, offset, fmt, w, h, tl);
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
            if (mod_key && f == 0 && m == 0)
                eng_texmod_dump(mod_key, mod_key0, location, offset, fmt, w, h, tl);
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


# Real Vulkan GPU timestamps for the port's multi-slot submission path. Each in-flight
# slot owns its own query pool; results are consumed only after that slot's fence signals.
backend = root / "libs/video/rsx_vulkan_backend.c"
text = backend.read_text()
if "s_slot[k].gpu_query" not in text:
    replacements = [
        (
            '    X(vkCmdPipelineBarrier) X(vkCmdClearColorImage)',
            '    X(vkCmdPipelineBarrier) X(vkCmdWriteTimestamp) X(vkCmdClearColorImage)'
        ),
        (
            '    u32              queue_family;\n',
            '    u32              queue_family;\n'
            '    u32              timestamp_valid_bits;\n'
            '    double           timestamp_period_ns;\n'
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
            '    int             occ_live;\n} vk_slot;',
            '    int             occ_live;\n'
            '    VkQueryPool     gpu_query;\n} vk_slot;'
        ),
        (
            'static void vk_slot_completed(vk_slot* S)\n{\n'
            '    S->pending = 0;',
            r'''static void vk_gpu_slot_complete(vk_slot* S)
{
    if (!S->gpu_query) return;
    u64 q[2] = { 0, 0 };
    if (pvkGetQueryPoolResults(s_vk.device, S->gpu_query, 0, 2, sizeof q, q,
                               sizeof(u64), VK_QUERY_RESULT_64_BIT) != VK_SUCCESS) return;
    u64 delta = q[1] - q[0];
    if (s_vk.timestamp_valid_bits < 64)
        delta &= (((u64)1 << s_vk.timestamp_valid_bits) - 1u);
    const double ms = delta * s_vk.timestamp_period_ns / 1000000.0;
    s_vk.gpu_sum_ms += ms;
    if (ms > s_vk.gpu_max_ms) s_vk.gpu_max_ms = ms;
    s_vk.gpu_samples++;
    struct timespec now; clock_gettime(CLOCK_MONOTONIC, &now);
    const double sec = (double)now.tv_sec + (double)now.tv_nsec * 1e-9;
    if (s_vk.gpu_epoch == 0.0) s_vk.gpu_epoch = sec;
    if (sec - s_vk.gpu_epoch >= 1.0) {
        if (s_vk.gpu_samples)
            VK_LOG("[GPU time] submissions=%u avg_ms=%.3f max_ms=%.3f\n",
                   s_vk.gpu_samples, s_vk.gpu_sum_ms / s_vk.gpu_samples, s_vk.gpu_max_ms);
        s_vk.gpu_epoch = sec; s_vk.gpu_sum_ms = s_vk.gpu_max_ms = 0.0; s_vk.gpu_samples = 0;
    }
}

static void vk_slot_completed(vk_slot* S)
{
    vk_gpu_slot_complete(S);
    S->pending = 0;'''
        ),
        (
            '    VK_CHECK(pvkBeginCommandBuffer(s_vk.cmd, &bi), "vkBeginCommandBuffer");\n',
            '    VK_CHECK(pvkBeginCommandBuffer(s_vk.cmd, &bi), "vkBeginCommandBuffer");\n'
            '    if (s_vk.gpu_timing && s_slot[s_cur].gpu_query) {\n'
            '        pvkCmdResetQueryPool(s_vk.cmd, s_slot[s_cur].gpu_query, 0, 2);\n'
            '        pvkCmdWriteTimestamp(s_vk.cmd, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, s_slot[s_cur].gpu_query, 0);\n'
            '    }\n'
        ),
        (
            '    vk_rp_close(S->cmd);\n'
            '    VK_CHECK(pvkEndCommandBuffer(S->cmd), "vkEndCommandBuffer");',
            '    vk_rp_close(S->cmd);\n'
            '    if (s_vk.gpu_timing && S->gpu_query)\n'
            '        pvkCmdWriteTimestamp(S->cmd, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, S->gpu_query, 1);\n'
            '    VK_CHECK(pvkEndCommandBuffer(S->cmd), "vkEndCommandBuffer");'
        ),
        (
            '        VK_CHECK(pvkCreateSemaphore(s_vk.device, &slot_semi, NULL, &s_slot[k].acquire), "vkCreateSemaphore");\n',
            '        VK_CHECK(pvkCreateSemaphore(s_vk.device, &slot_semi, NULL, &s_slot[k].acquire), "vkCreateSemaphore");\n'
            '        if (s_vk.gpu_timing && s_vk.timestamp_valid_bits && s_vk.timestamp_period_ns > 0.0) {\n'
            '            VkQueryPoolCreateInfo qci = { .sType = VK_STRUCTURE_TYPE_QUERY_POOL_CREATE_INFO,\n'
            '                .queryType = VK_QUERY_TYPE_TIMESTAMP, .queryCount = 2 };\n'
            '            if (pvkCreateQueryPool(s_vk.device, &qci, NULL, &s_slot[k].gpu_query) != VK_SUCCESS)\n'
            '                s_vk.gpu_timing = 0;\n'
            '        }\n'
        ),
        (
            '        if (s_slot[k].fence)   pvkDestroyFence(s_vk.device, s_slot[k].fence, NULL);\n',
            '        if (s_slot[k].gpu_query) pvkDestroyQueryPool(s_vk.device, s_slot[k].gpu_query, NULL);\n'
            '        if (s_slot[k].fence)   pvkDestroyFence(s_vk.device, s_slot[k].fence, NULL);\n'
        ),
    ]
    for old, new in replacements:
        if old not in text:
            raise SystemExit("ERROR: toolkit multi-slot GPU timestamp patch context changed; refusing a partial patch")
        text = text.replace(old, new, 1)
    # If the selected graphics queue cannot timestamp, leave rendering untouched.
    text = text.replace(
        '    s_vk.timestamp_period_ns = p.limits.timestampPeriod;\n'
        '    { const char* e = getenv("PS3RECOMP_VK_GPU_TIMING"); s_vk.gpu_timing = e && !strcmp(e, "1"); }',
        '    s_vk.timestamp_period_ns = p.limits.timestampPeriod;\n'
        '    { const char* e = getenv("PS3RECOMP_VK_GPU_TIMING"); s_vk.gpu_timing = e && !strcmp(e, "1"); }\n'
        '    if (s_vk.gpu_timing && (!s_vk.timestamp_valid_bits || s_vk.timestamp_period_ns <= 0.0)) {\n'
        '        s_vk.gpu_timing = 0; VK_LOG("GPU timestamp queries unsupported; CPU timing remains available\\n");\n'
        '    }'
    )
    backend.write_text(text)
    print(f"Patched per-slot Vulkan GPU timestamp queries: {backend}")
else:
    print("Per-slot Vulkan GPU timestamp queries already present")
