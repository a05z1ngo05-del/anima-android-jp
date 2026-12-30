// CPU fallback for the tae (Wan 2.1 tiny) decoder, for phones where neither the Vulkan engine
// (no tae wiring yet) nor OpenCL (Mali platform not visible) can run it.
// Reads tae_w21.gguf (f16 weights, ugpu.program layout) and decodes one latent frame:
// clamp -> conv -> 3x MemBlock -> upsample+TGrow+conv (x3 stages) -> conv to RGB.
// MemBlock past frame is zero (single image), TGrow takes the last timestep chunk.
#include <jni.h>
#include <cstdint>
#include <cstring>
#include <cmath>
#include <cstdio>
#include <string>
#include <vector>
#include <map>
#include <thread>
#include <algorithm>

static float f16tof32(uint16_t h) {
    uint32_t sign = (h >> 15) & 1, exp = (h >> 10) & 31, frac = h & 1023, out;
    if (exp == 0) { if (!frac) out = sign << 31; else { exp = 1; while (!(frac & 1024)) { frac <<= 1; exp--; } frac &= 1023; out = (sign << 31) | ((exp + 112) << 23) | (frac << 13); } }
    else if (exp == 31) out = (sign << 31) | (255 << 23) | (frac << 13);
    else out = (sign << 31) | ((exp + 112) << 23) | (frac << 13);
    float f; memcpy(&f, &out, 4); return f;
}

struct Tensor { std::vector<uint64_t> dims; uint32_t type; uint64_t off; };
struct Gguf {
    std::vector<uint8_t> data; std::map<std::string, Tensor> t; size_t dataOff = 0;
    bool load(const char* path) {
        FILE* f = fopen(path, "rb"); if (!f) return false;
        fseek(f, 0, SEEK_END); long n = ftell(f); fseek(f, 0, SEEK_SET);
        data.resize(n); if (fread(data.data(), 1, n, f) != (size_t)n) { fclose(f); return false; } fclose(f);
        if (memcmp(data.data(), "GGUF", 4)) return false;
        size_t off = 24;
        auto u32 = [&]() { uint32_t v; memcpy(&v, &data[off], 4); off += 4; return v; };
        auto u64 = [&]() { uint64_t v; memcpy(&v, &data[off], 8); off += 8; return v; };
        auto str = [&]() { uint64_t n = u64(); std::string s((char*)&data[off], n); off += n; return s; };
        uint64_t nt, nkv; memcpy(&nt, &data[8], 8); memcpy(&nkv, &data[16], 8);
        static const int sz[] = {1,1,2,2,4,4,4,1,0,0,8,8,8};
        for (uint64_t i = 0; i < nkv; i++) {
            str(); uint32_t ty = u32();
            if (ty == 8) str();
            else if (ty == 9) { uint32_t et = u32(); uint64_t c = u64(); for (uint64_t j = 0; j < c; j++) { if (et == 8) str(); else off += sz[et]; } }
            else off += sz[ty];
        }
        for (uint64_t i = 0; i < nt; i++) {
            std::string name = str(); uint32_t nd = u32(); Tensor te;
            for (uint32_t j = 0; j < nd; j++) te.dims.push_back(u64());
            te.type = u32(); te.off = u64(); t[name] = te;
        }
        dataOff = (off + 31) / 32 * 32;
        return true;
    }
    // weight matrix as (out, in) floats; gguf dims are (in, out)
    std::vector<float> mat(const std::string& name, int& out, int& in) {
        auto& te = t[name]; in = (int)te.dims[0]; out = te.dims.size() > 1 ? (int)te.dims[1] : 1;
        std::vector<float> w((size_t)out * in);
        if (te.type == 1) { const uint16_t* p = (uint16_t*)&data[dataOff + te.off]; for (size_t i = 0; i < w.size(); i++) w[i] = f16tof32(p[i]); }
        else memcpy(w.data(), &data[dataOff + te.off], w.size() * 4);
        return w;
    }
    std::vector<float> vec(const std::string& name) { int o, i; return mat(name, o, i); }
};

static int nthreads() { unsigned n = std::thread::hardware_concurrency(); return std::max(1, std::min(8, (int)n)); }

// y[px][cout] = sum_k cols[px][k] * w[cout][k] (+bias, relu)
static void gemm(const std::vector<float>& cols, int px, int k, const std::vector<float>& w, int cout,
                 const std::vector<float>* bias, bool relu, std::vector<float>& y) {
    y.assign((size_t)px * cout, 0);
    int nt = nthreads();
    auto work = [&](int p0, int p1) {
        for (int p = p0; p < p1; p++) {
            const float* c = &cols[(size_t)p * k]; float* o = &y[(size_t)p * cout];
            for (int oc = 0; oc < cout; oc++) {
                const float* wr = &w[(size_t)oc * k]; float acc = bias ? (*bias)[oc] : 0.f;
                for (int i = 0; i < k; i++) acc += c[i] * wr[i];
                o[oc] = relu && acc < 0 ? 0 : acc;
            }
        }
    };
    std::vector<std::thread> th;
    for (int i = 0; i < nt; i++) th.emplace_back(work, px * i / nt, px * (i + 1) / nt);
    for (auto& t : th) t.join();
}

// 3x3 conv, x is HxWxCin (channels innermost), weight layout (cout, ky,kx,cin)
static std::vector<float> conv3(Gguf& g, const std::vector<float>& x, int H, int W, int cin,
                                const std::string& name, bool bias, bool relu) {
    int cout, kin; auto w = g.mat(name, cout, kin);
    std::vector<float> cols((size_t)H * W * cin * 9);
    for (int yy = 0; yy < H; yy++) for (int xx = 0; xx < W; xx++) {
        float* c = &cols[((size_t)yy * W + xx) * cin * 9];
        for (int ky = 0; ky < 3; ky++) for (int kx = 0; kx < 3; kx++) {
            int sy = yy + ky - 1, sx = xx + kx - 1;
            float* dst = c + (ky * 3 + kx) * cin;
            if (sy < 0 || sy >= H || sx < 0 || sx >= W) memset(dst, 0, cin * 4);
            else memcpy(dst, &x[((size_t)sy * W + sx) * cin], cin * 4);
        }
    }
    std::vector<float> b; if (bias) b = g.vec(name + ".b");
    std::vector<float> y; gemm(cols, H * W, cin * 9, w, cout, bias ? &b : nullptr, relu, y);
    return y;
}
static std::vector<float> conv1(Gguf& g, const std::vector<float>& x, int px, int cin, const std::string& name) {
    int cout, kin; auto w = g.mat(name, cout, kin);
    std::vector<float> y; gemm(x, px, cin, w, cout, nullptr, false, y); return y;
}
static std::vector<float> memblock(Gguf& g, const std::vector<float>& x, int H, int W, int c, const std::string& name) {
    auto y = conv3(g, x, H, W, c, name + ".c0x", true, true);   // past frame is zero: c0p adds nothing
    y = conv3(g, y, H, W, c, name + ".c1", true, true);
    y = conv3(g, y, H, W, c, name + ".c2", true, false);
    for (size_t i = 0; i < y.size(); i++) y[i] = std::max(0.f, y[i] + x[i]);
    return y;
}
static std::vector<float> upsample(const std::vector<float>& x, int H, int W, int c) {
    std::vector<float> y((size_t)H * 2 * W * 2 * c);
    for (int yy = 0; yy < H * 2; yy++) for (int xx = 0; xx < W * 2; xx++)
        memcpy(&y[((size_t)yy * W * 2 + xx) * c], &x[((size_t)(yy / 2) * W + xx / 2) * c], c * 4);
    return y;
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_anima_npu_Engine_taeDecodeCpu(JNIEnv* env, jobject, jstring ggufPath, jfloatArray lat, jint H, jint W) {
    const char* path = env->GetStringUTFChars(ggufPath, nullptr);
    Gguf g; bool ok = g.load(path); env->ReleaseStringUTFChars(ggufPath, path);
    if (!ok) return nullptr;
    int px = H * W;
    std::vector<float> x(px * 16);
    env->GetFloatArrayRegion(lat, 0, px * 16, x.data());
    for (auto& v : x) v = tanhf(v / 3.f) * 3.f;
    x = conv3(g, x, H, W, 16, "l1", true, true);
    const char* stages[3][3] = {{"l3","l4","l5"},{"l9","l10","l11"},{"l15","l16","l17"}};
    const char* tg[3] = {"l7", "l13", "l19"};
    const char* cv[3] = {"l8", "l14", "l20"};
    int ch[3] = {256, 128, 64}, chOut[3] = {128, 64, 64};
    int h = H, w = W;
    for (int s = 0; s < 3; s++) {
        for (auto& n : stages[s]) x = memblock(g, x, h, w, ch[s], n);
        x = upsample(x, h, w, ch[s]); h *= 2; w *= 2;
        std::string tname = std::string(tg[s]) + (g.t.count(std::string(tg[s]) + ".1") ? ".1" : ".0");
        x = conv1(g, x, h * w, ch[s], tname);
        x = conv3(g, x, h, w, ch[s], cv[s], false, s == 2);
    }
    x = conv3(g, x, h, w, 64, "l22", true, false);   // 4 channels, first 3 are RGB
    jfloatArray out = env->NewFloatArray(h * w * 3);
    std::vector<float> rgb(h * w * 3);
    for (int i = 0; i < h * w; i++) memcpy(&rgb[i * 3], &x[i * 4], 12);
    env->SetFloatArrayRegion(out, 0, h * w * 3, rgb.data());
    return out;
}
