"""Имена vendor-свойств CarProperty из SeresPublicAdapter.apk (только чтение файлов).

Класс vendor.ts.automotive.vehicle.V1_0.VendorProperty хранит имена как static final int;
их значения лежат в static_values класса dex. Скрипт сопоставляет имя и ID и, если дан
дамп `EvoCar dump`, добавляет access/тип/значение с машины.

    py -I scripts/vendor-prop-names.py recon/projection/apk/SeresPublicAdapter.apk \
        recon/mode/baseline-20261206-0930.txt > recon/vendor-property-names.txt

Проверка 06.12.2026: 1325 из 1325 ID дампа получили имя; смысл подтверждён независимо
(VCU_GEAR = 0x21400149, BMS_SOC = 0x21600102, VCU_BRAKEPEDALSTATE = 0x21400143).
"""
import re
import struct
import sys
import zipfile

CLASS = 'Lvendor/ts/automotive/vehicle/V1_0/VendorProperty;'


def uleb(b, p):
    r = s = 0
    while True:
        x = b[p]
        p += 1
        r |= (x & 0x7F) << s
        s += 7
        if x < 0x80:
            return r, p


def names_from_dex(b):
    u = lambda o: struct.unpack_from('<I', b, o)[0]
    sid_o, tid_o, fid_o = u(0x3C), u(0x44), u(0x54)
    cd_n, cd_o = u(0x60), u(0x64)

    def string(i):
        l, p = uleb(b, u(sid_o + 4 * i))
        return b[p:b.index(b'\0', p)].decode('utf-8', 'replace')

    def tname(i):
        return string(u(tid_o + 4 * i))

    out = {}
    for ci in range(cd_n):
        cls, _, _, _, _, _, cdata, sval = struct.unpack_from('<8I', b, cd_o + 32 * ci)
        if tname(cls) != CLASS or not cdata or not sval:
            continue
        p = cdata
        sf, p = uleb(b, p)
        for _ in range(3):
            _, p = uleb(b, p)
        fields, idx = [], 0
        for _ in range(sf):
            d, p = uleb(b, p)
            idx += d
            _, p = uleb(b, p)
            fields.append(idx)
        q = sval
        n, q = uleb(b, q)
        for k in range(n):
            hdr = b[q]
            q += 1
            vt, va = hdr & 0x1F, hdr >> 5
            if vt in (0x1E, 0x1F):  # null / boolean: без тела
                continue
            if vt in (0x1C, 0x1D):  # массив/аннотация — дальше не разбираем
                break
            raw = b[q:q + va + 1]
            q += va + 1
            if vt == 0x04 and k < len(fields):
                v = int.from_bytes(raw, 'little', signed=True) & 0xFFFFFFFF
                _, _, nidx = struct.unpack_from('<HHI', b, fid_o + 8 * fields[k])
                out.setdefault('0x%x' % v, string(nidx))
    return out


def main():
    z = zipfile.ZipFile(sys.argv[1])
    names = {}
    for n in z.namelist():
        if n.endswith('.dex'):
            for k, v in names_from_dex(z.read(n)).items():
                names.setdefault(k, v)
    car = {}
    if len(sys.argv) > 2:
        txt = open(sys.argv[2], encoding='utf-8', errors='ignore').read()
        for m in re.finditer(r'EVOCAR_DUMP id=(0x[0-9a-f]+) type=class (\S+) access=(\d)', txt):
            car[m.group(1)] = {'type': m.group(2), 'acc': m.group(3)}
        for m in re.finditer(r'EVOCAR_VALUE id=(0x[0-9a-f]+) area=0 value=(.*)', txt):
            car.setdefault(m.group(1), {})['val'] = m.group(2).strip()
    ids = sorted(car) if car else sorted(names)
    for i in ids:
        c = car.get(i, {})
        print(i, names.get(i, '?'), 'acc=%s' % c.get('acc', '?'), c.get('type', ''), '=', c.get('val', ''))


if __name__ == '__main__':
    main()
