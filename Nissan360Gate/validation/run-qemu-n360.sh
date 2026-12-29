#!/bin/bash
set -eu
cd /Users/wangzitong/git/opensource/NTDA3-QEMU
exec /opt/homebrew/bin/qemu-system-arm -M sabrelite -m 1G -smp 4 -display none -monitor none -nic none -no-reboot \
  -kernel kernel -dtb guest.dtb -initrd /Users/wangzitong/git/opensource/Nissan360Gate/validation/initrd-n360.gz \
  -append 'console=ttymxc0,115200 init=/init video=mxcfb0:dev=ldb,bpp=32 video=mxcfb1:off video=mxcfb2:off video=mxcfb3:off vmalloc=400M androidboot.console=ttymxc0 consoleblank=0 androidboot.hardware=freescale cma=96M androidboot.selinux=disabled loglevel=3 androidboot.bootopt=2' \
  -drive if=none,id=card,file=/Users/wangzitong/git/opensource/Nissan360Gate/validation/qemu-work.raw,format=raw \
  -device sd-card,drive=card,bus=sd-bus \
  -chardev socket,id=console0,path=/tmp/ntda3-qemu-serial.sock,server=on,wait=off,logfile=/Users/wangzitong/git/opensource/Nissan360Gate/validation/qemu-console.log \
  -serial chardev:console0 \
  -serial file:/Users/wangzitong/git/opensource/Nissan360Gate/validation/qemu-mcu.bin
