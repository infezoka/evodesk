// EvoInject - минимальный ptrace-инжектор (arm32/arm64).
// Использование: EvoInject <pid> <path-to-so>
// Запускать от root (на F512/F515 под Enforcing может понадобиться короткое
// permissive-окно на attach/dlopen; после инъекции SELinux возвращается в Enforcing).
//
// Последняя строка stderr - итог: "INJECT_OK" или "INJECT_FAIL stage=<этап> <подробности>".
// Код возврата: 2 usage, 3 lib (процесс не тронут), 4 attach, 5 regs, 6 path, 7 dlopen, 8 call, 9 died.
// При любом отказе регистры процесса возвращены, сигнал сбоя нашего вызова ему не передаётся.
#define _GNU_SOURCE
#include <dlfcn.h>
#include <elf.h>
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ptrace.h>
#include <sys/syscall.h>
#include <sys/types.h>
#include <sys/uio.h>
#include <sys/wait.h>
#include <unistd.h>

#include "EvoMaps.h"

// Имена в bionic; тест на ПК подставляет свои.
#ifndef EVO_LIBC
#define EVO_LIBC "/libc.so"
#define EVO_LIBDL "/libdl.so"
#endif

enum { E_USAGE = 2, E_LIB = 3, E_ATTACH = 4, E_REGS = 5, E_PATH = 6, E_DLOPEN = 7, E_CALL = 8, E_DIED = 9 };

#if defined(__arm__)
struct regs { uint32_t r[18]; }; // r0-r15, cpsr, orig_r0
struct fpregs { uint64_t d[32]; uint32_t fpscr; };
#define FP_SET 0x400 // NT_ARM_VFP
#define ARM_PC 15
#define ARM_LR 14
#define ARM_SP 13
#define ARM_CPSR 16
#define ARM_TBIT (1u << 5)
#elif defined(__aarch64__)
struct regs { uint64_t regs[31]; uint64_t sp; uint64_t pc; uint64_t pstate; };
struct fpregs { __uint128_t v[32]; uint32_t fpsr, fpcr, pad[2]; };
#define FP_SET 2 // NT_FPREGSET
#else
#error "only arm32/arm64"
#endif

static pid_t g_pid;
/** Адреса в цели; проверены до attach. */
static uintptr_t g_dlopen, g_dlerror;
#if defined(__aarch64__)
static uintptr_t g_syscall;
#endif
/** Почему не удался последний вызов в цели: сигнал или -1, если процесс завершился. */
static int g_sig = 0;
/** Чужие сигналы, пришедшие во время наших вызовов: вернём процессу после detach. */
static int g_later[16];
static int g_nlater = 0;

static int fail(int code, const char *stage, const char *fmt, ...) {
    char b[400];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(b, sizeof(b), fmt, ap);
    va_end(ap);
    for (char *p = b; *p; p++) if (*p == '\n' || *p == '\r') *p = ' ';
    fprintf(stderr, "INJECT_FAIL stage=%s %s\n", code == E_DIED ? "died" : stage, b);
    return code;
}

/** Весь maps в памяти; размер у больших процессов - сотни килобайт. NULL - не прочитан. */
static char *read_maps(pid_t pid) {
    char path[64];
    if (pid == 0) snprintf(path, sizeof(path), "/proc/self/maps");
    else snprintf(path, sizeof(path), "/proc/%d/maps", (int)pid);
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return NULL;
    size_t cap = 256 * 1024, n = 0;
    char *buf = (char *)malloc(cap);
    while (buf) {
        if (n + 4096 > cap) {
            char *b = cap < 32u * 1024 * 1024 ? (char *)realloc(buf, cap * 2) : NULL;
            if (!b) break;
            buf = b;
            cap *= 2;
        }
        ssize_t r = read(fd, buf + n, cap - n - 1);
        if (r <= 0) break;
        n += (size_t)r;
    }
    close(fd);
    if (buf) buf[n] = 0;
    return buf;
}

static int mem_read(uintptr_t addr, void *out, size_t len) {
    unsigned char *dst = (unsigned char *)out;
    size_t i = 0;
    while (i < len) {
        uintptr_t a = (addr + i) & ~(uintptr_t)(sizeof(long) - 1);
        size_t skip = (addr + i) - a;
        errno = 0;
        long w = ptrace(PTRACE_PEEKDATA, g_pid, (void *)a, NULL);
        if (w == -1 && errno) return -1;
        unsigned char *wp = (unsigned char *)&w;
        for (size_t j = skip; j < sizeof(long) && i < len; j++, i++) dst[i] = wp[j];
    }
    return 0;
}

static int mem_write(uintptr_t addr, const void *in, size_t len) {
    const unsigned char *src = (const unsigned char *)in;
    size_t i = 0;
    while (i < len) {
        uintptr_t a = (addr + i) & ~(uintptr_t)(sizeof(long) - 1);
        size_t skip = (addr + i) - a;
        errno = 0;
        long w = ptrace(PTRACE_PEEKDATA, g_pid, (void *)a, NULL);
        if (w == -1 && errno) return -1;
        unsigned char *wp = (unsigned char *)&w;
        for (size_t j = skip; j < sizeof(long) && i < len; j++, i++) wp[j] = src[i];
        if (ptrace(PTRACE_POKEDATA, g_pid, (void *)a, (void *)w) == -1) return -1;
    }
    return 0;
}

static int get_regs(struct regs *r) {
    struct iovec io = { .iov_base = r, .iov_len = sizeof(*r) };
    return (int)ptrace(PTRACE_GETREGSET, g_pid, (void *)1 /*NT_PRSTATUS*/, &io);
}

static int set_regs(struct regs *r) {
    struct iovec io = { .iov_base = r, .iov_len = sizeof(*r) };
    return (int)ptrace(PTRACE_SETREGSET, g_pid, (void *)1, &io);
}

/**
 * Регистры с плавающей точкой: ядро возвращает их только вокруг своих вызовов, а dlopen их портит. Процесс, застигнутый
 * посреди вычислений (рисование, анимация), продолжал бы с чужими числами. *len - сколько отдало ядро; 0 - не прочитаны.
 */
static void fp_save(struct fpregs *f, size_t *len) {
    struct iovec io = { .iov_base = f, .iov_len = sizeof(*f) };
    *len = ptrace(PTRACE_GETREGSET, g_pid, (void *)FP_SET, &io) == 0 ? io.iov_len : 0;
}

static void fp_restore(struct fpregs *f, size_t len) {
    struct iovec io = { .iov_base = f, .iov_len = len };
    if (len && ptrace(PTRACE_SETREGSET, g_pid, (void *)FP_SET, &io) != 0) fprintf(stderr, "fp regs not restored errno=%d\n", errno);
}

/** Отложить чужой сигнал. SIGSTOP не возвращаем: это мог быть наш же от attach, и процесс замер бы навсегда. */
static void later(int sig) {
    fprintf(stderr, "signal %d deferred\n", sig);
    if (sig != SIGSTOP && g_nlater < (int)(sizeof(g_later) / sizeof(g_later[0]))) g_later[g_nlater++] = sig;
}

/**
 * Продолжить цель запросом [req] до остановки SIGTRAP. 0 - дошла; иначе g_sig: сигнал сбоя или -1 (процесса нет).
 * Посторонний сигнал откладываем: раньше он принимался за конец вызова.
 */
static int run_to_trap(int req) {
    for (;;) {
        int st = 0;
        if (ptrace(req, g_pid, NULL, NULL) != 0 || waitpid(g_pid, &st, 0) < 0 || !WIFSTOPPED(st)) {
            g_sig = -1;
            return -1;
        }
        int sig = WSTOPSIG(st);
        if (sig == SIGTRAP) return 0;
        if (sig == SIGSEGV || sig == SIGBUS || sig == SIGILL || sig == SIGABRT || sig == SIGFPE || sig == SIGSYS) {
            g_sig = sig;
            return -1;
        }
        later(sig);
    }
}

static void detach(void) {
    ptrace(PTRACE_DETACH, g_pid, NULL, NULL);
    for (int i = 0; i < g_nlater; i++) syscall(SYS_tgkill, g_pid, g_pid, g_later[i]);
}

static const char *sig_text(char *b, size_t n) {
    if (g_sig < 0) snprintf(b, n, "process is gone");
    else snprintf(b, n, "signal=%d", g_sig);
    return b;
}

#if defined(__aarch64__)
/** Удалённый syscall через PTRACE_SYSCALL: без патча кода и без breakpoint. 0 - выполнен, результат ядра в *res. */
static int remote_syscall(long nr, uintptr_t a0, uintptr_t a1, uintptr_t a2, uintptr_t a3, uintptr_t a4, uintptr_t a5,
                          intptr_t *res) {
    struct regs saved, r;
    if (get_regs(&saved) != 0) { g_sig = -1; return -1; }
    r = saved;
    r.regs[0] = (uint64_t)nr;
    r.regs[1] = a0; r.regs[2] = a1; r.regs[3] = a2;
    r.regs[4] = a3; r.regs[5] = a4; r.regs[6] = a5;
    r.pc = g_syscall;
    if (set_regs(&r) != 0) { g_sig = -1; return -1; }
    // Вход в syscall, затем выход из него.
    int rc = run_to_trap(PTRACE_SYSCALL);
    if (rc == 0) rc = run_to_trap(PTRACE_SYSCALL);
    if (rc == 0 && get_regs(&r) != 0) { g_sig = -1; rc = -1; }
    if (rc == 0) *res = (intptr_t)r.regs[0];
    set_regs(&saved);
    fprintf(stderr, "remote_syscall nr=%ld fn=%lx -> %s%lx\n", nr, (unsigned long)g_syscall,
            rc == 0 ? "" : "failed sig=", rc == 0 ? (unsigned long)*res : (unsigned long)g_sig);
    return rc;
}

/** Ядро возвращает ошибку как -errno. */
static int sys_error(intptr_t r) { return r < 0 && r >= -4095; }
#endif

#if defined(__arm__)
/** Вызвать функцию цели. 0 - вернулась, результат в *res. */
static int remote_call(uintptr_t fn, uintptr_t a0, uintptr_t a1, uintptr_t *res) {
    struct regs saved, r;
    if (get_regs(&saved) != 0) { g_sig = -1; return -1; }
    uintptr_t orig_pc = saved.r[ARM_PC];
    int thumb = (saved.r[ARM_CPSR] & ARM_TBIT) != 0;
    uint32_t oldword = 0;
    if (mem_read(orig_pc & ~3u, &oldword, 4) != 0) { perror("read bp"); return -1; }
    uint32_t newword = 0xE1200070u; // ARM BKPT #0
    if (thumb) {
        uint32_t shifted = (uint32_t)((orig_pc & 2) ? 16 : 0);
        newword = (oldword & ~(0xFFFFu << shifted)) | (0xBE00u << shifted); // Thumb BKPT #0
    }
    if (mem_write(orig_pc & ~3u, &newword, 4) != 0) { perror("write bp"); return -1; }
    r = saved;
    r.r[0] = a0;
    r.r[1] = a1;
    r.r[ARM_LR] = orig_pc | (thumb ? 1u : 0u);
    r.r[ARM_PC] = fn & ~1u;
    if (fn & 1u) r.r[ARM_CPSR] |= ARM_TBIT;
    else r.r[ARM_CPSR] &= ~ARM_TBIT;
    int rc = set_regs(&r);
    if (rc == 0) rc = run_to_trap(PTRACE_CONT);
    if (rc == 0 && (rc = get_regs(&r)) == 0) *res = r.r[0];
    mem_write(orig_pc & ~3u, &oldword, 4);
    set_regs(&saved);
    return rc;
}
#else
/** Вызвать функцию цели; возврат - на [tramp] с BRK. 0 - вернулась, результат в *res. */
static uintptr_t g_tramp = 0;
static int remote_call(uintptr_t fn, uintptr_t a0, uintptr_t a1, uintptr_t *res) {
    struct regs saved, r;
    if (get_regs(&saved) != 0) { g_sig = -1; return -1; }
    r = saved;
    r.regs[0] = a0;
    r.regs[1] = a1;
    r.regs[30] = g_tramp;
    r.pc = fn;
    int rc = set_regs(&r);
    if (rc == 0) rc = run_to_trap(PTRACE_CONT);
    if (rc == 0 && (rc = get_regs(&r)) == 0) *res = r.regs[0];
    set_regs(&saved);
    return rc;
}
#endif

#if defined(__arm__)
// Найти адрес в стеке цели для временной строки: глубоко под sp, dlopen не должен её затереть.
static uintptr_t stack_scratch(const char *maps, uintptr_t sp) {
    const uintptr_t depth = 0x10000;
    uintptr_t want = sp > depth ? sp - depth : sp;
    struct evo_map m;
    while (evo_map_next(&maps, &m)) {
        if (!strchr(m.perms, 'w') || sp < m.start || sp >= m.end) continue;
        uintptr_t lo = m.start + 0x100, hi = m.end - 0x100;
        if (want < lo) want = lo;
        if (want > hi) want = hi;
        break;
    }
    return want & ~(uintptr_t)7;
}
#endif

/** Адрес функции [name] библиотеки [needle] в цели; 0 - нет, причина уже напечатана. */
static uintptr_t resolve(const char *own, const char *maps, const char *needle, const char *name) {
    struct evo_lib o = evo_find_lib(own, needle), t = evo_find_lib(maps, needle);
    void *fn = dlsym(RTLD_DEFAULT, name);
    if (!o.base || !fn) { fail(E_LIB, "lib", "own %s %s not found", needle, name); return 0; }
    if (!t.base) { fail(E_LIB, "lib", "target %s has no code copies=%d", needle, t.copies); return 0; }
    uintptr_t addr = t.base + ((uintptr_t)fn - o.base);
    fprintf(stderr, "%s own=%lx target=%lx copies=%d %s=%lx\n", needle, (unsigned long)o.base, (unsigned long)t.base,
            t.copies, name, (unsigned long)addr);
    if (!evo_is_exec(maps, addr & ~(uintptr_t)1)) { fail(E_LIB, "lib", "%s in %s is not executable", name, needle); return 0; }
    return addr;
}

static int tracer_of(pid_t pid) {
    char p[64], b[2048];
    snprintf(p, sizeof(p), "/proc/%d/status", (int)pid);
    int fd = open(p, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return -1;
    ssize_t n = read(fd, b, sizeof(b) - 1);
    close(fd);
    if (n <= 0) return -1;
    b[n] = 0;
    char *t = strstr(b, "TracerPid:");
    return t ? atoi(t + 10) : -1;
}

/** Всё, что делается между attach и detach. */
static int inject(const char *so) {
    char st[40];
    struct regs regs;
    if (get_regs(&regs) != 0) return fail(E_REGS, "regs", "errno=%d", errno);
    size_t sl = strlen(so) + 1;
    int code = 0;
    uintptr_t handle = 0;
#if defined(__arm__)
    char *maps = read_maps(g_pid);
    uintptr_t scratch = stack_scratch(maps ? maps : "", regs.r[ARM_SP]);
    free(maps);
#else
    // Путь .so и точка возврата - на отдельных страницах цели, а не на её стеке.
    uintptr_t pg = (uintptr_t)sysconf(_SC_PAGESIZE);
    intptr_t page = 0, r = 0;
    if (remote_syscall(222 /*mmap*/, 0, pg * 2, 3 /*RW*/, 0x22 /*PRIVATE|ANON*/, (uintptr_t)-1, 0, &page) != 0)
        return fail(g_sig < 0 ? E_DIED : E_CALL, "call", "mmap %s", sig_text(st, sizeof(st)));
    if (sys_error(page) || !page) return fail(E_CALL, "call", "mmap errno=%d", (int)-page);
    uintptr_t scratch = (uintptr_t)page;
    g_tramp = scratch + pg;
    uint32_t brk = 0xD4200000u; // BRK #0
    if (mem_write(g_tramp, &brk, 4) != 0) {
        code = fail(E_PATH, "path", "trampoline errno=%d", errno);
        goto done;
    }
    // Не дали RX (SELinux) - узнаём до вызова: возвращаться было бы некуда.
    if (remote_syscall(226 /*mprotect*/, g_tramp, pg, 5 /*RX*/, 0, 0, 0, &r) != 0) {
        code = fail(g_sig < 0 ? E_DIED : E_CALL, "call", "mprotect %s", sig_text(st, sizeof(st)));
        goto done;
    }
    if (r != 0) {
        code = fail(E_CALL, "call", "mprotect errno=%d", (int)-r);
        goto done;
    }
#endif
    if (mem_write(scratch, so, sl) != 0) {
        code = fail(E_PATH, "path", "errno=%d", errno);
        goto done;
    }
    if (remote_call(g_dlopen, scratch, 2 /*RTLD_NOW*/, &handle) != 0) {
        code = fail(g_sig < 0 ? E_DIED : E_CALL, "call", "dlopen %s", sig_text(st, sizeof(st)));
        goto done;
    }
    fprintf(stderr, "dlopen(%s) -> %lx\n", so, (unsigned long)handle);
    if (!handle) {
        char why[240] = "no dlerror";
        uintptr_t s = 0;
        if (g_dlerror && remote_call(g_dlerror, 0, 0, &s) == 0 && s) {
            size_t i = 0;
            for (; i < sizeof(why) - 1 && mem_read(s + i, &why[i], 1) == 0 && why[i]; i++) {}
            why[i] = 0;
        }
        code = fail(E_DLOPEN, "dlopen", "%s", why);
    }
done:
#if defined(__aarch64__)
    if (code != E_DIED) remote_syscall(215 /*munmap*/, scratch, pg * 2, 0, 0, 0, 0, &r);
#endif
    return code;
}

int main(int argc, char **argv) {
    if (argc < 3) return fail(E_USAGE, "usage", "%s <pid> <so-path>", argv[0]);
    g_pid = (pid_t)atoi(argv[1]);
    const char *so = argv[2];
    if (g_pid <= 0 || strlen(so) >= 256) return fail(E_USAGE, "usage", "bad arguments");

    // Все адреса - до attach: не сошлось - процесс не тронут вовсе.
    char *own = read_maps(0), *maps = read_maps(g_pid);
    if (!own || !maps || !*maps) return fail(E_LIB, "lib", "maps not read errno=%d", errno);
#if defined(__aarch64__)
    if (!(g_syscall = resolve(own, maps, EVO_LIBC, "syscall"))) return E_LIB;
#endif
    if (!(g_dlopen = resolve(own, maps, EVO_LIBDL, "dlopen"))) return E_LIB;
    g_dlerror = resolve(own, maps, EVO_LIBDL, "dlerror");
    free(own);
    free(maps);

    if (ptrace(PTRACE_ATTACH, g_pid, NULL, NULL) != 0) {
        int e = errno;
        return fail(E_ATTACH, "attach", "errno=%d tracer=%d", e, tracer_of(g_pid));
    }
    // Ждём именно SIGSTOP от attach: другой сигнал мог прийти раньше него.
    for (;;) {
        int st = 0;
        if (waitpid(g_pid, &st, 0) < 0 || !WIFSTOPPED(st)) return fail(E_ATTACH, "attach", "not stopped status=%x", st);
        if (WSTOPSIG(st) == SIGSTOP) break;
        later(WSTOPSIG(st));
        ptrace(PTRACE_CONT, g_pid, NULL, NULL);
    }

    struct fpregs fp;
    size_t fpl = 0;
    fp_save(&fp, &fpl);
    int code = inject(so);
    if (code != E_DIED) fp_restore(&fp, fpl);
    detach();
    if (code == 0) fprintf(stderr, "INJECT_OK\n");
    return code;
}
