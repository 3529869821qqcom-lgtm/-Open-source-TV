// 央视频 CMGPlayer wasm 解密宿主编译版
// wasm2c 生成的 cmg.c 需要这里补齐 env 的导入实现，并提供 JNI 入口。
#ifdef __ANDROID__
#include <jni.h>
#include <android/log.h>
#include <pthread.h>
#define TAG "YspNative"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)
static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
#define LOCK() pthread_mutex_lock(&g_lock)
#define UNLOCK() pthread_mutex_unlock(&g_lock)
#else
#include <stdio.h>
#define LOGI(...) do { printf(__VA_ARGS__); printf("\n"); } while (0)
#define LOGE(...) do { fprintf(stderr, __VA_ARGS__); fprintf(stderr, "\n"); } while (0)
#define LOCK() ((void)0)
#define UNLOCK() ((void)0)
#endif
#include <string.h>
#include <stdint.h>
#include <stdlib.h>
#include <time.h>
#include <sys/time.h>

#include "cmg.h"
#include "wasm-rt.h"

#define MEM_PAGES   256
#define MEM_MAX     1536
#define TAB_SIZE    560
#define ADDR_A      17920
#define ADDR_B      17904
#define ADDR_C      5260816
#define ADDR_D      6309392
#define ADDR_STATIC 0
#define ADDR_STATIC_LEN 16384
#define ADDR_INIT   6687984
#define ADDR_INIT_LEN   4880
#define ADDR_TAG    6687992
#define SCRATCH_DP  (15 * 1024 * 1024 - 65536)
#define BUMP_BASE   (15 * 1024 * 1024)

struct w2c_env {
  u32 g_table_base, g_a, g_b, g_c, g_d;
  wasm_rt_memory_t mem;
  wasm_rt_funcref_table_t tab;
  u32 tempRet0;
  u32 bump;
};

static struct w2c_env g_env;
static w2c_cmg g_cmg;
static int g_ready = 0;
static int g_js_call_count = 0;

// 保留三份内存 blob，方便在自检后把 VM 完整重建回初始状态
static u8 *g_stat = NULL;
static u8 *g_vm = NULL;
static u8 *g_init = NULL;
static int g_statLen = 0, g_vmLen = 0, g_initLen = 0;

static inline u8 *MEM(struct w2c_env *e) { return e->mem.data; }

// ---------------- env 导入实现（与 Node 宿主保持一致） ----------------

u32 *w2c_env_0x5F_table_base(struct w2c_env *e) { return &e->g_table_base; }
u32 *w2c_env_a(struct w2c_env *e) { return &e->g_a; }
u32 *w2c_env_b(struct w2c_env *e) { return &e->g_b; }
u32 *w2c_env_c(struct w2c_env *e) { return &e->g_c; }
u32 *w2c_env_d(struct w2c_env *e) { return &e->g_d; }
wasm_rt_memory_t *w2c_env_memory(struct w2c_env *e) { return &e->mem; }
wasm_rt_funcref_table_t *w2c_env_table(struct w2c_env *e) { return &e->tab; }

u32 w2c_env_e(struct w2c_env *e) { return e->tempRet0; }
void w2c_env_f(struct w2c_env *e, u32 v) { e->tempRet0 = v; }

// emscripten 的 jsCall_* 间接调用；解密路径正常不会用到，记录次数以防万一
static u32 jsCall(struct w2c_env *e, u32 idx) {
  if (g_js_call_count < 5) {
    LOGI("jsCall idx=%u (未实现, 返回0)", idx);
    g_js_call_count++;
  }
  return 0;
}
u32 w2c_env_I(struct w2c_env *e, u32 a, u32 b) { (void)b; return jsCall(e, a); }
void w2c_env_l(struct w2c_env *e, u32 a) { (void)jsCall(e, a); }
void w2c_env_k(struct w2c_env *e, u32 a, u32 b) { (void)b; (void)jsCall(e, a); }
u32 w2c_env_p(struct w2c_env *e, u32 a, u32 b, u32 c) { (void)b; (void)c; return jsCall(e, a); }
u32 w2c_env_n(struct w2c_env *e, u32 a, u32 b, u32 c, u32 d) { (void)b; (void)c; (void)d; return jsCall(e, a); }
void w2c_env_0x24(struct w2c_env *e, u32 a, u32 b, u32 c) { (void)b; (void)c; (void)jsCall(e, a); }
u32 w2c_env_m(struct w2c_env *e, u32 a, u32 b, u32 c, u32 d, u32 f) { (void)b; (void)c; (void)d; (void)f; return jsCall(e, a); }
u32 w2c_env_y(struct w2c_env *e, u32 a, u32 b, f64 c, u32 d, u32 f, u32 g, u32 h) {
  (void)b; (void)c; (void)d; (void)f; (void)g; (void)h; return jsCall(e, a);
}

// 其余 jsCall_* 的 void 版本
void w2c_env_0x5F(struct w2c_env *e, u32 a, u32 b, u32 c, u32 d) { (void)e; (void)a; (void)b; (void)c; (void)d; }
void w2c_env_X(struct w2c_env *e, u32 a, u32 b, u32 c, u32 d, u32 f, u32 g, u32 h) {
  (void)e; (void)a; (void)b; (void)c; (void)d; (void)f; (void)g; (void)h;
}
void w2c_env_Y(struct w2c_env *e, u32 a, u32 b, u32 c, u32 d, u32 f, u32 g) {
  (void)e; (void)a; (void)b; (void)c; (void)d; (void)f; (void)g;
}
void w2c_env_Z(struct w2c_env *e, u32 a, u32 b, u32 c, u32 d, u32 f) {
  (void)e; (void)a; (void)b; (void)c; (void)d; (void)f;
}

// 简单桩：不参与解密
void w2c_env_A(struct w2c_env *e) { (void)e; }
void w2c_env_C(struct w2c_env *e, u32 a) { (void)e; (void)a; }
void w2c_env_F(struct w2c_env *e, u32 a) { (void)e; (void)a; }
void w2c_env_H(struct w2c_env *e, u32 a) { (void)e; (void)a; }
void w2c_env_J(struct w2c_env *e, u32 a, u32 b) { (void)e; (void)a; (void)b; }
void w2c_env_K(struct w2c_env *e, u32 a, u32 b, u32 c) { (void)e; (void)a; (void)b; (void)c; }
void w2c_env_L(struct w2c_env *e, u32 a, u32 b) { (void)e; (void)a; (void)b; }
void w2c_env_M(struct w2c_env *e, u32 a, u32 b, u32 c) { (void)e; (void)a; (void)b; (void)c; }
void w2c_env_N(struct w2c_env *e, u32 a, u32 b, u32 c, u32 d, u32 f) { (void)e; (void)a; (void)b; (void)c; (void)d; (void)f; }
void w2c_env_O(struct w2c_env *e, u32 a, u32 b, u32 c) { (void)e; (void)a; (void)b; (void)c; }
void w2c_env_P(struct w2c_env *e, u32 a, u32 b) { (void)e; (void)a; (void)b; }
void w2c_env_Q(struct w2c_env *e, u32 a, u32 b, u32 c, u32 d, u32 f) { (void)e; (void)a; (void)b; (void)c; (void)d; (void)f; }
void w2c_env_U(struct w2c_env *e, u32 a) { (void)e; (void)a; }
void w2c_env_h(struct w2c_env *e, u32 a, u32 b, u32 c, u32 d, u32 f) { (void)e; (void)a; (void)b; (void)c; (void)d; (void)f; }
void w2c_env_j(struct w2c_env *e) { (void)e; }
void w2c_env_q(struct w2c_env *e) { (void)e; }
void w2c_env_r(struct w2c_env *e, u32 a) { (void)e; (void)a; }
void w2c_env_u(struct w2c_env *e, u32 a, u32 b) { (void)e; (void)a; (void)b; }
void w2c_env_aa(struct w2c_env *e, u32 a) { (void)e; (void)a; }

u32 w2c_env_B(struct w2c_env *e, u32 a, u32 b) { (void)e; (void)a; (void)b; return 0; }
u32 w2c_env_D(struct w2c_env *e, u32 a, u32 b) { (void)e; (void)a; (void)b; return 0; }
u32 w2c_env_E(struct w2c_env *e, u32 a) { (void)e; (void)a; return 0; }
u32 w2c_env_R(struct w2c_env *e, u32 a, u32 b) { (void)e; (void)a; (void)b; return 0xffffffffu; }
u32 w2c_env_S(struct w2c_env *e, u32 a, u32 b) { (void)e; (void)a; (void)b; return 0xffffffffu; }
u32 w2c_env_T(struct w2c_env *e, u32 a, u32 b) { (void)e; (void)a; (void)b; return 0xffffffffu; }
u32 w2c_env_V(struct w2c_env *e) { (void)e; return 0; }
u32 w2c_env_W(struct w2c_env *e, u32 p) { (void)e; return p; }
u32 w2c_env_o(struct w2c_env *e, u32 a) { (void)e; (void)a; return 0; }
u32 w2c_env_s(struct w2c_env *e, u32 a) { (void)e; (void)a; return 0; }
u32 w2c_env_v(struct w2c_env *e) { (void)e; return 1; }
u32 w2c_env_w(struct w2c_env *e) { return (u32)e->mem.size; }
u32 w2c_env_x(struct w2c_env *e, u32 a, u32 b, u32 c) { (void)e; (void)a; (void)b; (void)c; return 0; }

f64 w2c_env_G(struct w2c_env *e, u32 a, u32 b, u32 c) { (void)e; (void)a; (void)b; (void)c; return 0.0; }
f64 w2c_env_i(struct w2c_env *e) {
  (void)e;
  struct timeval tv;
  gettimeofday(&tv, NULL);
  return (f64)tv.tv_sec * 1000.0 + (f64)tv.tv_usec / 1000.0;
}

// emscripten_get_now 风格的毫秒写入
u32 w2c_env_g(struct w2c_env *e, u32 a, u32 b) {
  (void)b;
  struct timeval tv;
  gettimeofday(&tv, NULL);
  u8 *m = MEM(e);
  if (a + 8 <= (u32)e->mem.size) {
    int32_t sec = (int32_t)tv.tv_sec;
    int32_t usec = (int32_t)tv.tv_usec;
    memcpy(m + a, &sec, 4);
    memcpy(m + a + 4, &usec, 4);
  }
  return 0;
}

// memmove(dst, src, n) —— Node 里是 copyWithin
u32 w2c_env_t(struct w2c_env *e, u32 d, u32 s, u32 n) {
  u8 *m = MEM(e);
  if ((u64)d + n <= e->mem.size && (u64)s + n <= e->mem.size) {
    memmove(m + d, m + s, n);
  }
  return d;
}

// asm_const：eval 字符串。解密路径不需要，直接给固定域名。
u32 w2c_env_z(struct w2c_env *e, u32 idx, u32 p) {
  (void)idx;
  char code[256];
  int i = 0;
  u8 *m = MEM(e);
  while (i < 255 && p + i < e->mem.size && m[p + i]) { code[i] = (char)m[p + i]; i++; }
  code[i] = 0;

  const char *val = "";
  if (strstr(code, "host")) val = "www.yangshipin.cn";
  else if (strstr(code, "href")) val = "https://www.yangshipin.cn/tv/home?pid=600098637";
  else if (strstr(code, "protocol")) val = "https:";

  int n = (int)strlen(val) + 1;
  u32 ptr = e->bump;
  e->bump = (e->bump + (u32)n + 15u) & ~15u;
  if ((u64)ptr + n <= e->mem.size) memcpy(m + ptr, val, n);
  return ptr;
}

// ---------------- 初始化 / 解密 ----------------

// 新建一个干净的 VM 实例，并把三份内存 blob 恢复到固定地址
static int build_instance(void) {
  if (g_env.mem.data) wasm_rt_free_memory(&g_env.mem);
  if (g_env.tab.data) wasm_rt_free_funcref_table(&g_env.tab);
  memset(&g_env, 0, sizeof(g_env));
  memset(&g_cmg, 0, sizeof(g_cmg));

  wasm_rt_allocate_memory(&g_env.mem, MEM_PAGES, MEM_MAX, false);
  wasm_rt_allocate_funcref_table(&g_env.tab, TAB_SIZE, 0xffffffffu);
  if (!g_env.mem.data) { LOGE("申请线性内存失败"); return -1; }

  g_env.g_a = ADDR_A;
  g_env.g_b = ADDR_B;
  g_env.g_c = ADDR_C;
  g_env.g_d = ADDR_D;
  g_env.g_table_base = 0;
  g_env.tempRet0 = 0;
  g_env.bump = BUMP_BASE;

  wasm2c_cmg_instantiate(&g_cmg, &g_env);

  u8 *m = g_env.mem.data;
  int sl = g_statLen > ADDR_STATIC_LEN ? ADDR_STATIC_LEN : g_statLen;
  if (sl > 0 && g_stat) memcpy(m + ADDR_STATIC, g_stat, sl);
  if (g_vmLen > 0 && g_vm && (u64)ADDR_D + g_vmLen <= g_env.mem.size) memcpy(m + ADDR_D, g_vm, g_vmLen);
  int il = g_initLen > ADDR_INIT_LEN ? ADDR_INIT_LEN : g_initLen;
  if (il > 0 && g_init) memcpy(m + ADDR_INIT, g_init, il);

  LOGI("VM 实例就绪: 静态%dB 字节码%dB 状态%dB, 内存%uKB",
       sl, g_vmLen, il, (unsigned)(g_env.mem.size >> 10));
  return 0;
}

int ysp_init(const u8 *statBlob, int statLen,
             const u8 *vmBlob, int vmLen,
             const u8 *initBlob, int initLen) {
  if (g_ready) return 0;
  wasm_rt_init();

  g_statLen = statLen; g_vmLen = vmLen; g_initLen = initLen;
  free(g_stat); free(g_vm); free(g_init);
  g_stat = (u8 *)malloc(statLen); g_vm = (u8 *)malloc(vmLen); g_init = (u8 *)malloc(initLen);
  if (!g_stat || !g_vm || !g_init) { LOGE("缓存 blob 失败"); return -1; }
  memcpy(g_stat, statBlob, statLen);
  memcpy(g_vm, vmBlob, vmLen);
  memcpy(g_init, initBlob, initLen);

  if (build_instance() != 0) return -1;
  g_ready = 1;
  return 0;
}

// 自检会推进 VM 内部游标，跑完必须重建实例，否则第一帧会解错
int ysp_reset(void) {
  if (!g_ready) return -1;
  int r = build_instance();
  LOGI("VM 已重置 r=%d", r);
  return r;
}


// 原地解密一个 NAL；返回 VM 的返回值
int ysp_decrypt(u8 *nal, int len) {
  if (!g_ready || len <= 0) return -1;
  // 去掉尾部 00 00 填充（TS stuffing / trailing_zero_8bits），否则会被当成数据多解一块
  int n = len;
  while (n > 2 && nal[n - 1] == 0 && nal[n - 2] == 0) n--;
  // 大 IDR 会超过 scratch 到内存末尾的 64KB；这里按需扩容，避免整帧不解密导致花屏
  if ((u64)SCRATCH_DP + (u64)n > g_env.mem.size) {
    u32 need = (u32)(((u64)SCRATCH_DP + (u64)n + 65535u) >> 16);
    if (need > g_env.mem.max_pages) {
      LOGE("NAL 太大: %d (需要 %u 页, 上限 %u)", n, need, g_env.mem.max_pages);
      return -2;
    }
    u64 old = wasm_rt_grow_memory(&g_env.mem, (u64)need - g_env.mem.pages);
    if (old == UINT64_MAX) {
      LOGE("内存扩容失败: %d", n);
      return -2;
    }
    LOGI("内存扩容 %u -> %u 页 (NAL %d)", (unsigned)old, need, n);
  }
  u8 *m = g_env.mem.data;
  // VM 解完一帧后内部状态会卡住，后续帧不再解密；每帧前恢复三块初始内存
  int sl = g_statLen > ADDR_STATIC_LEN ? ADDR_STATIC_LEN : g_statLen;
  if (sl > 0 && g_stat) memcpy(m + ADDR_STATIC, g_stat, sl);
  if (g_vmLen > 0 && g_vm && (u64)ADDR_D + g_vmLen <= g_env.mem.size) memcpy(m + ADDR_D, g_vm, g_vmLen);
  int il = g_initLen > ADDR_INIT_LEN ? ADDR_INIT_LEN : g_initLen;
  if (il > 0 && g_init) memcpy(m + ADDR_INIT, g_init, il);
  memcpy(m + SCRATCH_DP, nal, n);
  u32 r = w2c_cmg_ma(&g_cmg, ADDR_TAG, SCRATCH_DP, (u32)n, 29);
  memcpy(nal, m + SCRATCH_DP, n);
  return (int)r;
}

// ---------------- JNI ----------------

#ifdef __ANDROID__
JNIEXPORT jint JNICALL
Java_com_video_myvideo_YangshipinNative_nativeInit(JNIEnv *env, jclass clazz,
                                                   jbyteArray stat, jbyteArray vm, jbyteArray init) {
  (void)clazz;
  jsize sl = (*env)->GetArrayLength(env, stat);
  jsize vl = (*env)->GetArrayLength(env, vm);
  jsize il = (*env)->GetArrayLength(env, init);
  u8 *sb = (u8 *)malloc(sl), *vb = (u8 *)malloc(vl), *ib = (u8 *)malloc(il);
  if (!sb || !vb || !ib) { free(sb); free(vb); free(ib); return -3; }
  (*env)->GetByteArrayRegion(env, stat, 0, sl, (jbyte *)sb);
  (*env)->GetByteArrayRegion(env, vm, 0, vl, (jbyte *)vb);
  (*env)->GetByteArrayRegion(env, init, 0, il, (jbyte *)ib);
  LOCK();
  int r = ysp_init(sb, sl, vb, vl, ib, il);
  UNLOCK();
  free(sb); free(vb); free(ib);
  return r;
}

JNIEXPORT jint JNICALL
Java_com_video_myvideo_YangshipinNative_nativeReset(JNIEnv *env, jclass clazz) {
  (void)env; (void)clazz;
  LOCK();
  int r = ysp_reset();
  UNLOCK();
  return r;
}

JNIEXPORT jint JNICALL
Java_com_video_myvideo_YangshipinNative_nativeDecrypt(JNIEnv *env, jclass clazz,
                                                      jbyteArray nal, jint len) {
  (void)clazz;
  jsize al = (*env)->GetArrayLength(env, nal);
  if (len <= 0 || len > al) return -4;
  u8 *buf = (u8 *)malloc(len);
  if (!buf) return -5;
  (*env)->GetByteArrayRegion(env, nal, 0, len, (jbyte *)buf);
  LOCK();
  int r = ysp_decrypt(buf, len);
  UNLOCK();
  if (r >= 0) (*env)->SetByteArrayRegion(env, nal, 0, len, (jbyte *)buf);
  free(buf);
  return r;
}
#endif

