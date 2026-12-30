// EvoDialHook - мини-хук для com.seres.dialer (arm32): подменяет номер до отправки
// в телефон, перехватывая android::Parcel::writeString16(const char16_t*, size_t)
// через GOT в libandroid_runtime.so.
#define _GNU_SOURCE
#include <dlfcn.h>
#include <elf.h>
#include <errno.h>
#include <fcntl.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/types.h>
#include <unistd.h>
#include <android/log.h>

#define TAG "EvoDialHook"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)

static int (*orig_write16)(void *self, const uint16_t *str, uint32_t len);
static int logfd = -1;
static int flagfd = -1;

static int hook_enabled(void) {
    if (flagfd < 0) return 1;
    char b[4];
    memset(b, 0, sizeof(b));
    ssize_t n = pread(flagfd, b, sizeof(b) - 1, 0);
    if (n <= 0) return 0;
    return b[0] == '1';
}

static void logline(const char *msg) {
    if (logfd >= 0) {
        (void)!write(logfd, msg, strlen(msg));
        (void)!write(logfd, "\n", 1);
    }
    LOGI("%s", msg);
}

static int fix_number(const uint16_t *src, uint32_t len, uint16_t *dst, uint32_t *out_len) {
    if (!src || !len || len > 40) return 0;
    // trim spaces
    uint32_t a = 0, b = len;
    while (a < b && (src[a] == ' ' || src[a] == '\t')) a++;
    while (b > a && (src[b - 1] == ' ' || src[b - 1] == '\t')) b--;
    if (a >= b) return 0;
    if (src[a] == '+') return 0;
    uint16_t digits[32];
    uint32_t n = 0;
    for (uint32_t i = a; i < b; i++) {
        uint16_t c = src[i];
        if (c == ' ' || c == '-' || c == '(' || c == ')' || c == '.') continue;
        if (c < '0' || c > '9') return 0;
        if (n >= 32) return 0;
        digits[n++] = c;
    }
    if (n == 0) return 0;
    uint32_t pos = 0;
    if (n == 11 && digits[0] == '8') {
        dst[pos++] = '+'; dst[pos++] = '7';
        for (uint32_t i = 1; i < n; i++) dst[pos++] = digits[i];
    } else if (n == 10 && digits[0] == '9') {
        dst[pos++] = '+'; dst[pos++] = '7';
        for (uint32_t i = 0; i < n; i++) dst[pos++] = digits[i];
    } else if (n >= 11 && n <= 15 && digits[0] != '0' && digits[0] != '8') {
        dst[pos++] = '+';
        for (uint32_t i = 0; i < n; i++) dst[pos++] = digits[i];
    } else {
        return 0;
    }
    *out_len = pos;
    return 1;
}

static int hook_write16(void *self, const uint16_t *str, uint32_t len) {
    if (!hook_enabled()) return orig_write16(self, str, len);
    uint16_t fixed[64];
    uint32_t flen = 0;
    if (fix_number(str, len, fixed, &flen)) {
        char b[96];
        snprintf(b, sizeof(b), "dial number fixed: len %u -> %u", (unsigned)len, (unsigned)flen);
        logline(b);
        return orig_write16(self, fixed, flen);
    }
    return orig_write16(self, str, len);
}

static uintptr_t find_base(const char *needle) {
    FILE *f = fopen("/proc/self/maps", "r");
    if (!f) return 0;
    char line[1024];
    uintptr_t base = 0;
    while (fgets(line, sizeof(line), f)) {
        unsigned long start = 0, end = 0, off = 0;
        char perms[8] = {0}, path[512] = {0};
        if (sscanf(line, "%lx-%lx %7s %lx %*s %*s %511[^\n]", &start, &end, perms, &off, path) >= 4) {
            char *p = path;
            while (*p == ' ') p++;
            size_t pl = strlen(p), nl = strlen(needle);
            if (pl >= nl && strcmp(p + pl - nl, needle) == 0) {
                base = (uintptr_t)(start - off);
                break;
            }
        }
    }
    fclose(f);
    return base;
}

static uint32_t elf32_symbol(const char *file, const char *name) {
    int fd = open(file, O_RDONLY);
    if (fd < 0) return 0;
    off_t sz = lseek(fd, 0, SEEK_END);
    if (sz <= 0 || sz > 64 * 1024 * 1024) { close(fd); return 0; }
    lseek(fd, 0, SEEK_SET);
    uint8_t *buf = (uint8_t *)mmap(NULL, (size_t)sz, PROT_READ, MAP_PRIVATE, fd, 0);
    close(fd);
    if (buf == MAP_FAILED) return 0;
    uint32_t result = 0;
    const Elf32_Ehdr *eh = (const Elf32_Ehdr *)buf;
    if (memcmp(eh->e_ident, ELFMAG, SELFMAG) == 0 && eh->e_ident[EI_CLASS] == ELFCLASS32) {
        const Elf32_Shdr *sh = (const Elf32_Shdr *)(buf + eh->e_shoff);
        for (int i = 0; i < eh->e_shnum && !result; i++) {
            if (sh[i].sh_type != SHT_DYNSYM) continue;
            if (sh[i].sh_link >= eh->e_shnum) continue;
            const Elf32_Shdr *strsh = &sh[sh[i].sh_link];
            const char *strtab = (const char *)(buf + strsh->sh_offset);
            const Elf32_Sym *syms = (const Elf32_Sym *)(buf + sh[i].sh_offset);
            size_t count = sh[i].sh_size / sizeof(Elf32_Sym);
            for (size_t j = 0; j < count; j++) {
                if (syms[j].st_name && strcmp(strtab + syms[j].st_name, name) == 0) {
                    result = syms[j].st_value;
                    break;
                }
            }
        }
    }
    munmap(buf, (size_t)sz);
    return result;
}

static int patch_got(uintptr_t lib_base, uintptr_t old_val, uintptr_t new_val) {
    // Ищем указатель на old_val в r--/rw- mapping'ах libandroid_runtime.
    FILE *f = fopen("/proc/self/maps", "r");
    if (!f) return 0;
    char line[1024];
    long page = sysconf(_SC_PAGESIZE);
    int patched = 0;
    while (fgets(line, sizeof(line), f)) {
        unsigned long start = 0, end = 0, off = 0;
        char perms[8] = {0}, path[512] = {0};
        if (sscanf(line, "%lx-%lx %7s %lx %*s %*s %511[^\n]", &start, &end, perms, &off, path) < 4) continue;
        if (!(strstr(path, "libandroid_runtime.so"))) continue;
        if (strchr(perms, 'r') == NULL) continue;
        if (strchr(perms, 'w') == NULL && strchr(perms, '-') == NULL) continue;
        // Пропускаем исполняемые сегменты (там не GOT).
        if (strchr(perms, 'x') != NULL) continue;
        uintptr_t a = (uintptr_t)start;
        uintptr_t e = (uintptr_t)end;
        for (uintptr_t p = a; p + sizeof(uint32_t) <= e; p += sizeof(uint32_t)) {
            uint32_t v;
            memcpy(&v, (void *)p, sizeof(v));
            if ((uintptr_t)(v & ~1u) == (old_val & ~1u)) {
                // Снимаем PROT_READ на страницу, пишем, возвращаем.
                uintptr_t pg = p & ~(uintptr_t)(page - 1);
                int can_write = strchr(perms, 'w') != NULL;
                if (!can_write) mprotect((void *)pg, (size_t)page, PROT_READ | PROT_WRITE);
                uint32_t nv = (uint32_t)new_val;
                memcpy((void *)p, &nv, sizeof(nv));
                if (!can_write) mprotect((void *)pg, (size_t)page, PROT_READ);
                patched++;
                LOGI("GOT patched at %lx", (unsigned long)p);
            }
        }
    }
    fclose(f);
    return patched;
}

__attribute__((constructor)) static void evo_init(void) {
    logfd = open("/data/local/tmp/evodeck/logs/dialhook.log", O_WRONLY | O_CREAT | O_APPEND, 0666);
    flagfd = open("/data/local/tmp/evodeck/run/dialplus.on", O_RDONLY);
    char b[256];
    uintptr_t binder = find_base("/libbinder.so");
    uintptr_t runtime = find_base("/libandroid_runtime.so");
    snprintf(b, sizeof(b), "init binder=%lx runtime=%lx flagfd=%d", (unsigned long)binder,
             (unsigned long)runtime, flagfd);
    logline(b);
    const char *sym = "_ZN7android6Parcel13writeString16EPKDsj";
    uint32_t off = elf32_symbol("/system/lib/libbinder.so", sym);
    if (!off) {
        void *p = dlsym(RTLD_DEFAULT, sym);
        snprintf(b, sizeof(b), "dlsym %s -> %p", sym, p);
        logline(b);
        if (p) off = (uint32_t)((uintptr_t)p - binder);
    }
    snprintf(b, sizeof(b), "writeString16 off=%x", (unsigned)off);
    logline(b);
    if (!binder || !off || !runtime) return;
    uintptr_t target = binder + off;
    orig_write16 = (int (*)(void *, const uint16_t *, uint32_t))target;
    int n = patch_got(runtime, target, (uintptr_t)&hook_write16);
    snprintf(b, sizeof(b), "patch_got count=%d target=%lx hook=%lx", n,
             (unsigned long)target, (unsigned long)&hook_write16);
    logline(b);
}
