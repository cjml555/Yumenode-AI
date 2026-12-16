// Yumenode AI · (c) 2026 visitor257 · MIT License · github.com/visitor257/Yumenode AI
// sdcpp_jni.cpp — Yumenode AI 自编 stable-diffusion.cpp 的 JNI 桥
// 目标：把 sd.cpp 的 C API 暴露给 Kotlin（可控线程数 / 采样器 / 调度器 / LoRA / 量化类型 / 取消）
#include <jni.h>
#include <android/log.h>
#include <atomic>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#include "stable-diffusion.h"

#define TAG "YumenodeSd"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

JavaVM* g_vm = nullptr;

struct SdHandle {
    sd_ctx_t* ctx = nullptr;
    jobject   cb  = nullptr;    // StepCallback（GlobalRef）
    jmethodID cb_mid = nullptr; // onStep(II)V
    jobject   pcb = nullptr;    // PreviewCallback（GlobalRef）
    jmethodID pcb_mid = nullptr; // onPreview(III[B)V
    std::atomic<bool> cancelled{false};
    std::string control_net_path; // ControlNet cargado en el ctx (vacío = ninguna)

    // 生命周期保护：nativeFree 可能在推理线程还在跑的时候被调用（Activity onDestroy、
    // 换模型、切主题…）。此时不能直接 free_sd_ctx —— 那会销毁正在使用的 VAE/UNet，
    // ggml_runner 的 runner_end() 会撞上 GGML_ASSERT(!graph_active_) 直接 abort，
    // 表现为 native crash (SIGABRT)，整进程挂掉。
    // 做法：推理期间 free 只置标志，等推理结束后再真正释放。
    std::mutex         busy_lock;        // 保护 busy / free_pending
    bool               busy = false;     // 是否有推理在飞
    bool               free_pending = false; // free 请求已登记，等推理结束再执行
    std::atomic<bool> freed{false};      // 句柄是否已被释放（防止二次 free）
};

SdHandle* g_active = nullptr;  // 同时只允许一个生成（进度回调是全局的）

// 最近一次 new_sd_ctx 的参数字符串（供 Kotlin 写进日志文件，方便定位加载失败）
std::string g_last_dump;

const char* jstr(JNIEnv* env, jstring s, std::string& holder) {
    if (s == nullptr) return nullptr;
    const char* c = env->GetStringUTFChars(s, nullptr);
    holder.assign(c ? c : "");
    env->ReleaseStringUTFChars(s, c);
    return holder.c_str();
}

// 进度回调：由 native 推理线程调用 → 需要 attach 到 JVM
void progressTrampoline(int step, int steps, float /*time*/, void* data) {
    SdHandle* h = static_cast<SdHandle*>(data);
    if (!h || !h->cb || !h->cb_mid) return;
    if (h->cancelled.load()) return;

    JNIEnv* env = nullptr;
    bool attached = false;
    if (g_vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) {
        if (g_vm->AttachCurrentThread(reinterpret_cast<JNIEnv**>(&env), nullptr) != JNI_OK || env == nullptr) return;
        attached = true;
    }
    env->CallVoidMethod(h->cb, h->cb_mid, static_cast<jint>(step), static_cast<jint>(steps));
    if (env->ExceptionCheck()) env->ExceptionClear();
    if (attached) g_vm->DetachCurrentThread();
}

// 实时预览回调：native 推理线程每步调用一次。frames 指向的内存回调返回后立即释放，
// 必须当场拷成 jbyteArray 抛给 Kotlin。
void previewTrampoline(int step, int frame_count, sd_image_t* frames, bool /*is_noisy*/, void* data) {
    SdHandle* h = static_cast<SdHandle*>(data);
    if (!h || !h->pcb || !h->pcb_mid) return;
    if (h->cancelled.load()) return;
    if (frames == nullptr || frame_count <= 0) return;
    const sd_image_t& im = frames[0];
    if (im.data == nullptr || im.width == 0 || im.height == 0 || im.channel != 3) return;

    JNIEnv* env = nullptr;
    bool attached = false;
    if (g_vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) {
        if (g_vm->AttachCurrentThread(reinterpret_cast<JNIEnv**>(&env), nullptr) != JNI_OK || env == nullptr) return;
        attached = true;
    }
    const jsize n = static_cast<jsize>(im.width * im.height * 3u);
    jbyteArray arr = env->NewByteArray(n);
    if (arr != nullptr) {
        env->SetByteArrayRegion(arr, 0, n, reinterpret_cast<const jbyte*>(im.data));
        env->CallVoidMethod(h->pcb, h->pcb_mid, static_cast<jint>(step),
                            static_cast<jint>(im.width), static_cast<jint>(im.height), arr);
        env->DeleteLocalRef(arr);
    }
    if (env->ExceptionCheck()) env->ExceptionClear();
    if (attached) g_vm->DetachCurrentThread();
}

}  // namespace

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void* /*reserved*/) {
    g_vm = vm;
    return JNI_VERSION_1_6;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_yumenode_ai_draw_SdCppEngine_nativeInfo(JNIEnv* env, jobject /*thiz*/) {
    std::string info = std::string("sd.cpp ") + sd_version() + " | " + sd_get_system_info();
    return env->NewStringUTF(info.c_str());
}

// 最近一次 new_sd_ctx 用的完整参数（失败时写进日志文件用）
extern "C" JNIEXPORT jstring JNICALL
Java_com_yumenode_ai_draw_SdCppEngine_nativeLastParams(JNIEnv* env, jobject /*thiz*/) {
    return env->NewStringUTF(g_last_dump.c_str());
}

// nativeListDevices() -> "name\tdescription\n..."（ggml 后端设备清单；没有设备时返回空串）
extern "C" JNIEXPORT jstring JNICALL
Java_com_yumenode_ai_draw_SdCppEngine_nativeListDevices(JNIEnv* env, jobject /*thiz*/) {
    const size_t need = sd_list_devices(nullptr, 0);
    if (need == 0) return env->NewStringUTF("");
    std::vector<char> buf(need + 1, '\0');
    sd_list_devices(buf.data(), buf.size());
    return env->NewStringUTF(buf.data());
}

// 槽位顺序（与 Kotlin 侧 SdCppEngine.SLOT_KEYS 一一对应）
enum SlotIndex {
    SLOT_MODEL = 0,       // 单文件 all-in-one -> model_path
    SLOT_DIFFUSION,       // DiT/UNet 单独文件 -> diffusion_model_path
    SLOT_HIGH_NOISE,      // 高噪扩散模型
    SLOT_UNCOND,          // 无条件扩散模型
    SLOT_CLIP_L,
    SLOT_CLIP_G,
    SLOT_CLIP_VISION,
    SLOT_T5XXL,
    SLOT_LLM,
    SLOT_LLM_VISION,
    SLOT_VAE,
    SLOT_AUDIO_VAE,
    SLOT_TAESD,           // 可选：TAESD 小自编码器（替代 VAE 做编解码，CPU 出图更快）
    SLOT_COUNT
};

// nativeCreate(modelPath, vaePath, nThreads, wtype, flashAttn, backend, slots) -> handle
//
// backend：ggml 后端/设备名（如 "CPU" / "Vulkan0" / "vulkan"），空串或 null = 交给 sd.cpp 自动挑。
// 显式传值会关掉 sd.cpp 的 auto_fit，行为更可控（选 CPU 就真是 CPU）。
//
// slots：模型槽位路径数组，按 SlotIndex 顺序给槽位文件路径（当前 13 项）；
// 元素可以为 null / 空串（表示该槽位不填）。传 null = 走旧的两参数路径（单文件 + 可选 VAE）。
extern "C" JNIEXPORT jlong JNICALL
Java_com_yumenode_ai_draw_SdCppEngine_nativeCreate(
        JNIEnv* env, jobject /*thiz*/,
        jstring modelPath, jstring vaePath, jint nThreads, jint wtype, jboolean flashAttn,
        jstring backend, jobjectArray slots, jboolean diskWeights) {
    std::string model, vae, backendStr;
    jstr(env, modelPath, model);
    jstr(env, vaePath, vae);
    jstr(env, backend, backendStr);
    if (modelPath == nullptr && slots == nullptr) return 0;

    // 槽位路径（std::string 持有内容，new_sd_ctx 期间必须有效）
    std::vector<std::string> slotStr(SLOT_COUNT);
    std::vector<const char*> slotPtr(SLOT_COUNT, nullptr);
    if (slots != nullptr) {
        const jsize n = env->GetArrayLength(slots);
        for (jsize i = 0; i < n && i < SLOT_COUNT; ++i) {
            jstring js = static_cast<jstring>(env->GetObjectArrayElement(slots, i));
            if (js == nullptr) continue;
            const char* cs = env->GetStringUTFChars(js, nullptr);
            if (cs != nullptr && cs[0] != '\0') {
                slotStr[i] = cs;
                slotPtr[i] = slotStr[i].c_str();
            }
            if (cs != nullptr) env->ReleaseStringUTFChars(js, cs);
            env->DeleteLocalRef(js);
        }
        bool any = false;
        for (int i = 0; i < SLOT_COUNT; ++i) if (slotPtr[i] != nullptr) any = true;
        if (!any) return 0;
    }

    sd_ctx_params_t p;
    sd_ctx_params_init(&p);
    const char* modelPathC = slotPtr[SLOT_MODEL] != nullptr ? slotPtr[SLOT_MODEL]
                           : (model.empty() ? nullptr : model.c_str());
    const char* vaePathC   = slotPtr[SLOT_VAE] != nullptr ? slotPtr[SLOT_VAE]
                           : (vae.empty() ? nullptr : vae.c_str());
    p.model_path            = modelPathC;
    p.diffusion_model_path  = slotPtr[SLOT_DIFFUSION];
    p.high_noise_diffusion_model_path = slotPtr[SLOT_HIGH_NOISE];
    p.uncond_diffusion_model_path     = slotPtr[SLOT_UNCOND];
    p.clip_l_path           = slotPtr[SLOT_CLIP_L];
    p.clip_g_path           = slotPtr[SLOT_CLIP_G];
    p.clip_vision_path      = slotPtr[SLOT_CLIP_VISION];
    p.t5xxl_path            = slotPtr[SLOT_T5XXL];
    p.llm_path              = slotPtr[SLOT_LLM];
    p.llm_vision_path       = slotPtr[SLOT_LLM_VISION];
    p.vae_path              = vaePathC;
    p.audio_vae_path        = slotPtr[SLOT_AUDIO_VAE];
    // TAESD：非空即启用（sd.cpp 里加载成功就把编解码换成 TAE，不再走上面的 vae_path）。
    // 需要含编码器 + 解码器的完整权重——图生图要用编码器，纯解码器权重在 Kotlin 侧就被拦下了。
    p.taesd_path            = slotPtr[SLOT_TAESD];
    p.n_threads    = (nThreads > 0) ? nThreads : sd_get_num_physical_cores();
    // wtype < 0 表示「保持模型原样」——此时【不能】覆盖，保留 sd_ctx_params_init 给的
    // SD_TYPE_COUNT。实测把 -1 强转成 sd_type_t 会让 sd.cpp 内部查表越界，native 直接崩溃。
    if (wtype >= 0) p.wtype = static_cast<enum sd_type_t>(wtype);
    p.enable_mmap  = true;
    // 后端：非空则显式指定（同时关掉 auto_fit），空则保持 sd.cpp 默认（自动挑设备）
    if (!backendStr.empty()) p.backend = backendStr.c_str();
    // 两个 FlashAttention 都要开：flash_attn 影响 CLIP，diffusion_flash_attn 影响 UNet（算力主体）。
    // 实测不开比开慢约 28%（6 步 125s vs 98s）。注意 sd_ctx_params_init 默认都是 false。
    const bool fa = (flashAttn == JNI_TRUE);
    p.flash_attn           = fa;
    p.diffusion_flash_attn = fa;
    p.lora_apply_mode = LORA_APPLY_AUTO;
    // 权重常驻磁盘（分阶段装载）：
    // sd.cpp 把模型组件（Conditioner / Diffusion / VAE…）分别标记为
    // ResidencyMode::Disk：每个阶段只把当前要用的权重拉进 RAM，阶段结束
    // 就释放（model_manager.cpp 里 pin_count==0 的块会被 free_params_storage_block）。
    // 文件始终 mmap 着，所以回来时是重新映射 page cache，不是重读 flash。
    // 峰值内存从「所有组件之和」降到「最大的那个组件」。
    if (diskWeights == JNI_TRUE) {
        p.params_backend = "disk";
    }

    char* dump = sd_ctx_params_to_str(&p);
    g_last_dump = dump ? dump : "";
    LOGI("new_sd_ctx: %s", dump ? dump : "(null)");
    if (dump) free(dump);

    sd_ctx_t* ctx = new_sd_ctx(&p);
    if (ctx == nullptr) {
        LOGE("new_sd_ctx returned null");
        return 0;
    }
    SdHandle* h = new SdHandle();
    h->ctx = ctx;
    LOGI("ctx created: %p", static_cast<void*>(ctx));
    return reinterpret_cast<jlong>(h);
}

// nativeGenerate(handle, prompt, negative, loraPath, loraScale,
//                width, height, steps, cfg, seed, sampleMethod, scheduler,
//                cb, initData, initWidth, initHeight, strength) -> IntArray(ARGB)
//
// initData 非空 → 图生图（img2img）：RGB888 交错字节（每像素 3 字节，行优先，左上原点），
// sd.cpp 会把它按 request 尺寸缩放后编码进 latent，并按 strength(<1) 决定起始噪声步数。
// initData 为空 → 文生图，strength 忽略。
//
// hiresEnabled → 走 sd.cpp 原生 hires fix：先按 width/height 出图，再在
// latent 空间（或像素空间）放大到 hiresTargetWidth/Height 并做第二轮降噪。
// 这是 sd.cpp 内部实现，不需要把图重新编码回 init_image，也不会重随机构图。
extern "C" JNIEXPORT jintArray JNICALL
Java_com_yumenode_ai_draw_SdCppEngine_nativeGenerate(
        JNIEnv* env, jobject /*thiz*/,
        jlong handle,
        jstring prompt, jstring negative,
        jstring loraPath, jfloat loraScale,
        jint width, jint height, jint steps, jfloat cfg, jlong seed,
        jint sampleMethod, jint scheduler,
        jobject cb, jobject pcb,
        jbyteArray initData, jint initWidth, jint initHeight, jfloat strength,
        jboolean hiresEnabled, jint hiresTargetWidth, jint hiresTargetHeight,
        jint hiresSteps, jfloat hiresDenoiseStrength, jint hiresUpscaler,
        jboolean vaeTilingEnabled, jint vaeTileSize, jfloat vaeTileOverlap,
        jstring controlNetPath, jbyteArray controlData, jint controlWidth, jint controlHeight,
        jfloat controlStrength) {
    SdHandle* h = reinterpret_cast<SdHandle*>(handle);
    if (h == nullptr || h->ctx == nullptr) return nullptr;

    // 标记「推理在飞」：nativeFree 看到这个标志就不会直接 free_sd_ctx，
    // 而是等这里收尾后再释放（否则 use-after-free 会让 ggml abort 掉整个进程）。
    {
        std::lock_guard<std::mutex> lk(h->busy_lock);
        if (h->freed.load()) {
            LOGE("generate: handle already freed");
            return nullptr;
        }
        h->busy = true;
    }

    std::string sPrompt, sNeg, sLora;
    jstr(env, prompt, sPrompt);
    jstr(env, negative, sNeg);
    jstr(env, loraPath, sLora);

    // 进度回调（全局注册，data 指向本 handle）
    if (cb != nullptr) {
        h->cb = env->NewGlobalRef(cb);
        jclass cls = env->GetObjectClass(cb);
        h->cb_mid = env->GetMethodID(cls, "onStep", "(II)V");
        if (h->cb_mid == nullptr) {
            LOGE("StepCallback.onStep(II)V not found");
            env->DeleteGlobalRef(h->cb);
            h->cb = nullptr;
        }
    }
    // 预览回调：每步把 latent 投影成小图（PREVIEW_PROJ 不需要额外模型）
    if (pcb != nullptr) {
        h->pcb = env->NewGlobalRef(pcb);
        jclass pcls = env->GetObjectClass(pcb);
        h->pcb_mid = env->GetMethodID(pcls, "onPreview", "(III[B)V");
        if (h->pcb_mid == nullptr) {
            LOGE("PreviewCallback.onPreview(III[B)V not found");
            env->DeleteGlobalRef(h->pcb);
            h->pcb = nullptr;
        } else {
            sd_set_preview_callback(previewTrampoline, PREVIEW_PROJ, 1, true, false, h);
        }
    } else {
        sd_set_preview_callback(nullptr, PREVIEW_NONE, 1, true, false, nullptr);
    }
    h->cancelled.store(false);
    g_active = h;
    sd_set_progress_callback(progressTrampoline, h);

    sd_lora_t lora{};
    bool useLora = !sLora.empty();

    sd_img_gen_params_t g;
    sd_img_gen_params_init(&g);
    g.prompt          = sPrompt.c_str();
    g.negative_prompt = sNeg.empty() ? nullptr : sNeg.c_str();
    g.width           = width;
    g.height          = height;
    g.seed            = seed;
    g.batch_count     = 1;
    g.strength        = 1.0f;
    g.clip_skip       = -1;

    // 图生图：拿到 RGB888 原始字节，指针在 generate_image 期间必须保持有效。
    // 生成结束（含失败）后统一在下方 ReleaseByteArrayElements 释放。
    jbyte* initBytes = nullptr;
    if (initData != nullptr && initWidth > 0 && initHeight > 0) {
        initBytes = env->GetByteArrayElements(initData, nullptr);
        if (initBytes != nullptr) {
            g.init_image.width   = static_cast<uint32_t>(initWidth);
            g.init_image.height  = static_cast<uint32_t>(initHeight);
            g.init_image.channel = 3;
            g.init_image.data    = reinterpret_cast<uint8_t*>(initBytes);
            // strength 夹到 (0,1)：=1 会退化成「全部重绘」（等价文生图，但白跑一遍 VAE 编码）
            float s = strength;
            if (!(s > 0.f)) s = 0.01f;
            if (s >= 1.f)   s = 0.99f;
            g.strength = s;
            LOGI("img2img: init %dx%d, strength=%.2f", initWidth, initHeight, s);
        } else {
            LOGE("img2img: GetByteArrayElements returned null");
        }
    }
    if (useLora) {
        lora.is_high_noise = false;
        lora.multiplier    = loraScale;
        lora.path          = sLora.c_str();
        g.loras            = &lora;
        g.lora_count       = 1;
    }
    g.sample_params.sample_steps  = steps;
    g.sample_params.guidance.txt_cfg = cfg;
    g.sample_params.sample_method = static_cast<enum sample_method_t>(sampleMethod);
    g.sample_params.scheduler     = static_cast<enum scheduler_t>(scheduler);

    // ---- VAE tiling：分块编解码，避免大图一次性解码爆内存 ----
    // 手机上 1024x1024 的整帧解码要吃掉几百 MB；分块后峰值内存只跟 tile 有关。
    // rel_size 语义（sd/src/model/vae/vae.hpp get_tile_size）：
    //   <= 0  -> 用 tile_size_x/y 的绝对像素数
    //   <= 1  -> latent 尺寸的分数（0.25 = 25%）
    //   > 1   -> 该方向上的 tile 数量
    if (vaeTilingEnabled == JNI_TRUE) {
        g.vae_tiling_params.enabled         = true;
        g.vae_tiling_params.temporal_tiling  = false;
        g.vae_tiling_params.target_overlap   = vaeTileOverlap;
        g.vae_tiling_params.extra_tiling_args = nullptr;
        // tile_size en pixeles de la imagen; sd.cpp lo reduce a latent (÷8).
        int t = vaeTileSize > 0 ? vaeTileSize : 512;
        if (t < 64) t = 64;
        if (t > 2048) t = 2048;
        g.vae_tiling_params.tile_size_x = t;
        g.vae_tiling_params.tile_size_y = t;
        g.vae_tiling_params.rel_size_x  = 0.f;
        g.vae_tiling_params.rel_size_y  = 0.f;
        LOGI("vae tiling enabled: tile=%dx%d, overlap=%.2f", t, t, vaeTileOverlap);
    }

    // ---- 原生 hires fix（sd.cpp 内部实现）----
    // 与 img2img 重绘不同：这里第一轮照常按 width/height 出图，然后 sd.cpp 把 latent
    // 放大到 target 尺寸再跑第二轮降噪。构图不会被重新随机，prompt token 也不额外消耗。
    if (hiresEnabled == JNI_TRUE && hiresTargetWidth > 0 && hiresTargetHeight > 0) {
        g.hires.enabled            = true;
        g.hires.target_width       = hiresTargetWidth;
        g.hires.target_height      = hiresTargetHeight;
        g.hires.scale              = static_cast<float>(hiresTargetWidth) / static_cast<float>(width);
        g.hires.model_path         = nullptr;   // 不用 ESRGAN 模型，用内置 latent/lanczos
        // hires.steps 是「第二轮降噪的有效步数」，而 sd.cpp 内部会算
        // scheduler_steps = steps / denoising_strength 再裁剪 sigma。
        // 如果直接沿用第一轮的 steps（turbo 只有 4 步），裁出来只剩 1 个 sigma ——
        // 等于在最高噪声上重新采样，构图全丢。
        // 所以这里给 hires 自己的步数：至少 8 步，且不低于第一轮步数。
        int hiresStepCount = hiresSteps > 0 ? hiresSteps : steps;
        if (hiresStepCount < 8) hiresStepCount = 8;
        g.hires.steps              = hiresStepCount;
        g.hires.denoising_strength = hiresDenoiseStrength > 0.f ? hiresDenoiseStrength : 0.7f;
        g.hires.upscale_tile_size  = 128;
        g.hires.custom_sigmas      = nullptr;
        g.hires.custom_sigmas_count = 0;
        // upscaler 由 Kotlin 传 enum 值；越界就退回 LATENT
        int up = hiresUpscaler;
        if (up < SD_HIRES_UPSCALER_NONE || up >= SD_HIRES_UPSCALER_COUNT) {
            up = SD_HIRES_UPSCALER_LATENT;
        }
        g.hires.upscaler = static_cast<enum sd_hires_upscaler_t>(up);
        LOGI("hires fix enabled: %dx%d -> %dx%d, upscaler=%s, steps=%d, denoise=%.2f",
             width, height, hiresTargetWidth, hiresTargetHeight,
             sd_hires_upscaler_name(g.hires.upscaler),
             g.hires.steps, g.hires.denoising_strength);
    }

    // El volcado completo de parámetros incluye prompt y negative_prompt: en
    // logcat eso deja el texto del usuario legible por cualquier app con
    // acceso a logs. Se registra solo la forma de la petición.
    char* gdump = sd_img_gen_params_to_str(&g);
    if (gdump) free(gdump);
    LOGI("generate_image: %dx%d, seed=%lld, batch=%d (prompt redactado)",
         g.width, g.height, (long long) g.seed, g.batch_count);

    // ---- ControlNet (opcional) ----
    if (controlNetPath != nullptr) {
        const char* cp = env->GetStringUTFChars(controlNetPath, nullptr);
        if (cp != nullptr) {
            if (h->control_net_path != cp) {
                if (!sd_ctx_load_control_net(h->ctx, cp)) {
                    LOGE("sd_ctx_load_control_net failed: %s", cp);
                } else {
                    h->control_net_path = cp;
                }
            }
            env->ReleaseStringUTFChars(controlNetPath, cp);
        }
    }
    jbyte* ctrlBytes = nullptr;
    if (controlData != nullptr && controlWidth > 0 && controlHeight > 0 &&
        !h->control_net_path.empty()) {
        const jsize need = (jsize) controlWidth * controlHeight * 3;
        if (env->GetArrayLength(controlData) == need) {
            ctrlBytes = env->GetByteArrayElements(controlData, nullptr);
            if (ctrlBytes != nullptr) {
                g.control_image.width   = (uint32_t) controlWidth;
                g.control_image.height  = (uint32_t) controlHeight;
                g.control_image.channel = 3;
                g.control_image.data    = reinterpret_cast<uint8_t*>(ctrlBytes);
                g.control_strength      = controlStrength;
            }
        }
    }

    sd_image_t* out = nullptr;
    int n = 0;
    bool ok = generate_image(h->ctx, &g, &out, &n);
    if (ctrlBytes != nullptr) env->ReleaseByteArrayElements(controlData, ctrlBytes, JNI_ABORT);
    if (n > 0 && out != nullptr && out->data != nullptr) ok = true;

    jintArray result = nullptr;
    if (ok && n > 0 && out != nullptr && out[0].data != nullptr) {
        const sd_image_t& img = out[0];
        const int w = static_cast<int>(img.width);
        const int hh = static_cast<int>(img.height);
        const int ch = static_cast<int>(img.channel);
        const int total = w * hh;
        std::vector<jint> px(static_cast<size_t>(total));
        for (int i = 0; i < total; ++i) {
            const uint8_t* s = img.data + static_cast<size_t>(i) * ch;
            jint r, gg, b;
            if (ch >= 3) { r = s[0]; gg = s[1]; b = s[2]; }
            else         { r = gg = b = s[0]; }
            px[static_cast<size_t>(i)] =
                static_cast<jint>(0xFF000000u | (static_cast<uint32_t>(r) << 16) |
                                  (static_cast<uint32_t>(gg) << 8) | static_cast<uint32_t>(b));
        }
        result = env->NewIntArray(total);
        env->SetIntArrayRegion(result, 0, total, px.data());
        free_sd_images(out, n);
    } else {
        if (out) free_sd_images(out, n);
        LOGE("generate_image failed (ok=%d, n=%d)", ok ? 1 : 0, n);
    }

    if (initBytes != nullptr && initData != nullptr) {
        env->ReleaseByteArrayElements(initData, initBytes, JNI_ABORT);
    }
    if (h->cb) { env->DeleteGlobalRef(h->cb); h->cb = nullptr; h->cb_mid = nullptr; }
    if (h->pcb) { env->DeleteGlobalRef(h->pcb); h->pcb = nullptr; h->pcb_mid = nullptr; }
    sd_set_progress_callback(nullptr, nullptr);
    sd_set_preview_callback(nullptr, PREVIEW_NONE, 1, true, false, nullptr);
    g_active = nullptr;

    // 推理收尾：清 busy 标志；若期间有人请求了 free，这里替他完成释放。
    bool must_free = false;
    {
        std::lock_guard<std::mutex> lk(h->busy_lock);
        h->busy = false;
        must_free = h->free_pending;
        h->free_pending = false;
    }
    if (must_free) {
        // 注意：此刻已经没有任何线程在用 h->ctx 了，可以安全释放。
        if (h->ctx != nullptr) free_sd_ctx(h->ctx);
        h->ctx = nullptr;
        delete h;
        LOGI("ctx freed (deferred)");
    }
    return result;
}

extern "C" JNIEXPORT void JNICALL
Java_com_yumenode_ai_draw_SdCppEngine_nativeCancel(JNIEnv* /*env*/, jobject /*thiz*/, jlong handle) {
    SdHandle* h = reinterpret_cast<SdHandle*>(handle);
    if (h == nullptr) return;
    if (h->freed.load()) return;   // 句柄已释放（或正在等推理收尾），别碰它
    h->cancelled.store(true);
    if (h->ctx != nullptr) sd_cancel_generation(h->ctx, SD_CANCEL_ALL);
    LOGI("cancel requested");
}

extern "C" JNIEXPORT void JNICALL
Java_com_yumenode_ai_draw_SdCppEngine_nativeFree(JNIEnv* env, jobject /*thiz*/, jlong handle) {
    SdHandle* h = reinterpret_cast<SdHandle*>(handle);
    if (h == nullptr) return;
    if (h->freed.exchange(true)) return;   // 已经释放过，别二次 free

    bool defer = false;
    {
        std::lock_guard<std::mutex> lk(h->busy_lock);
        if (h->busy) {
            // 推理还在飞：不能现在 free_sd_ctx（会 use-after-free 崩 ggml）。
            // 登记成 pending，推理线程退出时自己完成释放。
            h->free_pending = true;
            defer = true;
        }
    }
    if (defer) {
        LOGI("free deferred: generation in flight, will free after it finishes");
        return;
    }
    if (h->ctx != nullptr) free_sd_ctx(h->ctx);
    if (h->cb != nullptr) env->DeleteGlobalRef(h->cb);
    if (h->pcb != nullptr) env->DeleteGlobalRef(h->pcb);
    delete h;
    LOGI("ctx freed");
}
