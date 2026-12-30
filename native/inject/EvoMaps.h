// Разбор /proc/<pid>/maps для EvoInject. Отдельно от ptrace, чтобы проверять на ПК (native/inject/test).
#pragma once
#include <stdint.h>
#include <stdio.h>
#include <string.h>

struct evo_lib {
    uintptr_t base;   // адрес начала файла (сегмент со смещением 0)
    int copies;       // сколько отображений того же имени пропущено: файл прочитан как данные, кода в нём нет
};

struct evo_map { uintptr_t start, end, off; char perms[8]; char path[512]; };

/** Строка maps по указателю *p; 0 - строки кончились. Текст не меняется. */
static int evo_map_next(const char **p, struct evo_map *m) {
    while (**p) {
        const char *s = *p, *nl = strchr(s, '\n');
        size_t n = nl ? (size_t)(nl - s) : strlen(s);
        *p = nl ? nl + 1 : s + n;
        char line[768];
        if (n >= sizeof(line)) n = sizeof(line) - 1;
        memcpy(line, s, n);
        line[n] = 0;
        unsigned long a = 0, b = 0, o = 0;
        m->path[0] = 0;
        m->perms[0] = 0;
        if (sscanf(line, "%lx-%lx %7s %lx %*s %*s %511[^\n]", &a, &b, m->perms, &o, m->path) < 4) continue;
        m->start = a;
        m->end = b;
        m->off = o;
        return 1;
    }
    return 0;
}

/**
 * Библиотека, чей путь кончается на [needle] ("/libc.so"). Берём ту копию, у которой есть исполняемый сегмент: процесс
 * может держать тот же файл ещё и открытым на чтение (разбор ELF при записи стека), и такая копия обычно лежит ниже
 * настоящей. До 26.12.2026 брали первую попавшуюся, и вызов уходил в неисполняемую память.
 */
static struct evo_lib evo_find_lib(const char *maps, const char *needle) {
    struct evo_lib r = { 0, 0 };
    struct evo_map m;
    uintptr_t zero = 0;
    size_t nl = strlen(needle);
    while (evo_map_next(&maps, &m)) {
        size_t pl = strlen(m.path);
        if (pl < nl || strcmp(m.path + pl - nl, needle) != 0) continue;
        if (m.off == 0) {
            if (zero) r.copies++;
            zero = m.start;
        }
        if (zero && strchr(m.perms, 'x')) {
            r.base = zero;
            return r;
        }
    }
    if (zero) r.copies++;
    return r;
}

/** Можно ли выполнять код по адресу [addr]. */
static int evo_is_exec(const char *maps, uintptr_t addr) {
    struct evo_map m;
    while (evo_map_next(&maps, &m))
        if (addr >= m.start && addr < m.end) return strchr(m.perms, 'x') != NULL;
    return 0;
}
