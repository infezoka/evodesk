# Минимальный набор исходников драйверов ядра (GPL-2.0)

Источник: CodeLinaro `https://git.codelinaro.org/clo/la/kernel/msm-5.4.git`,
тег `LA.AU.1.3.2.r2-03600-sa8155_gvmq.0`, коммит
`8d398faabff811cc7e9a4b6fa93f2defe265dcb8` (Linux 5.4.86, платформа
SA8155/GVMQ).
Файлы скопированы без изменений. Лицензия ядра — GPL-2.0 (см. `COPYING`).

## Файлы в этом каталоге (пути относительно корня дерева ядра)

- `drivers/usb/serial/usb-serial.c` — ядро usbserial
- `drivers/usb/serial/generic.c` — generic-часть usbserial
- `drivers/usb/serial/bus.c` — шина usb-serial
- `drivers/usb/serial/usb_wwan.c` — модуль usb_wwan (обязательная зависимость option)
- `drivers/usb/serial/option.c` — драйвер модемов option
- `drivers/usb/serial/usb-wwan.h` — локальный заголовок option/usb_wwan
- `drivers/usb/serial/Makefile`, `drivers/usb/serial/Kconfig`
- `drivers/net/ppp/ppp_async.c` — line discipline PPP async
- `drivers/net/ppp/Makefile`, `drivers/net/ppp/Kconfig`
- `include/linux/usb/serial.h` — интерфейсный заголовок usb-serial
- `include/linux/ppp_channel.h`, `include/linux/ppp_defs.h` — PPP-интерфейсы
- `include/uapi/linux/ppp-ioctl.h`, `include/uapi/linux/ppp_defs.h` — UAPI PPP
- `COPYING` — уведомление Linux об условиях распространения
  (`SPDX-License-Identifier: GPL-2.0 WITH Linux-syscall-note`);
- `COPYING.GPL-2.0` — полный текст лицензии GPL-2.0

## Что ещё нужно для полной пересборки

Полное дерево `msm-5.4` указанного тега и конфиг `device.config.gz`
(для include/linux/*, include/generated/* и Module.symvers/CRC). Для приложения
достаточно приложить перечисленные файлы драйверов и интерфейсных заголовков;
остальные заголовки — обычное ядро Linux из того же тега.
