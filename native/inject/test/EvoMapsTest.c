// Проверка EvoMaps.h без машины: cc -Wall -o /tmp/t native/inject/test/EvoMapsTest.c && /tmp/t   (Linux, x86_64 или arm64)
#include <stdio.h>

#include "../EvoMaps.h"

#define LIBC "/apex/com.android.runtime/lib64/bionic/libc.so\n"
#define REAL \
    "77e5911000-77e5953000 r--p 00000000 07:58 31 " LIBC \
    "77e5953000-77e59db000 --xp 00042000 07:58 31 " LIBC \
    "77e59db000-77e59e0000 r--p 000ca000 07:58 31 " LIBC
#define DATA_LOW "7320bee000-7320cdd000 r--p 00000000 07:58 31 " LIBC
#define DATA_HIGH "77f0000000-77f00ef000 r--p 00000000 07:58 31 " LIBC
#define OTHER "7321000000-7321001000 r-xp 00000000 fe:00 9  /data/app/x/lib/arm64/notlibc.so.bak\n7322000000-7322001000 rw-p 00000000 00:00 0\n"

static int bad;

static void check(const char *what, const char *maps, uintptr_t base, int copies) {
    struct evo_lib r = evo_find_lib(maps, "/libc.so");
    int ok = r.base == base && r.copies == copies;
    printf("%s %s base=%lx copies=%d\n", ok ? "ok  " : "FAIL", what, (unsigned long)r.base, r.copies);
    if (!ok) bad = 1;
}

int main(void) {
    const uintptr_t real = 0x77e5911000;
    check("одна копия", OTHER REAL, real, 0);
    check("копия для чтения ниже (rc=6, 26.12.2026)", DATA_LOW OTHER REAL, real, 1);
    check("две копии подряд", DATA_LOW DATA_LOW REAL, real, 2);
    check("копия выше", REAL DATA_HIGH, real, 0);
    check("только копия без кода", DATA_LOW OTHER, 0, 1);
    check("библиотеки нет", OTHER, 0, 0);
    check("один сегмент r-xp", "7000000000-7000100000 r-xp 00000000 07:58 31 " LIBC, 0x7000000000, 0);
    if (!evo_is_exec(DATA_LOW REAL, 0x77e59174b0 + 0x42000) || evo_is_exec(DATA_LOW REAL, 0x7320c234b0) ||
        evo_is_exec(DATA_LOW REAL, 0x1000)) { printf("FAIL evo_is_exec\n"); bad = 1; }
    printf(bad ? "FAIL\n" : "OK\n");
    return bad;
}
